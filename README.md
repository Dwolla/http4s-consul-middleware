# http4s Consul Middleware

Middleware for http4s to allow users to discover the host and port for an HTTP request using Consul service discovery.

The middleware rewrites URIs of the form `consul://service-name/path` to an HTTP URI, using Consul
to discover an available instance of the service `service-name`. For example, if Consul knew about
a service named `httpd` available at `127.0.0.1:80`, a request made to `consul://httpd/example/path`
would be rewritten and requested from `http://127.0.0.1:80/example/path`.

Discovery skips, with a warning, any Consul entry where neither `Service.Address` nor `Node.Address` is an IP address,
or whose port is invalid. If Consul returns entries and every one of them is like that, the lookup fails instead: it is
retried with backoff, and the instances already known stay in use.

## Usage

http4s middleware wrap an underlying `Client[F]`, so we need to have such a client available. Consul's
API uses "[blocking queries](https://www.consul.io/api/features/blocking)" implemented via long polling
to immediately notify listeners when its internal state changes. For this reason, we recommend constructing a second
`Client[F]` for `ConsulServiceDiscoveryAlg`, with no timeouts that could cut a blocking query short.

Consul holds a blocking query until its state changes or the wait (`longPollTimeout`) runs out, plus up to 1/16 more
of random jitter, and sends nothing until it answers. `ConsulServiceDiscoveryAlg` gives each lookup its own deadline,
`longPollTimeout * 17/16` plus a second, covering the whole response, including its body, and retries a lookup that
misses it. With Ember, turn off both `withTimeout` (the time to receive the response headers) and
`withIdleConnectionTime` (the time between socket reads or writes, which also bounds the wait for the first byte of
the response, and defaults to 60 seconds) by setting them to `Duration.Inf`, as below, but leave `withDrainTimeout`
finite (5 seconds by default): Ember drains a response when it's released, even one whose lookup missed its deadline, so
a stalled response delays the retry by up to that long, and Ember logs an error when the drain times out; with no drain
timeout it would hang the lookup. With another client, make sure it has no timeout shorter than
`longPollTimeout * 17/16` plus a second, and that releasing a response doesn't wait indefinitely for its body.

If Consul needs an ACL token, send it in the `X-Consul-Token` header, added by the client you pass to
`ConsulServiceDiscoveryAlg` (for example, with a small client middleware), rather than putting credentials in the
Consul base URI. The library redacts credentials from the URIs it records, but exceptions are logged and recorded as
the client raised them, and some include the URI's user info.

```scala
import cats.effect._, cats.syntax.all._, cats.effect.std._
import com.dwolla.consul.ConsulServiceDiscoveryAlg
import com.dwolla.consul.http4s.ConsulMiddleware
import fs2.Stream
import fs2.io.net.Network
import org.http4s.Method.GET, org.http4s.client.Client, org.http4s.ember.client.EmberClientBuilder, org.http4s.syntax.all._, org.http4s.client.dsl.io._
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.noop.NoOpFactory
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import scala.concurrent.duration._

object ConsulExample extends IOApp.Simple {
  val exampleConsulUri = uri"consul://httpd/"

  // ConsulServiceDiscoveryAlg bounds each lookup itself, so this client turns off Ember's header and idle timeouts
  def longPollClient[F[_] : Async : Network]: Resource[F, Client[F]] =
    EmberClientBuilder.default[F].withTimeout(Duration.Inf).withIdleConnectionTime(Duration.Inf).build

  def typicalClient[F[_] : Async : Network]: Resource[F, Client[F]] =
    EmberClientBuilder.default[F].withTimeout(20.seconds).build

  def consulServiceDiscoveryAlg[F[_] : Async : Network : LoggerFactory : Random : TracerProvider : MeterProvider]: Resource[F, ConsulServiceDiscoveryAlg[F]] =
    longPollClient[F].evalMap(ConsulServiceDiscoveryAlg(uri"http://localhost:8500", 1.minute, _))

  def consulAwareClient[F[_] : Async : Network : LoggerFactory : Random : TracerProvider : MeterProvider]: Resource[F, Client[F]] =
    (consulServiceDiscoveryAlg[F], typicalClient[F])
      .parMapN(ConsulMiddleware(_)(_))
      .flatten

  // in a real app you'd use a real LoggerFactory, such as log4cats-slf4j's Slf4jFactory
  implicit val loggerFactory: LoggerFactory[IO] = NoOpFactory[IO]

  // in a real app you'd use a real TracerProvider, such as the one from an otel4s SDK built with
  // OpenTelemetrySdk.autoConfigured (see otel4s's documentation, or the example apps in this repository's tests)
  implicit val tracerProvider: TracerProvider[IO] = TracerProvider.noop[IO]

  // likewise, a real app would use the SDK's MeterProvider; MeterProvider.noop turns metrics off
  implicit val meterProvider: MeterProvider[IO] = MeterProvider.noop[IO]

  override def run: IO[Unit] =
    Random.scalaUtilRandom[IO].flatMap { implicit random =>
      Stream.resource(consulAwareClient[IO])
        .flatMap { client =>
          // make a GET call to consul://httpd/, every 2 seconds, until shut down
          //
          // if you change the state of the Consul cluster by registering
          // or de-registering services named "httpd", you should see the
          // requests going to different endpoints over time.

          Stream.repeatEval(client.successful(GET(exampleConsulUri))
            .flatMap {
              case true => IO.println("success")
              case false => IO.println("failure")
            })
            .metered(2.seconds)
        }
        .compile
        .drain
    }
}
```

