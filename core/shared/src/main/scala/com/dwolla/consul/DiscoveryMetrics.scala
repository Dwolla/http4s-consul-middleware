package com.dwolla.consul

import cats.Monad
import cats.effect.Resource
import cats.syntax.all._
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{BucketBoundaries, Counter, Histogram, Meter, MeterProvider, ObservableGauge}
import org.typelevel.otel4s.semconv.attributes.ErrorAttributes

import scala.concurrent.duration.SECONDS

/**
 * What service discovery records.
 */
private[consul] trait DiscoveryMetrics[F[_]] {
  /**
   * While the resource is in scope, each collection of `consul.service.instance.count` observes the value `count`
   * produces for `serviceName`, or nothing for it when `count` produces `None`.
   */
  def observingInstanceCount(serviceName: ServiceName, count: F[Option[Long]]): Resource[F, Unit]

  /**
   * Records, in seconds, how long the resource's scope keeps a caller waiting for an instance of `serviceName`. A wait
   * that ends without an instance, such as a caller canceled by its request timeout, is recorded too, with an
   * `error.type` (see `DiscoveryMetrics.waitOutcome`), as the semantic conventions do for failed operations' durations.
   */
  def awaitingInstance(serviceName: ServiceName): Resource[F, Unit]

  /** Counts a failed lookup of `serviceName`. */
  def lookupFailed(serviceName: ServiceName, error: Throwable): F[Unit]
}

private[consul] object DiscoveryMetrics {
  def apply[F[_] : Monad : MeterProvider]: F[DiscoveryMetrics[F]] =
    LibraryMeter[F].flatMap { implicit meter =>
      (
        Meter[F]
          .observableGauge[Long]("consul.service.instance.count")
          .withUnit("{instance}")
          .withDescription("The number of healthy instances of a service that background discovery knows.")
          .pure[F],
        Meter[F]
          .histogram[Double]("consul.service.wait.duration")
          .withUnit("s")
          .withDescription("How long a caller waited for an instance of a service to become known.")
          .withExplicitBucketBoundaries(waitDurationBuckets)
          .create,
        Meter[F]
          .counter[Long]("consul.lookup.failures")
          .withUnit("{failure}")
          .withDescription("The number of background Consul lookups that failed.")
          .create,
      ).mapN(new Instrumented(_, _, _))
    }

  /**
   * Records with the instruments `apply` creates. An observable gauge's callback is registered as the gauge is created,
   * so `instanceCount` creates one per call to `observingInstanceCount`; they share the instrument's name, unit, and
   * description, so the SDK exports their observations as one metric.
   */
  private final class Instrumented[F[_] : Monad](instanceCount: ObservableGauge.Builder[F, Long],
                                                 waitDuration: Histogram[F, Double],
                                                 lookupFailures: Counter[F, Long],
                                                ) extends DiscoveryMetrics[F] {
    override def observingInstanceCount(serviceName: ServiceName, count: F[Option[Long]]): Resource[F, Unit] =
      instanceCount
        .createWithCallback(measurement => count.flatMap(_.traverse_(measurement.record(_, Attribute.from(serviceName)))))
        .void

    override def awaitingInstance(serviceName: ServiceName): Resource[F, Unit] = {
      // a val, because Scala 2's recordDuration macro can't compile a lambda argument that captures serviceName
      val attributes: Resource.ExitCase => List[Attribute[String]] =
        exitCase => Attribute.from(serviceName) :: waitOutcome(exitCase)

      waitDuration.recordDuration(SECONDS, attributes)
    }

    override def lookupFailed(serviceName: ServiceName, error: Throwable): F[Unit] =
      lookupFailures.inc(Attribute.from(serviceName), errorType(error))
  }

  /**
   * The boundaries the semantic conventions advise for `http.client.request.duration`
   * (https://github.com/open-telemetry/semantic-conventions/blob/v1.46.0/docs/http/http-metrics.md#metric-httpclientrequestduration),
   * plus 30 and 60 seconds, since a wait lasts as long as Consul is unreachable or reports no instances.
   */
  private val waitDurationBuckets: BucketBoundaries =
    BucketBoundaries(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0, 30.0, 60.0)

  /**
   * No attributes for a wait that got an instance. Otherwise, `error.type` is `canceled` for a canceled wait (the value
   * otel4s's own `recordDuration` example uses) or the exception's fully qualified class name for a failed one.
   */
  private[consul] def waitOutcome(exitCase: Resource.ExitCase): List[Attribute[String]] =
    exitCase match {
      case Resource.ExitCase.Succeeded => Nil
      case Resource.ExitCase.Errored(error) => List(errorType(error))
      case Resource.ExitCase.Canceled => List(ErrorAttributes.ErrorType("canceled"))
    }

  /** The semantic conventions ask for the exception's fully qualified class name when there's no better error code. */
  private def errorType(error: Throwable): Attribute[String] =
    ErrorAttributes.ErrorType(error.getClass.getName)
}
