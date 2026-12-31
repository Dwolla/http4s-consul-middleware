package com.dwolla.consul

import cats.data.NonEmptyList
import cats.effect.kernel.Resource.ExitCase
import cats.effect.std.Random
import cats.effect.syntax.all._
import cats.effect._
import cats.syntax.all._
import cats.{Applicative, ~>}
import com.dwolla.consul.ThirdPartyTypeCodecs._
import fs2.Stream
import fs2.concurrent.Signal
import io.circe._
import org.http4s.Method.GET
import org.http4s._
import org.http4s.circe.jsonOf
import org.http4s.client._
import org.typelevel.log4cats._
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.semconv.attributes.{HttpAttributes, UrlAttributes}
import org.typelevel.otel4s.trace.{SpanFinalizer, SpanKind, StatusCode, Tracer, TracerProvider}

import scala.concurrent.duration._

trait ConsulServiceDiscoveryAlg[F[_]] { self =>
  /**
   * Starts a background process that will continually refresh the set of available instances of the given service.
   * The background process will live as long as the `cats.effect.Resource[F, F[Vector[Uri.Authority]]]` is in scope.
   *
   * The `Resource` is acquired once the first lookup has succeeded, so acquiring it waits while Consul can't be
   * reached, or while none of the instances it reports can be decoded. The getter returns the instances the latest
   * successful lookup found, which may be none, without waiting.
   *
   * @return a `cats.effect.Resource[F, F[Vector[Uri.Authority]]]` containing an effect that, when executed, contains the current set of available instances
   */
  def authoritiesForService(serviceName: ServiceName): Resource[F, F[Vector[Uri.Authority]]]

  /**
   * Starts a background process that will continually refresh the set of available instances of the given service.
   * The background process will live as long as the `cats.effect.Resource[F, F[Uri.Authority]]` is in scope.
   * From the set of available instances, one will be selected randomly and returned each time the `F[Uri.Authority]`
   * effect is executed.
   *
   * Unlike [[authoritiesForService]], the `Resource` is acquired as soon as the background process has started, without
   * waiting for Consul. Until an instance is known, because the first lookup hasn't succeeded yet or because Consul
   * reports none, the getter semantically blocks until one is. A lookup doesn't succeed if none of the instances Consul
   * reports can be decoded.
   *
   * @return a `cats.effect.Resource[F, F[Uri.Authority]]` containing an effect that, when executed, contains a randomly selected instance, taken from the current set of available instances
   */
  def authorityForService(serviceName: ServiceName): Resource[F, F[Uri.Authority]]

  def mapK[G[_]](fk: F ~> G)
                (implicit F: MonadCancel[F, _], G: MonadCancel[G, _]): ConsulServiceDiscoveryAlg[G] = new ConsulServiceDiscoveryAlg[G] {
    override def authoritiesForService(serviceName: ServiceName): Resource[G, G[Vector[Uri.Authority]]] =
      self.authoritiesForService(serviceName)
        .map(fk(_))
        .mapK(fk)

    override def authorityForService(serviceName: ServiceName): Resource[G, G[Uri.Authority]] =
      self.authorityForService(serviceName)
        .map(fk(_))
        .mapK(fk)
  }
}

