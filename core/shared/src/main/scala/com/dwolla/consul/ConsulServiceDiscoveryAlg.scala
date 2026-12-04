package com.dwolla.consul

import cats.effect.kernel.Resource.ExitCase
import cats.effect.std.{Random, Supervisor}
import cats.effect.syntax.all._
import cats.effect._
import cats.syntax.all._
import cats.{Applicative, Monad, ~>}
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
import org.typelevel.otel4s.semconv.attributes.{HttpAttributes, UrlAttributes}
import org.typelevel.otel4s.trace.{SpanFinalizer, SpanKind, StatusCode, Tracer, TracerProvider}

import scala.concurrent.duration._

trait ConsulServiceDiscoveryAlg[F[_]] { self =>
  /**
   * Starts a background process that will continually refresh the set of available instances of the given service.
   * The background process will live as long as the `cats.effect.Resource[F, F[Vector[Uri.Authority]]]` is in scope.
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
   * If no instances are available, the getter semantically blocks until one is available.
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
                                                                                       ) extends ConsulServiceDiscoveryAlg[F] {
  private sealed trait ConsulState
  private object ConsulState {
    def await: F[AwaitingValue] = Deferred[F, Vector[Uri.Authority]].map(AwaitingValue(_))
  }
  private case class KnownValue(uris: Vector[Uri.Authority]) extends ConsulState
  private case class AwaitingValue(deferred: Deferred[F, Vector[Uri.Authority]]) extends ConsulState

  private def buildStateRef(uriAuthoritySignal: Signal[F, Vector[Uri.Authority]],
                            supervisor: Supervisor[F],
                           ): F[Ref[F, ConsulState]] =
    ConsulState.await
      .flatMap(Ref[F].of[ConsulState])
      .flatTap { stateRef =>
        supervisor.supervise {
          uriAuthoritySignal
            .discrete
            .evalMap[F, Unit] {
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
            .compile
            .drain
        }
      }

  override def authorityForService(serviceName: ServiceName): Resource[F, F[Uri.Authority]] =
    Supervisor[F].flatMap { supervisor =>
      continuallyUpdating(serviceName, consulBaseUri, longPollTimeout, client)
        .evalMap[F[Uri.Authority]] {
          buildStateRef(_, supervisor).map { // the getter needs to stay in F, so don't flatMap here!
            _.get.flatMap[Vector[Uri.Authority]] {
                case KnownValue(services) =>
                  services.pure[F]
                case AwaitingValue(d) =>
                  Tracer[F]
                    .span("awaiting_service_availability", Attribute.from(serviceName))
                    .surround(d.get)
              }
              .flatMap { services =>
                Random[F]
                  .betweenInt(0, services.length)
                  .map(services(_))
              }
          }
        }
        .onFinalize(Logger[F].trace(s"👋 shutting down authorityForService($serviceName)"))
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
   ]
   */
  private val consulAdditionalRandomWaitTimeFactor: Double = 17.0/16.0

