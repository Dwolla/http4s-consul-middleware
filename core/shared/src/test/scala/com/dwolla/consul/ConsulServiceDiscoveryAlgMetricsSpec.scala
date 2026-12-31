package com.dwolla.consul

import cats.data.NonEmptyChain
import cats.effect._
import cats.effect.kernel.Unique
import cats.effect.std.Random
import cats.effect.testkit.TestControl
import cats.syntax.all._
import com.comcast.ip4s._
import io.circe.Json
import io.circe.syntax._
import munit.CatsEffectSuite
import org.http4s.client.Client
import org.http4s.syntax.all._
import org.typelevel.log4cats.extras.LogLevel
import org.typelevel.log4cats.noop.NoOpFactory
import org.typelevel.log4cats.testing.TestingLoggerFactory
import org.typelevel.otel4s.{Attribute, AttributeKey}
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.sdk.metrics.data.{MetricData, MetricPoints, PointData}
import org.typelevel.otel4s.sdk.testkit.metrics.MetricsTestkit
import org.typelevel.otel4s.trace.TracerProvider

import scala.concurrent.duration._

class ConsulServiceDiscoveryAlgMetricsSpec extends CatsEffectSuite {
  import ConsulApi.ScriptedOutcome._

  private val instanceCountMetricName = "consul.service.instance.count"
  private val waitDurationMetricName = "consul.service.wait.duration"
  private val lookupFailuresMetricName = "consul.lookup.failures"

  private val serviceNameKey = AttributeKey[String]("consul.service.name")
  private val errorTypeKey = AttributeKey[String]("error.type")

  private val serviceName = ServiceName("metered-service")
  private val longPollTimeout = 5.seconds
  private val consulBase = uri"http://consul.example:8500"

  private def instance(address: IpAddress): ConsulApi.Service =
    ConsulApi.Service(serviceName, address.some, ip"10.0.1.1", port"8080", isHealthy = true)

  private val first = instance(ip"10.0.0.1")
  private val second = instance(ip"10.0.0.2")
  private val third = instance(ip"10.0.0.3")

  private def consulReturning(states: NonEmptyChain[Vector[ConsulApi.Service]]): Resource[IO, Client[IO]] =
    Random.scalaUtilRandomSeedInt[IO](42).toResource.flatMap { implicit random =>
      ConsulApi[IO](states, stateChangeRate = 10.seconds).map(consulApi => Client.fromHttpApp(consulApi.app))
    }

  private def alg(client: Client[IO], tracerProvider: TracerProvider[IO] = TracerProvider.noop[IO])
                 (implicit meterProvider: MeterProvider[IO]): IO[ConsulServiceDiscoveryAlg[IO]] =
    Random.scalaUtilRandomSeedInt[IO](42).flatMap { random =>
      ConsulServiceDiscoveryAlg(consulBase, longPollTimeout, client)(Temporal[IO], NoOpFactory[IO], random, tracerProvider, meterProvider)
    }

  private def algWithMetrics(client: Client[IO], metrics: DiscoveryMetrics[IO]): IO[ConsulServiceDiscoveryAlg[IO]] =
    Random.scalaUtilRandomSeedInt[IO](42).flatMap { random =>
      ConsulServiceDiscoveryAlg.withMetrics(consulBase, longPollTimeout, client, metrics)(Temporal[IO], NoOpFactory[IO], random, TracerProvider.noop[IO])
    }

  /**
   * Holds the `consul.service.instance.count` callbacks that discovery registers, as a meter does, and invokes them all
   * on `collect`, so a test can see every observation, including duplicates an SDK would merge.
   */
  private final class InstanceCountCallbacks(registered: Ref[IO, Map[Unique.Token, (ServiceName, IO[Option[Long]])]]) {
    val metrics: DiscoveryMetrics[IO] = new DiscoveryMetrics[IO] {
      override def observingInstanceCount(serviceName: ServiceName, count: IO[Option[Long]]): Resource[IO, Unit] =
        Resource
          .make(IO.unique.flatTap(callback => registered.update(_.updated(callback, serviceName -> count))))(callback => registered.update(_ - callback))
          .void

      override def awaitingInstance(serviceName: ServiceName): Resource[IO, Unit] = Resource.unit
      override def lookupFailed(serviceName: ServiceName, error: Throwable): IO[Unit] = IO.unit
    }