private class ConsulServiceDiscoveryAlgImpl[F[_] : Temporal : Logger : Random : Tracer](consulBaseUri: Uri,
                                                                                        longPollTimeout: FiniteDuration,
                                                                                        client: Client[F],
                                                                                        metrics: DiscoveryMetrics[F],
                                                                                        nextDiscoveryProcess: Ref[F, DiscoveryProcess],
                                                                                        instanceCounts: Ref[F, Map[ServiceName, Map[DiscoveryProcess, Long]]],
                                                                                       ) extends ConsulServiceDiscoveryAlg[F] {
  private sealed trait ConsulState
  private object ConsulState {
    def await: F[AwaitingValue] = Deferred[F, Vector[Uri.Authority]].map(AwaitingValue(_))
  }
  private case class KnownValue(uris: Vector[Uri.Authority]) extends ConsulState
  private case class AwaitingValue(deferred: Deferred[F, Vector[Uri.Authority]]) extends ConsulState

  /**
   * Moves `stateRef` to `KnownValue` when a lookup finds instances, completing the `Deferred` that callers may be
   * waiting on, and back to `AwaitingValue` when one finds none.
   */
  private def applyLookup(stateRef: Ref[F, ConsulState])
                         (lookedUp: Vector[Uri.Authority]): F[Unit] =
    lookedUp match {
      case v if v.isEmpty =>
        ConsulState.await // construct a new AwaitingValue in case we need to reset below
          .flatMap { (nextAwait: AwaitingValue) =>
            stateRef.update {
              case KnownValue(_) =>
                // we had a value, but now we don't, so reset
                nextAwait
              case stay@AwaitingValue(_) =>
                // we don't have a value, so discard the AwaitingValue we created and use the old one
                stay
            }
          }
      case services =>
        stateRef.flatModify {
          case KnownValue(_) =>
            // we had a previous known value, so replace it with the new value and don't do anything else
            KnownValue(services) -> Applicative[F].unit
          case AwaitingValue(d) =>
            // state transition into KnownValue and complete the waiting Deferred with the new value
            KnownValue(services) -> d.complete(services).void
        }
    }

  override def authorityForService(serviceName: ServiceName): Resource[F, F[Uri.Authority]] =
    ConsulState.await
      .flatMap(Ref[F].of[ConsulState])
      .toResource
      .flatTap { stateRef =>
        lookups(serviceName, consulBaseUri, longPollTimeout, client).flatMap {
          _.evalMap(applyLookup(stateRef))
            .compile
            .drain
            .guaranteeCase(logUnexpectedEnd(serviceName))
            .background
        }
      }
      .map { stateRef => // the getter needs to stay in F, so don't flatMap here!
        stateRef.get.flatMap[Vector[Uri.Authority]] {
            case KnownValue(services) =>
              services.pure[F]
            case AwaitingValue(d) =>
              metrics.awaitingInstance(serviceName).surround {
                Tracer[F]
                  .span("awaiting_service_availability", Attribute.from(serviceName))
                  .surround(d.get)
              }
          }
          .flatMap { services =>
            Random[F]
              .betweenInt(0, services.length)
              .map(services(_))
          }
      }
      .onFinalize(Logger[F].trace(s"👋 shutting down authorityForService($serviceName)"))

  /**
   * The lookup stream retries every failed lookup, so it only ends when it's canceled. If it ever ends otherwise, the
   * getter's callers will wait for an instance until the resource is released, so say so loudly.
   */
  private def logUnexpectedEnd(serviceName: ServiceName): Outcome[F, Throwable, Unit] => F[Unit] = {
    case Outcome.Errored(e) =>
      Logger[F].error(e)(s"🔥 discovery for $serviceName stopped with an error; callers will wait for an instance until it's released")
    case Outcome.Succeeded(_) =>
      Logger[F].error(s"🔥 discovery for $serviceName stopped; callers will wait for an instance until it's released")
    case Outcome.Canceled() =>
      Applicative[F].unit
  }

  override def authoritiesForService(serviceName: ServiceName): Resource[F, F[Vector[Uri.Authority]]] =
    continuallyUpdating(serviceName, consulBaseUri, longPollTimeout, client)
      .map(_.get)
      .onFinalize(Logger[F].trace(s"👋 shutting down authoritiesForService($serviceName)"))

  /**
   * [[https://www.consul.io/api-docs/health#blocking-queries Consul's documentation]] says
   * "A small random amount of additional `wait` time is added to the supplied maximum wait time
   * to spread out the wake up time of any concurrent requests. This adds up to `wait / 16` additional
   * time to the maximum duration."
   *
   * So each lookup's deadline is `longPollTimeout` times this factor, plus a second.
   */
  private val consulAdditionalRandomWaitTimeFactor: Double = 17.0/16.0

  /**
   * Makes a request of the Consul API to retrieve the set of healthy instances for the given service.
   *
   * @param serviceName the service to look up in the Consul API
   * @param consulBase the base URI where the Consul API can be accessed, e.g. [[http://localhost:8500]]
   * @param index the index of the last known Consul state. If provided, Consul will interpret the request as a blocking query, and no response will be returned until Consul's state changes, or the [[longPollTimeout]] expires
   * @param longPollTimeout the maximum amount of time to wait before Consul should return a response
   * @param client the `org.http4s.client.Client[F]` used to interact with the Consul API. Should not time out a blocking query before the lookup's own deadline (see `consulAdditionalRandomWaitTimeFactor`)
   * @return a `Vector` containing the currently available instances of the service (see `decodeInstances`), and optionally the Consul state index
   */
  private def lookup(serviceName: ServiceName,
                     consulBase: Uri,
                     index: Option[ConsulIndex],
                     longPollTimeout: FiniteDuration,
                     client: Client[F],
                    ): F[(Vector[Uri.Authority], Option[ConsulIndex])] = {
    val requestUri = ConsulServiceDiscoveryAlg.serviceListUri(consulBase, serviceName, index, longPollTimeout)
    val req = Request[F](GET, requestUri)

    Logger[F].trace(s"📡 getting services for $serviceName from ${ConsulServiceDiscoveryAlg.redactedUriString(requestUri)}") >>
      Tracer[F]
        .spanBuilder("com.dwolla.consul.ConsulServiceDiscoveryAlg.lookup")
        .withSpanKind(SpanKind.Client)
        .addAttributes(
          Attribute.from(serviceName),
          UrlAttributes.UrlFull(ConsulServiceDiscoveryAlg.redactedUriString(req.uri)),
          HttpAttributes.HttpRequestMethod(req.method.name),
        )
        .withFinalizationStrategy(reportErrorsButNotCancellation)
        .build
        .surround {
          client
            .run(req)
            .onFinalizeCase(logFinalizeCase(serviceName))
            .use { resp =>
              Logger[F].trace(s"📠 ${AnsiColorCodes.red}Consul response ${AnsiColorCodes.reset}") >>
                resp
                  .as[Json]
                  .flatMap(decodeInstances(serviceName, _))
                  .tupleRight(resp.headers.get[ConsulIndex])
            }
            // the deadline covers reading the body, not just receiving the headers, so a response that stalls
            // partway through fails the lookup, to be retried, instead of hanging it
            .timeout((longPollTimeout * consulAdditionalRandomWaitTimeFactor) + 1.second)
            .onError {
              case ex if !ex.isInstanceOf[java.util.concurrent.TimeoutException] =>
                Logger[F].error(ex)(s"📠 ${AnsiColorCodes.red}Consul response error${AnsiColorCodes.reset}")
            }
      }
  }

  /**
   * Decodes each entry of Consul's response on its own, so one bad registration can't stop discovery of the others: an
   * entry that can't be decoded is skipped, with a warning. The lookup fails instead if Consul returned entries and none
   * can be decoded, so the instances already known stay in use, or if an entry isn't even an object.
   * The warning carries the decoding failures, not the entries, which can hold node metadata.
   */
  private def decodeInstances(serviceName: ServiceName, response: Json): F[Vector[Uri.Authority]] =
    response
      .asArray
      .toVector
      .flatten
      .traverse { entry =>
        val decoded = entry.asAccumulating[Uri.Authority].toEither
        decoded.leftMap(Errors(_)).liftTo[F].unlessA(entry.isObject).as(decoded)
      }
      .flatMap { decodedEntries =>
        val (skipped, instances) = decodedEntries.separate
        val failures = skipped.flatMap(_.toList)
        val warnAboutSkipped =
          Logger[F]
            .warn(s"⚠️ skipped ${skipped.length} of ${decodedEntries.length} Consul entries for $serviceName that couldn't be decoded: ${failures.map(_.getMessage).distinct.mkString("; ")}")
            .whenA(skipped.nonEmpty)

        NonEmptyList
          .fromFoldable(failures)
          .filter(_ => instances.isEmpty)
          .fold(warnAboutSkipped.as(instances))(Errors(_).raiseError[F, Vector[Uri.Authority]])
      }

  private def logFinalizeCase(serviceName: ServiceName): ExitCase => F[Unit] = {
    case Resource.ExitCase.Succeeded => Logger[F].trace(s"👋 finalized Succeeded lookup($serviceName, …).client.run")
    case Resource.ExitCase.Errored(e) => Logger[F].trace(e)(s"👋 finalized Errored lookup($serviceName, …).client.run")
    case Resource.ExitCase.Canceled => Logger[F].trace(s"👋 finalized Canceled lookup($serviceName, …).client.run")
  }

  /**
   * Long-polls the Consul API for the set of available instances of the given named service, emitting the instances
   * each successful lookup finds. Failed lookups are retried with backoff, so the stream runs until it's interrupted.
   * The `Resource` registers the stream as one discovery process for `consul.service.instance.count`, so release it
   * only after the stream has stopped.
   *
   * @param serviceName the service to look up in the Consul API
   * @param consulBase the base URI where the Consul API can be accessed, e.g. [[http://localhost:8500]]
   * @param longPollTimeout the maximum amount of time to wait before Consul should return a response
   * @param client the `org.http4s.client.Client[F]` used to interact with the Consul API. Should not time out a blocking query before the lookup's own deadline (see `consulAdditionalRandomWaitTimeFactor`)
   */
  private def lookups(serviceName: ServiceName,
                      consulBase: Uri,
                      longPollTimeout: FiniteDuration,
                      client: Client[F],
                     ): Resource[F, Stream[F, Vector[Uri.Authority]]] =
    instanceCountRecorder(serviceName).map { recordInstances =>
      Stream.unfoldEval(none[ConsulIndex] -> maxRetryDelayWithoutInstances) { case (maybeIndex, maxRetryDelay) =>
          retryWithBackoff(maxRetryDelay) {
            inNewLinkedRootSpan(serviceName) { // since this is a background task, it doesn't make sense
                                               // to directly attach it to the trace that initially started it,
                                               // but linking it to the new root span is helpful
              lookup(serviceName, consulBase, maybeIndex, longPollTimeout, client)
            }
              .onError { case ex =>
                Logger[F].warn(ex)("🔥 An exception occurred getting service details from Consul; retrying") >>
                  metrics.lookupFailed(serviceName, ex)
              }
          }.map { case (authorities, nextIndex) =>
            val nextMaxRetryDelay = if (authorities.isEmpty) maxRetryDelayWithoutInstances else maxRetryDelayWithInstances
            (authorities, nextIndex -> nextMaxRetryDelay).some // this stream will unfold forever (well, until it's interrupted)
          }
        }
        .evalTap(recordInstances)
    }

  /**
   * Starts a background process tied to the scope of the returned `Resource` that will
   * long-poll the Consul API for updates to the set of available instances of the given
   * named service. The `Resource` is acquired once the first lookup has succeeded.
   *
   * @param serviceName the service to look up in the Consul API
   * @param consulBase the base URI where the Consul API can be accessed, e.g. [[http://localhost:8500]]
   * @param longPollTimeout the maximum amount of time to wait before Consul should return a response
   * @param client the `org.http4s.client.Client[F]` used to interact with the Consul API. Should not time out a blocking query before the lookup's own deadline (see `consulAdditionalRandomWaitTimeFactor`)
   * @return a `cats.effect.Resource` managing the background process and containing an effect to view the current set of available instances
   */
  private def continuallyUpdating(serviceName: ServiceName,
                                  consulBase: Uri,
                                  longPollTimeout: FiniteDuration,
                                  client: Client[F],
                                 ): Resource[F, Signal[F, Vector[Uri.Authority]]] =
    lookups(serviceName, consulBase, longPollTimeout, client)
      .flatMap(_.hold1Resource)
      .map(_.changes)
      .onFinalize(Logger[F].trace(s"👋 shutting down continuallyUpdating($serviceName, …)"))

  /**
   * Registers this discovery process's instance count for `serviceName` in `instanceCounts`, updating it after each
   * lookup and removing it when the resource is released, and registers the process's `consul.service.instance.count`
   * callback for as long as the resource is in scope. A failure to register the callback is logged, not raised, so
   * metrics can't stop discovery, and the process then leaves its count out of `instanceCounts`, so it can't become the
   * process that observes (see `observedInstanceCount`) and blank the service's series. Every process polls the same
   * Consul, so the other processes' counts stand in for its count.
   */
  private def instanceCountRecorder(serviceName: ServiceName): Resource[F, Vector[Uri.Authority] => F[Unit]] =
    Resource
      .make(nextDiscoveryProcess.getAndUpdate(_.next))(process => updateInstanceCounts(serviceName)(_ - process))
      .flatMap { process =>
        metrics
          .observingInstanceCount(serviceName, observedInstanceCount(serviceName, process))
          .as(recordInstanceCount(serviceName, process))
          .handleErrorWith { (error: Throwable) =>
            Logger[F]
              .error(error)(s"🔥 failed to observe consul.service.instance.count for $serviceName; discovery continues")
              .as(skipInstanceCount)
              .toResource
          }
      }

  private def recordInstanceCount(serviceName: ServiceName, process: DiscoveryProcess): Vector[Uri.Authority] => F[Unit] =
    authorities => updateInstanceCounts(serviceName)(_.updated(process, authorities.length.toLong))

  private val skipInstanceCount: Vector[Uri.Authority] => F[Unit] =
    _ => ().pure[F]

  private def updateInstanceCounts(serviceName: ServiceName)
                                  (update: Map[DiscoveryProcess, Long] => Map[DiscoveryProcess, Long]): F[Unit] =
    instanceCounts.update { countsByService =>
      val after = update(countsByService.getOrElse(serviceName, Map.empty[DiscoveryProcess, Long]))
      if (after.isEmpty) countsByService - serviceName else countsByService.updated(serviceName, after)
    }

  /**
   * What `process`'s callback observes for `consul.service.instance.count`: the most instances any running discovery
   * process for `serviceName` last found. Every process polls the same Consul, so when instances are added, a process
   * that hasn't caught up yet doesn't pull the max down; when instances are removed, though, a process that hasn't
   * caught up keeps the max high until its long poll returns.
   *
   * Only the earliest-started process that has finished a lookup observes, so each collection gets one observation per
   * service; the others observe nothing. Once every process for the service is released, no callback observes it, and
   * the series stops being exported. A collection racing a change of observer (the observing process's release, or an
   * earlier-started process finishing its first lookup) may see none or two.
   */
  private def observedInstanceCount(serviceName: ServiceName, process: DiscoveryProcess): F[Option[Long]] =
    instanceCounts.get.map {
      _.get(serviceName)
        .filter(_.keys.minByOption(_.startOrder).contains(process))
        .flatMap(_.values.maxOption)
    }

  /**
   * The background spans end whenever the discovery resource is released, which is part of normal operation, so
   * cancellation leaves their status unset. An error still records the exception and marks the span as an error.
   */
  private val reportErrorsButNotCancellation: SpanFinalizer.Strategy = {
    case Resource.ExitCase.Errored(e) =>
      SpanFinalizer.recordException(e) |+| SpanFinalizer.setStatus(StatusCode.Error)
  }

  private val initialRetryDelay: FiniteDuration = 250.millis

  /**
   * While no instances are known (before the first successful lookup, or after one that found none),
   * requests for the service wait for an instance; keep retries close together so they get one soon
   * after Consul becomes reachable.
   */
  private val maxRetryDelayWithoutInstances: FiniteDuration = 1.second

  /**
   * While instances are known, they keep being served while lookups fail, so back off further.
   */
  private val maxRetryDelayWithInstances: FiniteDuration = 30.seconds

  /**
   * Runs `fa` until it succeeds, which may be never: it keeps retrying until it's canceled, e.g. when its
   * Resource is finalized. Consecutive attempts start at least a delay apart, so a lookup that fails fast can't
   * spin; the delay starts at `initialRetryDelay` and doubles after each failure, up to `maxRetryDelay`. An
   * attempt that ran at least `maxRetryDelay` before failing wasn't spinning, so it's retried immediately and the
   * delay starts over.
   */
  private def retryWithBackoff[A](maxRetryDelay: FiniteDuration)
                                 (fa: F[A]): F[A] = {
    def attempt(retryDelay: FiniteDuration): F[A] =
      Clock[F].timed(fa.attempt).flatMap {
        case (_, Right(a)) =>
          a.pure[F]
        case (elapsed, Left(_)) if elapsed >= maxRetryDelay =>
          attempt(initialRetryDelay)
        case (elapsed, Left(_)) =>
          Temporal[F].sleep((retryDelay - elapsed).max(Duration.Zero)) >> attempt((retryDelay * 2).min(maxRetryDelay))
      }

    attempt(initialRetryDelay)
  }

  private def inNewLinkedRootSpan[A](serviceName: ServiceName)
                                    (fa: F[A]): F[A] =
    Tracer[F].currentSpanContext.flatMap { maybeSpanContext =>
      val rootSpan =
        Tracer[F]
          .spanBuilder("com.dwolla.consul.ConsulServiceDiscoveryAlg.continuallyUpdating")
          .root
          .addAttribute(Attribute.from(serviceName))
          .withFinalizationStrategy(reportErrorsButNotCancellation)

      maybeSpanContext
        .fold(rootSpan)(rootSpan.addLink(_))
        .build
        .surround(fa)
    }

  private implicit def jsonEntityDecoder[A: Decoder]: EntityDecoder[F, A] = jsonOf[F, A]
}