  /**
   * Makes a request of the Consul API to retrieve the set of healthy instances for the given service.
   *
   * @param serviceName the service to look up in the Consul API
   * @param consulBase the base URI where the Consul API can be accessed, e.g. [[http://localhost:8500]]
   * @param index the index of the last known Consul state. If provided, Consul will interpret the request as a blocking query, and no response will be returned until Consul's state changes, or the [[longPollTimeout]] expires
   * @param longPollTimeout the maximum amount of time to wait before Consul should return a response
   * @param client the `org.http4s.client.Client[F]` used to interact with the Consul API. Should be configured not to timeout on blocking queries
   * @return a `Vector` containing the currently available instances of the service, and optionally the Consul state index
   */
  private def lookup(serviceName: ServiceName,
                     consulBase: Uri,
                     index: Option[ConsulIndex],
                     longPollTimeout: FiniteDuration,
                     client: Client[F],
                    ): F[(Vector[Uri.Authority], Option[ConsulIndex])] = {
    val requestUri = ConsulServiceDiscoveryAlg.serviceListUri(consulBase, serviceName, index, longPollTimeout)
    val req = Request[F](GET, requestUri)

    Logger[F].trace(s"📡 getting services for $serviceName from $requestUri") >>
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
            .timeout((longPollTimeout * consulAdditionalRandomWaitTimeFactor) + 1.second)
            .use { resp =>
              Logger[F].trace(s"📠 ${AnsiColorCodes.red}Consul response ${AnsiColorCodes.reset}") >>
                resp
                  .as[Json]
                  .flatMap {
                    _
                      .asArray
                      .toVector
                      .flatten
                      .traverse {
                        _.asAccumulating[Uri.Authority]
                          .toEither
                          .leftMap(Errors(_))
                          .liftTo[F]
                      }
                  }
                  .tupleRight(resp.headers.get[ConsulIndex])
            }
            .onError {
              case ex if !ex.isInstanceOf[java.util.concurrent.TimeoutException] =>
                Logger[F].error(ex)(s"📠 ${AnsiColorCodes.red}Consul response error${AnsiColorCodes.reset}")
            }
      }
  }

  private def logFinalizeCase(serviceName: ServiceName): ExitCase => F[Unit] = {
    case Resource.ExitCase.Succeeded => Logger[F].trace(s"👋 finalized Succeeded lookup($serviceName, …).client.run")
    case Resource.ExitCase.Errored(e) => Logger[F].trace(e)(s"👋 finalized Errored lookup($serviceName, …).client.run")
    case Resource.ExitCase.Canceled => Logger[F].trace(s"👋 finalized Canceled lookup($serviceName, …).client.run")
  }

  /**
   * Starts a background process tied to the scope of the returned `Resource` that will
   * long-poll the Consul API for updates to the set of available instances of the given
   * named service.
   *
   * @param serviceName the service to look up in the Consul API
   * @param consulBase the base URI where the Consul API can be accessed, e.g. [[http://localhost:8500]]
   * @param longPollTimeout the maximum amount of time to wait before Consul should return a response
   * @param client the `org.http4s.client.Client[F]` used to interact with the Consul API. Should be configured not to timeout on blocking queries
   * @return a `cats.effect.Resource` managing the background process and containing an effect to view the current set of available instances
   */
  private def continuallyUpdating(serviceName: ServiceName,
                                  consulBase: Uri,
                                  longPollTimeout: FiniteDuration,
                                  client: Client[F],
                                 ): Resource[F, Signal[F, Vector[Uri.Authority]]] =
    Stream.unfoldEval(none[ConsulIndex] -> maxRetryDelayWithoutInstances) { case (maybeIndex, maxRetryDelay) =>
        retryWithBackoff(maxRetryDelay) {
          inNewLinkedRootSpan(serviceName) { // since this is a background task, it doesn't make sense
                                             // to directly attach it to the trace that initially started it,
                                             // but linking it to the new root span is helpful
            lookup(serviceName, consulBase, maybeIndex, longPollTimeout, client)
          }
            .onError { case ex =>
              Logger[F].warn(ex)("🔥 An exception occurred getting service details from Consul; retrying")
            }
        }.map { case (authorities, nextIndex) =>
          val nextMaxRetryDelay = if (authorities.isEmpty) maxRetryDelayWithoutInstances else maxRetryDelayWithInstances
          (authorities, nextIndex -> nextMaxRetryDelay).some // this stream will unfold forever (well, until its Resource is finalized)
        }
      }
      .hold1Resource
      .map(_.changes)
      .onFinalize(Logger[F].trace(s"👋 shutting down continuallyUpdating($serviceName, …)"))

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
   * @param consulBaseUri the base URI of the Consul API to call to resolve service addresses
   * @param longPollTimeout how long to hold an open connection to the Consul API, waiting for a state change to be reported
   * @param client the http4s `Client[F]` used to make requests of the Consul API
   * @tparam F the effect in which to operate
   * @return a new instance of `ConsulServiceDiscoveryAlg[F]`
   */
  def apply[F[_] : Temporal : LoggerFactory : Random : TracerProvider](consulBaseUri: Uri,
                                                                       longPollTimeout: FiniteDuration,
                                                                       client: Client[F]): F[ConsulServiceDiscoveryAlg[F]] =
    LoggerFactory[F]
      .create(LoggerName("com.dwolla.consul.ConsulServiceDiscoveryAlg"))
      .flatMap { implicit l =>
        LibraryTracer[F].map { implicit tracer =>
          new ConsulServiceDiscoveryAlgImpl(consulBaseUri, longPollTimeout, client)
        }
      }

  private[consul] def serviceListUri(consulBase: Uri,
                                     serviceName: ServiceName,
                                     index: Option[ConsulIndex],
                                     longPollTimeout: FiniteDuration,
                                    ): Uri =
    consulBase / "v1" / "health" / "service" / serviceName +? OnlyHealthyServices +?? index +?? index.as(WaitPeriod(longPollTimeout))

  private val redactedUserInfo: Uri.UserInfo = Uri.UserInfo("REDACTED", "REDACTED".some)

  /** Consul accepts an ACL token in this query parameter. */
  private val tokenQueryParameter: String = "token"

  /**
   * Rebuilding a query re-encodes every pair, so a query without a token value is returned as it is, to render exactly
   * as written.
   */
  private def redactedQuery(query: Query): Query =
    if (query.pairs.exists { case (key, value) => key == tokenQueryParameter && value.isDefined })
      Query.fromVector(query.pairs.map {
        case (`tokenQueryParameter`, Some(_)) => tokenQueryParameter -> "REDACTED".some
        case pair => pair
      })
    else query

  /**
   * Renders `uri` with any user info replaced by `REDACTED:REDACTED` and the value of any `token` query parameter
   * replaced by `REDACTED`, so that a URI recorded on a span never carries credentials. The semantic conventions forbid
   * user info in `url.full`, and ask instrumentations to scrub other sensitive values they can identify, such as
   * Consul's `token`.
   */
  private[consul] def redactedUriString(uri: Uri): String =
    uri
      .copy(
        authority = uri.authority.map(authority => authority.copy(userInfo = authority.userInfo.as(redactedUserInfo))),
        query = redactedQuery(uri.query),
      )
      .renderString
}

@deprecated("no longer used since authorityForService semantics changed to block when no services are available", "v0.3.3")
abstract class AbstractConsulServiceDiscoveryAlg[F[_] : Random : Monad] extends ConsulServiceDiscoveryAlg[F] {
  override def authorityForService(serviceName: ServiceName): Resource[F, F[Uri.Authority]] =
    authoritiesForService(serviceName)
      .map { getCurrentValue =>
        for {
          services <- getCurrentValue
          randomIndex <- Random[F].betweenInt(0, services.length)
        } yield services(randomIndex)
      }
}

object AnsiColorCodes {
  val red = "\u001b[31m"
  val reset = "\u001b[0m"
}