    /** Every observation the registered callbacks make, ordered by service name and then value. */
    val collect: IO[List[(String, Long)]] =
      registered.get
        .flatMap(_.values.toList.traverse { case (serviceName, count) => count.map(_.tupleLeft(serviceName.value)) })
        .map(_.flatten.sorted)
  }

  private object InstanceCountCallbacks {
    val create: IO[InstanceCountCallbacks] =
      Ref[IO].of(Map.empty[Unique.Token, (ServiceName, IO[Option[Long]])]).map(new InstanceCountCallbacks(_))
  }

  private def named(name: String)(metrics: List[MetricData]): List[MetricData] = metrics.filter(_.name == name)

  private def longSumPoints(metric: MetricData): List[PointData.LongNumber] =
    metric.data match {
      case sum: MetricPoints.Sum => sum.points.toVector.toList.collect { case point: PointData.LongNumber => point }
      case _ => Nil
    }

  private def longGaugePoints(metric: MetricData): List[PointData.LongNumber] =
    metric.data match {
      case gauge: MetricPoints.Gauge => gauge.points.toVector.toList.collect { case point: PointData.LongNumber => point }
      case _ => Nil
    }

  private def histogramPoints(metric: MetricData): List[PointData.Histogram] =
    metric.data match {
      case histogram: MetricPoints.Histogram => histogram.points.toVector.toList
      case _ => Nil
    }

  private def attribute(key: AttributeKey[String])(point: PointData): Option[String] =
    point.attributes.get(key).map(_.value)

  /** Every point a collect exports for `consul.service.instance.count` and the service under test; none once the series stops. */
  private def instanceCountsNow(testkit: MetricsTestkit[IO]): IO[List[Long]] =
    testkit.collectMetrics.map {
      named(instanceCountMetricName)(_)
        .flatMap(longGaugePoints)
        .filter(attribute(serviceNameKey)(_).contains(serviceName.value))
        .map(_.value)
    }

  private def assertLibraryScope(metric: MetricData): Unit = {
    assertEquals(metric.instrumentationScope.name, "com.dwolla.consul")
    assertEquals(metric.instrumentationScope.version, BuildInfo.version.some)
  }