object ConsulServiceDiscoveryAlg {
  /**
   * Constructs a new instance of `ConsulServiceDiscoveryAlg[F]`. Background requests are traced in their own root
   * spans, linked to the span (if any) that was current when the background process started. Pass
   * `TracerProvider.noop` to turn tracing off, but give `client`'s instrumentation (if any) a noop provider too: only a
   * real tracer can move the background process out of the caller's trace, so with `TracerProvider.noop` here, spans
   * recorded by an instrumented `client` join the trace of whichever request started the background process.
   *
   * Metrics (the number of instances known for each service, how long callers wait for an instance, and failed
   * lookups) are recorded with the `MeterProvider`; pass `MeterProvider.noop` to turn them off.
   *
   * @param consulBaseUri the base URI of the Consul API to call to resolve service addresses
   * @param longPollTimeout how long to hold an open connection to the Consul API, waiting for a state change to be reported
   * @param client the http4s `Client[F]` used to make requests of the Consul API. Consul holds a blocking query for up
   *               to 17/16 of `longPollTimeout` without sending anything, and each lookup has its own deadline of
   *               `longPollTimeout * 17/16` plus a second, covering the whole response, so the client should have no
   *               timeout shorter than that, and releasing a response shouldn't wait indefinitely for its body. With
   *               Ember, set both `withTimeout` and `withIdleConnectionTime` to `Duration.Inf` (its idle connection
   *               time, 60 seconds by default, also bounds the wait for the response's first bytes), and leave
   *               `withDrainTimeout` finite.
   * @tparam F the effect in which to operate
   * @return a new instance of `ConsulServiceDiscoveryAlg[F]`
   */
  def apply[F[_] : Temporal : LoggerFactory : Random : TracerProvider : MeterProvider](consulBaseUri: Uri,
                                                                                       longPollTimeout: FiniteDuration,
                                                                                       client: Client[F]): F[ConsulServiceDiscoveryAlg[F]] =
    DiscoveryMetrics[F].flatMap(withMetrics(consulBaseUri, longPollTimeout, client, _))