### Metrics

`ConsulServiceDiscoveryAlg` records these metrics with its implicit otel4s `MeterProvider[F]`, under the same
instrumentation scope as its spans (`com.dwolla.consul` and the library's version). Pass `MeterProvider.noop` to turn
metrics off.

| Name                            | Instrument               | Unit         | Attributes                          |
|---------------------------------|--------------------------|--------------|-------------------------------------|
| `consul.service.instance.count` | `Long` observable gauge  | `{instance}` | `consul.service.name`               |
| `consul.service.wait.duration`  | `Double` histogram       | `s`          | `consul.service.name`, `error.type` |
| `consul.lookup.failures`        | `Long` counter           | `{failure}`  | `consul.service.name`, `error.type` |

- `consul.service.instance.count` is the number of healthy instances background discovery knows for the service (entries
  it skipped because they couldn't be decoded aren't counted). When more than one internal poller runs for the same
  service, it's the most any of them last found. It's an observable gauge, so it's reported at every collection from the
  service's first completed lookup on, and it stops being reported, rather than reporting 0, once discovery for the
  service is released: a 0 always means Consul found no healthy instances. The exception is otel4s-sdk 0.19 with delta
  temporality, which keeps exporting an observable gauge's last observation after its callback is released, so there a
  released service's last count stays in the export; with cumulative temporality, the default for the otel4s SDK's OTLP
  exporter, or with the OpenTelemetry Java SDK (through otel4s-oteljava) under either temporality, the series stops. The
  series is keyed only by service name, so two `ConsulServiceDiscoveryAlg`s in one app (for example, one per datacenter)
  that discover the same service share it: each observes its own count, and the exported value is whichever observation
  the SDK keeps (the last one), not their sum.
- `consul.service.wait.duration` records how long a caller of `authorityForService` (and so a request through the
  middleware) waited for an instance of the service to become known, including while a new discovery process makes
  its first lookup, so the first request for a service usually records a wait. Callers that didn't have to wait record
  nothing. A wait that ended without an instance is recorded too, with `error.type` set: `canceled` when the caller
  was canceled (for example, by its request timeout), or the exception's fully qualified class name when the wait
  failed. Waits that got an instance have no `error.type`. Its bucket boundaries are the ones the semantic conventions
  advise for HTTP request durations (5 ms to 10 s), plus 30 and 60 s.
- `consul.lookup.failures` counts each failed background lookup attempt, including timeouts. `error.type` is the
  exception's fully qualified class name.

## Upgrading from 0.3

1.0 replaces natchez with [otel4s](https://typelevel.org/otel4s/). It is a binary- and source-breaking release, and
Scala 2.12 is no longer published (Scala 3 and 2.13 remain).

- Every constructor (`ConsulServiceDiscoveryAlg`, `ConsulUriResolver`, `ConsulMiddleware`, and the smithy4s
  `ConsulMiddleware`) now takes an implicit otel4s `TracerProvider[F]`. In 0.3, `ConsulServiceDiscoveryAlg` took an
  explicit `entryPoint: EntryPoint[F]` argument and needed an implicit `Local[F, Span[F]]`, and the resolver and
  middlewares needed a natchez `Trace[F]`. The `entryPoint` argument and the `Local` and `Trace` requirements are gone.
  Pass `TracerProvider.noop` to turn tracing off. The library's spans use the instrumentation scope
  `com.dwolla.consul` and the library's version.
- 0.3's `ConsulServiceDiscoveryAlg` overload without an `EntryPoint` did not trace background lookups; in 1.0, given a
  real `TracerProvider`, the background process records a root span for each long-poll of each service, linked to the
  span that started it. Give `ConsulServiceDiscoveryAlg` the same `TracerProvider` as the rest of your app. Only a real
  tracer can move the background process out of the trace that started it, so if `ConsulServiceDiscoveryAlg` gets
  `TracerProvider.noop` while its `Client[F]` is instrumented with a real provider, the client's spans join the trace of
  the request that first looked up the service, for as long as discovery runs.
- `authorityForService` no longer waits for Consul before it's acquired. It returns as soon as its background process
  has started, and its getter waits until an instance is known, whether the first lookup hasn't succeeded yet or
  Consul reports no instances. A lookup doesn't succeed if none of the instances Consul reports can be decoded.
  `authoritiesForService` still waits for the first successful lookup. An app that acquired `authorityForService` at
  startup used to hold startup until Consul answered; now it can start, and possibly pass a health check, while Consul
  is down. To hold startup again, either:
  - call the getter once before declaring the app ready, e.g. `authorityForService(name).evalTap(identity)`. That waits
    until an instance is known, which is stricter than before: 0.3's acquisition returned even when Consul answered
    with no instances; or
  - acquire `authoritiesForService(name)`, which still waits for the first successful lookup, as before. It runs its own
    background process, separate from `authorityForService`'s.

  The middlewares and `ConsulUriResolver` start discovery lazily, per request, through their `KeyPool`, so apps that
  use only those never held startup for Consul, and still don't. One thing does change for them: a request canceled
  while it waits for an instance (for example, by its timeout while Consul is down) now returns a running discovery
  process to the pool for the next request, where before, canceling the blocked acquisition shut that process down.
- Span names are unchanged: `com.dwolla.consul.ConsulServiceDiscoveryAlg.continuallyUpdating` (a background root span),
  `com.dwolla.consul.ConsulServiceDiscoveryAlg.lookup`, `awaiting_service_availability`, and
  `com.dwolla.consul.ConsulUriResolver.resolve`.
- The lookup span is now `SpanKind.Client`.
- Span attributes are now `consul.service.name`, `url.full`, `http.request.method`, `uri.original`, and
  `uri.resolved`. The other attributes from 0.3 are no longer set. Every URI the library records (`url.full`,
  `uri.original`, and `uri.resolved`) has its user info redacted, along with the values of Consul's `token` query
  parameter and of the query parameters the semantic conventions say to redact by default (such as `sig`).
  Exceptions are logged and recorded as the HTTP client raised them, though, and some include parts of the request
  URI: http4s's `ConnectionFailure`, for one, includes the authority, with any user info, in its message. So prefer
  sending a Consul ACL token in the `X-Consul-Token` header, added by the client you pass in, over putting credentials
  in the Consul base URI.
- An error marks a span as Error and records the exception. Cancelling background discovery (for example, by releasing
  its resource) does not mark its spans as errors, but cancelling a caller's resolve does.
- The companions provide otel4s `Attribute` instances for your own spans: `ServiceName` → `consul.service.name`,
  `WaitPeriod` → `consul.wait.seconds` (in whole seconds), and `ConsulIndex` has an `Attribute.From` only, with no key.
- `ServiceName`, `ConsulIndex`, and `WaitPeriod` are now plain `AnyVal` case classes, and the newtypes dependency is
  gone. Typical use (`ServiceName("x")`, `.value`, string interpolation) is source-compatible.
  `ConsulIndexIncrement` is gone, `ServiceName.unapply(String)` is gone, and so are the
  `ServiceName.Type`, `ConsulIndex.Type`, and `WaitPeriod.Type` aliases.
- Removed: the `@deprecated` constructor overloads, `AbstractConsulServiceDiscoveryAlg`, and the natchez
  `TraceableValue` instances (the otel4s `Attribute` instances above replace them). `AnsiColorCodes` and
  `ThirdPartyTypeCodecs` are now internal to the library, and the circe encoders it defined for ip4s `IpAddress` and
  `Port` and for `Uri.Authority` are gone.
- `ConsulServiceDiscoveryAlg` now also takes an implicit otel4s `MeterProvider[F]`, and records the metrics described
  under [Metrics](#metrics). Pass `MeterProvider.noop` to turn metrics off.
- Configure the Consul client without timeouts that could cut off a blocking query. Discovery now bounds each lookup,
  including reading Consul's response, by `longPollTimeout` plus Consul's jitter and one second. With Ember, turn off
  `withTimeout` and `withIdleConnectionTime` as shown in [Usage](#usage), and keep `withDrainTimeout` finite. Don't make
  that change on 0.3, whose deadline doesn't cover the response body.
- The natchez and cats-mtl dependencies are gone.