  test("consul.service.instance.count follows the service's healthy instances, and stops being reported when discovery is released") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // Consul's state changes every 10 s; sampling 5 s after each change sees it, since a long poll returns on change
      consulReturning(NonEmptyChain(Vector(first), Vector(first, second, third), Vector.empty, Vector(second))).use { client =>
        alg(client).flatMap {
          _.authoritiesForService(serviceName).surround {
            List(5.seconds, 10.seconds, 10.seconds, 10.seconds)
              .traverse(IO.sleep(_) >> instanceCountsNow(testkit))
              .product(testkit.collectMetrics)
          }
        }
      }
        .product(instanceCountsNow(testkit))
    }

    TestControl.executeEmbed(program).map { case ((whileDiscovering, metrics), afterRelease) =>
      assertEquals(whileDiscovering, List(List(1L), List(3L), List(0L), List(1L)))
      assertEquals(afterRelease, List.empty[Long])

      val instances = named(instanceCountMetricName)(metrics)
      assertEquals(instances.length, 1, metrics)
      instances.foreach { metric =>
        assertEquals(metric.unit, "{instance}".some)
        assert(metric.description.exists(_.nonEmpty), metric)
        assertLibraryScope(metric)
        metric.data match {
          case _: MetricPoints.Gauge => ()
          case other => fail(s"expected a gauge, got $other")
        }
      }
    }
  }

  test("consul.service.instance.count isn't reported for a service until its discovery finishes a lookup") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      ConsulApi.scripted(Vector(NeverAnswers)).flatMap { case (client, requests) =>
        alg(client).flatMap {
          _.authorityForService(serviceName).surround(IO.sleep(1.second) >> instanceCountsNow(testkit))
        }
          .product(requests)
      }
    }

    TestControl.executeEmbed(program).map { case (whileFirstLookupPending, requests) =>
      assertEquals(requests, Vector(ConsulApi.ScriptedRequest(answered = false, startedAt = Duration.Zero)))
      assertEquals(whileFirstLookupPending, List.empty[Long])
    }
  }

  test("consul.service.instance.count is the most instances any of a service's running discovery processes last found") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // each process's second lookup never answers, so process A finds 2 instances and process B, which starts later, finds 1
      ConsulApi.scripted(Vector(Answers(Vector(first, second)), NeverAnswers, Answers(Vector(first)), NeverAnswers)).flatMap { case (client, requests) =>
        alg(client).flatMap { alg =>
          alg.authoritiesForService(serviceName).surround { // process A
            IO.sleep(1.second) >>
              alg.authoritiesForService(serviceName).surround { // process B
                IO.sleep(1.second) >> (instanceCountsNow(testkit), testkit.collectMetrics.map(named(instanceCountMetricName))).tupled
              }
                .product(instanceCountsNow(testkit))
          }
            .product(instanceCountsNow(testkit))
            .product(requests)
        }
      }
    }

    TestControl.executeEmbed(program).map { case ((((whileBothRun, metricsWhileBothRun), afterBReleased), afterBothReleased), requests) =>
      assertEquals(requests, Vector(
        ConsulApi.ScriptedRequest(answered = true, startedAt = Duration.Zero),
        ConsulApi.ScriptedRequest(answered = false, startedAt = Duration.Zero),
        ConsulApi.ScriptedRequest(answered = true, startedAt = 1.second),
        ConsulApi.ScriptedRequest(answered = false, startedAt = 1.second),
      ))
      assertEquals(whileBothRun, List(2L))
      assertEquals(metricsWhileBothRun.length, 1, metricsWhileBothRun)
      assertEquals(afterBReleased, List(2L))
      assertEquals(afterBothReleased, List.empty[Long])
    }
  }

  test("consul.service.instance.count is taken over by the next process when the first process for the service is released") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // each process's second lookup never answers, so process A finds 2 instances and process B, which starts later, finds 1
      ConsulApi.scripted(Vector(Answers(Vector(first, second)), NeverAnswers, Answers(Vector(first)), NeverAnswers)).flatMap { case (client, requests) =>
        alg(client).flatMap { alg =>
          alg.authoritiesForService(serviceName).surround(IO.sleep(2.seconds)).background.surround { // process A, released at 2 s
            IO.sleep(1.second) >>
              alg.authoritiesForService(serviceName).surround { // process B
                (IO.sleep(500.millis) >> instanceCountsNow(testkit), IO.sleep(1500.millis) >> instanceCountsNow(testkit)).tupled
              }
          }
            .product(requests)
        }
      }
    }

    TestControl.executeEmbed(program).map { case ((whileBothRun, afterAReleased), requests) =>
      assertEquals(requests, Vector(
        ConsulApi.ScriptedRequest(answered = true, startedAt = Duration.Zero),
        ConsulApi.ScriptedRequest(answered = false, startedAt = Duration.Zero),
        ConsulApi.ScriptedRequest(answered = true, startedAt = 1.second),
        ConsulApi.ScriptedRequest(answered = false, startedAt = 1.second),
      ))
      assertEquals(whileBothRun, List(2L))
      assertEquals(afterAReleased, List(1L))
    }
  }

  test("consul.service.instance.count follows the first process's later lookups once another process is released") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // A finds 3 instances, then 1 at 5 s, while B finds 2 from 1 s, so the max is 3, then 2 at 5 s, then 1 once B is
      // released at 6 s
      val script = Vector(Answers(Vector(first, second, third)), AnswersAfter(5.seconds, Vector(first)), Answers(Vector(first, second)), NeverAnswers)

      ConsulApi.scripted(script).flatMap { case (client, _) =>
        alg(client).flatMap { alg =>
          alg.authoritiesForService(serviceName).surround { // process A
            IO.sleep(1.second) >>
              alg.authoritiesForService(serviceName).surround(IO.sleep(5.seconds) >> instanceCountsNow(testkit)) // process B
                .product(IO.sleep(1.second) >> instanceCountsNow(testkit))
          }
        }
      }
    }

    TestControl.executeEmbed(program).assertEquals(List(2L) -> List(1L))
  }

  test("only one of a service's discovery processes observes consul.service.instance.count, and another takes over when it's released") {
    val otherServiceName = ServiceName("other-metered-service")

    val program = InstanceCountCallbacks.create.flatMap { callbacks =>
      // each process's second lookup never answers, so A finds 2 instances, B finds 1, and C, discovering another
      // service, finds 3
      val script = Vector(Answers(Vector(first, second)), NeverAnswers, Answers(Vector(first)), NeverAnswers, Answers(Vector(first, second, third)), NeverAnswers)

      ConsulApi.scripted(script).flatMap { case (client, requests) =>
        algWithMetrics(client, callbacks.metrics).flatMap { alg =>
          alg.authoritiesForService(serviceName).surround(IO.sleep(2.seconds)).background.surround { // process A, released at 2 s
            IO.sleep(1.second) >>
              alg.authoritiesForService(serviceName).surround { // process B
                IO.sleep(250.millis) >>
                  alg.authoritiesForService(otherServiceName).surround { // process C
                    (IO.sleep(250.millis) >> callbacks.collect, IO.sleep(1.second) >> callbacks.collect).tupled
                  }
              }
          }
            .product(callbacks.collect)
            .product(requests)
        }
      }
    }

    TestControl.executeEmbed(program).map { case (((whileAllRun, afterAReleased), afterAllReleased), requests) =>
      assertEquals(requests.map(_.startedAt), Vector(Duration.Zero, Duration.Zero, 1.second, 1.second, 1250.millis, 1250.millis))
      assertEquals(whileAllRun, List(serviceName.value -> 2L, otherServiceName.value -> 3L))
      assertEquals(afterAReleased, List(serviceName.value -> 1L, otherServiceName.value -> 3L))
      assertEquals(afterAllReleased, List.empty[(String, Long)])
    }
  }

  test("a failure to register the consul.service.instance.count callback is logged, and discovery carries on") {
    val failure = new RuntimeException("simulated metrics failure")
    val failsToObserveInstanceCount = new DiscoveryMetrics[IO] {
      override def observingInstanceCount(serviceName: ServiceName, count: IO[Option[Long]]): Resource[IO, Unit] = failure.raiseError[Resource[IO, *], Unit]
      override def awaitingInstance(serviceName: ServiceName): Resource[IO, Unit] = Resource.unit
      override def lookupFailed(serviceName: ServiceName, error: Throwable): IO[Unit] = IO.unit
    }

    val program =
      TestingLoggerFactory.ref[IO]().flatMap { loggerFactory =>
        consulReturning(NonEmptyChain.one(Vector(first))).use { client =>
          Random.scalaUtilRandomSeedInt[IO](42).flatMap { random =>
            ConsulServiceDiscoveryAlg.withMetrics(consulBase, longPollTimeout, client, failsToObserveInstanceCount)(Temporal[IO], loggerFactory, random, TracerProvider.noop[IO])
          }.flatMap { alg =>
            (alg.authorityForService(serviceName).use(identity), alg.authoritiesForService(serviceName).use(identity)).tupled
          }
        }
          .timeout(30.seconds)
          .product(loggerFactory.logged)
      }

    TestControl.executeEmbed(program).map { case ((authority, authorities), logged) =>
      assertEquals(authority.port, 8080.some)
      assertEquals(authorities.map(_.port), Vector(8080.some))
      assert(logged.exists(message => message.level == LogLevel.Error && message.throwOpt.contains(failure)), logged)
    }
  }

  test("a discovery process whose consul.service.instance.count callback failed to register leaves observing to another") {
    val failure = new RuntimeException("simulated metrics failure")

    val program = (InstanceCountCallbacks.create, Ref[IO].of(true)).flatMapN { (callbacks, firstRegistration) =>
      val failsFirstRegistration = new DiscoveryMetrics[IO] {
        override def observingInstanceCount(serviceName: ServiceName, count: IO[Option[Long]]): Resource[IO, Unit] =
          firstRegistration.getAndSet(false).toResource.ifM(
            failure.raiseError[Resource[IO, *], Unit],
            callbacks.metrics.observingInstanceCount(serviceName, count),
          )

        override def awaitingInstance(serviceName: ServiceName): Resource[IO, Unit] = callbacks.metrics.awaitingInstance(serviceName)
        override def lookupFailed(serviceName: ServiceName, error: Throwable): IO[Unit] = callbacks.metrics.lookupFailed(serviceName, error)
      }

      // each process's second lookup never answers, so process A, whose callback fails to register, finds 2 instances,
      // and process B, which starts later, finds 1
      ConsulApi.scripted(Vector(Answers(Vector(first, second)), NeverAnswers, Answers(Vector(first)), NeverAnswers)).flatMap { case (client, _) =>
        algWithMetrics(client, failsFirstRegistration).flatMap { alg =>
          alg.authoritiesForService(serviceName).surround { // process A
            IO.sleep(1.second) >>
              alg.authoritiesForService(serviceName).surround(callbacks.collect) // process B
          }
        }
      }
    }

    TestControl.executeEmbed(program).assertEquals(List(serviceName.value -> 1L))
  }

  test("consul.service.wait.duration records how long a caller waited for an instance, and nothing for a caller that didn't wait") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // no instances until Consul's state changes at 10 s
      consulReturning(NonEmptyChain(Vector.empty, Vector(first))).use { client =>
        alg(client).flatMap {
          _.authorityForService(serviceName).use { getter =>
            getter >> IO.sleep(1.second) >> getter
          }
        }
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      val waits = named(waitDurationMetricName)(metrics)
      assertEquals(waits.length, 1, metrics)
      waits.foreach { metric =>
        assertEquals(metric.unit, "s".some)
        assert(metric.description.exists(_.nonEmpty), metric)
        assertLibraryScope(metric)
      }

      val points = waits.flatMap(histogramPoints)
      assertEquals(points.length, 1, points)
      points.foreach { point =>
        assertEquals(attribute(serviceNameKey)(point), serviceName.value.some)
        assertEquals(point.stats.map(_.count), 1L.some, point)
        assertEquals(point.stats.map(_.sum), 10.0.some, point)
      }
    }
  }

  test("consul.service.wait.duration records nothing for a caller that arrives once the first lookup has found instances") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      consulReturning(NonEmptyChain.one(Vector(first))).use { client =>
        alg(client).flatMap(_.authorityForService(serviceName).use(getter => IO.sleep(1.second) >> getter))
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      assertEquals(named(waitDurationMetricName)(metrics).flatMap(histogramPoints), List.empty[PointData.Histogram])
    }
  }

  test("consul.service.wait.duration records one wait for the first caller of a new discovery process, covering the first lookup") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      ConsulApi.scripted(Vector(AnswersAfter(2.seconds, Vector(first)), NeverAnswers)).flatMap { case (client, _) =>
        alg(client).flatMap(_.authorityForService(serviceName).use(getter => getter >> getter))
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      val points = named(waitDurationMetricName)(metrics).flatMap(histogramPoints)

      assertEquals(points.map(point => attribute(errorTypeKey)(point) -> point.stats.map(stats => stats.count -> stats.sum)), List(none[String] -> (1L -> 2.0).some), points)
    }
  }

  test("consul.service.wait.duration buckets waits in seconds, from 5 ms up to a minute") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      ConsulApi.scripted(Vector(AnswersAfter(2.seconds, Vector(first)), NeverAnswers)).flatMap { case (client, _) =>
        alg(client).flatMap(_.authorityForService(serviceName).use(identity))
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      val points = named(waitDurationMetricName)(metrics).flatMap(histogramPoints)

      assertEquals(
        points.map(_.boundaries.boundaries),
        List(Vector(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0, 30.0, 60.0)),
        points,
      )
    }
  }

  test("consul.service.wait.duration records a caller canceled during a new discovery process's first lookup with error.type canceled") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      ConsulApi.scripted(Vector(AnswersAfter(5.seconds, Vector(first)), NeverAnswers)).flatMap { case (client, _) =>
        alg(client).flatMap {
          _.authorityForService(serviceName).use { getter =>
            getter.void.timeoutTo(2.seconds, IO.unit) >> getter
          }
        }
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      val points = named(waitDurationMetricName)(metrics).flatMap(histogramPoints)
      val countAndSumByErrorType = points.map(point => attribute(errorTypeKey)(point) -> point.stats.map(stats => stats.count -> stats.sum))

      assertEquals(countAndSumByErrorType.toMap, Map("canceled".some -> (1L -> 2.0).some, none[String] -> (1L -> 3.0).some), points)
      assertEquals(countAndSumByErrorType.length, 2, points)
    }
  }

  test("consul.service.wait.duration records a caller canceled while waiting with error.type canceled, apart from callers that got an instance") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // no instances until Consul's state changes at 10 s
      consulReturning(NonEmptyChain(Vector.empty, Vector(first))).use { client =>
        alg(client).flatMap {
          _.authorityForService(serviceName).use { getter =>
            getter.void.timeoutTo(3.seconds, IO.unit) >> getter
          }
        }
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      val points = named(waitDurationMetricName)(metrics).flatMap(histogramPoints)
      val countAndSumByErrorType = points.map(point => attribute(errorTypeKey)(point) -> point.stats.map(stats => stats.count -> stats.sum))

      assertEquals(countAndSumByErrorType.toMap, Map("canceled".some -> (1L -> 3.0).some, none[String] -> (1L -> 7.0).some), points)
      assertEquals(countAndSumByErrorType.length, 2, points)
    }
  }

  test("consul.service.wait.duration records a wait that failed with the exception's class as error.type") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // the caller's awaiting_service_availability span can't start, which fails its wait
      ConsulServiceDiscoveryAlgSpec.tracerProviderThatCannotStartSpans.use { tracerProvider =>
        consulReturning(NonEmptyChain.one(Vector(first))).use { client =>
          alg(client, tracerProvider).flatMap(_.authorityForService(serviceName).use(_.attempt))
        }
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (waited, metrics) =>
      val points = named(waitDurationMetricName)(metrics).flatMap(histogramPoints)

      assert(waited.isLeft, waited)
      assertEquals(points.map(point => attribute(errorTypeKey)(point) -> point.stats.map(_.count)), List("java.lang.RuntimeException".some -> 1L.some), points)
    }
  }

  test("consul.service.wait.duration gives a wait that failed the exception's class as error.type") {
    val failure = new IllegalStateException("boom")

    assertEquals(DiscoveryMetrics.waitOutcome(Resource.ExitCase.Succeeded), List.empty[Attribute[String]])
    assertEquals(DiscoveryMetrics.waitOutcome(Resource.ExitCase.Canceled), List(Attribute(errorTypeKey, "canceled")))
    assertEquals(DiscoveryMetrics.waitOutcome(Resource.ExitCase.Errored(failure)), List(Attribute(errorTypeKey, "java.lang.IllegalStateException")))
  }

  test("consul.lookup.failures counts each failed lookup attempt with the exception's class as error.type") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      // requests past the script fail immediately, with backoff
      ConsulApi.scripted(Vector(failsImmediately, FailsAfter(2.seconds), Answers(Vector(first)))).flatMap { case (client, requests) =>
        alg(client).flatMap {
          // at 12 s, a backoff sleep is in progress (the last failure was at 10 s), so no attempt is in flight
          _.authoritiesForService(serviceName).surround(IO.sleep(12.seconds) >> requests)
        }
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (requests, metrics) =>
      val failedRequests = requests.filterNot(_.answered)
      assert(failedRequests.length > 2, requests)

      val failures = named(lookupFailuresMetricName)(metrics)
      assertEquals(failures.length, 1, metrics)
      failures.foreach { metric =>
        assertEquals(metric.unit, "{failure}".some)
        assert(metric.description.exists(_.nonEmpty), metric)
        assertLibraryScope(metric)
        metric.data match {
          case sum: MetricPoints.Sum => assert(sum.monotonic, sum)
          case other => fail(s"expected a Counter's sum, got $other")
        }
      }

      val points = failures.flatMap(longSumPoints)
      assertEquals(points.length, 1, points)
      points.foreach { point =>
        assertEquals(attribute(serviceNameKey)(point), serviceName.value.some)
        assertEquals(attribute(errorTypeKey)(point), "java.io.IOException".some)
        assertEquals(point.value, failedRequests.length.toLong)
      }
    }
  }

  test("consul.lookup.failures doesn't count a lookup that skips entries it can't decode") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      val body = Json.arr(first.asJson, ConsulServiceDiscoveryAlgSpec.hostnameEntry)

      ConsulApi.scripted(Vector(AnswersWith(body), NeverAnswers)).flatMap { case (client, _) =>
        alg(client).flatMap(_.authoritiesForService(serviceName).surround(IO.sleep(1.second)).timeout(1.minute))
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (_, metrics) =>
      assertEquals(named(lookupFailuresMetricName)(metrics).flatMap(longSumPoints), List.empty[PointData.LongNumber])
    }
  }

  test("a response with no entry that can be decoded is counted as a failure, and the instances already known are kept") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      val body = Json.arr(ConsulServiceDiscoveryAlgSpec.hostnameEntry)

      ConsulApi.scripted(Vector(Answers(Vector(first)), AnswersWith(body), NeverAnswers)).flatMap { case (client, _) =>
        alg(client).flatMap(_.authorityForService(serviceName).use(IO.sleep(1.second) >> _).timeout(1.minute))
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (authority, metrics) =>
      assertEquals(authority.port, first.port.value.some)

      val points = named(lookupFailuresMetricName)(metrics).flatMap(longSumPoints)
      assertEquals(points.map(point => attribute(errorTypeKey)(point) -> point.value), List("io.circe.Errors".some -> 1L), points)
    }
  }

  test("consul.lookup.failures counts a failure to start a lookup's span") {
    val program = MetricsTestkit.inMemory[IO]().use { testkit =>
      implicit val meterProvider: MeterProvider[IO] = testkit.meterProvider

      ConsulServiceDiscoveryAlgSpec.tracerProviderThatCannotStartSpans.use { tracerProvider =>
        ConsulApi.scripted(Vector(Answers(Vector(first)))).flatMap { case (client, requests) =>
          alg(client, tracerProvider).flatMap {
            // attempts at 0, 0.25, 0.75, 1.75, 2.75, 3.75, and 4.75 s, with no instances known, so at most a second apart
            _.authoritiesForService(serviceName).use_.timeoutTo(5.seconds, IO.unit) >> requests
          }
        }
      }
        .product(testkit.collectMetrics)
    }

    TestControl.executeEmbed(program).map { case (requests, metrics) =>
      assertEquals(requests, Vector.empty[ConsulApi.ScriptedRequest])

      val points = named(lookupFailuresMetricName)(metrics).flatMap(longSumPoints)
      assertEquals(points.length, 1, points)
      points.foreach { point =>
        assertEquals(attribute(serviceNameKey)(point), serviceName.value.some)
        assertEquals(attribute(errorTypeKey)(point), "java.lang.RuntimeException".some)
        assertEquals(point.value, 7L)
      }
    }
  }
}