  /** Like `apply`, but records with the given `metrics` instead of building them with a `MeterProvider`. */
  private[consul] def withMetrics[F[_] : Temporal : LoggerFactory : Random : TracerProvider](consulBaseUri: Uri,
                                                                                            longPollTimeout: FiniteDuration,
                                                                                            client: Client[F],
                                                                                            metrics: DiscoveryMetrics[F],
                                                                                           ): F[ConsulServiceDiscoveryAlg[F]] =
    LoggerFactory[F]
      .create(LoggerName("com.dwolla.consul.ConsulServiceDiscoveryAlg"))
      .flatMap { implicit l =>
        LibraryTracer[F].flatMap { implicit tracer =>
          (Ref[F].of(DiscoveryProcess.first), Ref[F].of(Map.empty[ServiceName, Map[DiscoveryProcess, Long]])).mapN {
            new ConsulServiceDiscoveryAlgImpl(consulBaseUri, longPollTimeout, client, metrics, _, _)
          }
        }
      }

  private[consul] def serviceListUri(consulBase: Uri,
                                     serviceName: ServiceName,
                                     index: Option[ConsulIndex],
                                     longPollTimeout: FiniteDuration,
                                    ): Uri =
    consulBase / "v1" / "health" / "service" / serviceName +? OnlyHealthyServices +?? index +?? index.as(WaitPeriod(longPollTimeout))

  private val redactedUserInfo: Uri.UserInfo = Uri.UserInfo("REDACTED", "REDACTED".some)

  /**
   * The query parameters whose values are redacted, matched case-sensitively: `token`, in which Consul accepts an ACL
   * token, and the keys the semantic conventions say to redact from `url.full` by default.
   */
  private val sensitiveQueryParameters: Set[String] =
    Set("token", "X-Amz-Signature", "X-Amz-Credential", "X-Amz-Security-Token", "sig", "X-Goog-Signature")

  private def isSensitive(pair: (String, Option[String])): Boolean =
    sensitiveQueryParameters.contains(pair._1) && pair._2.isDefined

  /**
   * Rebuilding a query re-encodes every pair, so a query without a sensitive value is returned as it is, to render
   * exactly as written.
   */
  private def redactedQuery(query: Query): Query =
    if (query.pairs.exists(isSensitive))
      Query.fromVector(query.pairs.map {
        case pair @ (key, _) if isSensitive(pair) => key -> "REDACTED".some
        case pair => pair
      })
    else query

  /**
   * Renders `uri` with any user info replaced by `REDACTED:REDACTED` and the values of sensitive query parameters
   * (Consul's `token`, and the semantic conventions' defaults, such as `sig`) replaced by `REDACTED`. Every URI this
   * library renders on a span or in a log goes through it. The semantic conventions forbid user info in `url.full`,
   * and ask instrumentations to scrub other sensitive values they can identify.
   *
   * Exceptions are logged and recorded as the client raised them, and some carry parts of the URI: http4s's
   * `ConnectionFailure`, for one, puts the request's authority, including any user info, in its message.
   */
  private[consul] def redactedUriString(uri: Uri): String =
    uri
      .copy(
        authority = uri.authority.map(authority => authority.copy(userInfo = authority.userInfo.as(redactedUserInfo))),
        query = redactedQuery(uri.query),
      )
      .renderString
}

/** Numbers a discovery process by when it started, so the earliest running process for a service can be told apart. */
private final case class DiscoveryProcess(startOrder: Long) extends AnyVal {
  def next: DiscoveryProcess = DiscoveryProcess(startOrder + 1)
}

private object DiscoveryProcess {
  val first: DiscoveryProcess = DiscoveryProcess(0L)
}

private[consul] object AnsiColorCodes {
  val red = "\u001b[31m"
  val reset = "\u001b[0m"
}
