package com.dwolla.consul

import cats.data.NonEmptyChain
import cats.effect._
import cats.effect.std.Random
import cats.effect.testkit.TestControl
import cats.syntax.all._
import com.comcast.ip4s._
import io.circe.Json
import io.circe.syntax._
import munit.CatsEffectSuite
import org.http4s._
import org.http4s.client.Client
import org.http4s.syntax.all._
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.noop.NoOpFactory
import org.typelevel.otel4s.AttributeKey
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.sdk.testkit.trace.TracesTestkit
import org.typelevel.otel4s.sdk.trace.data.SpanData
import org.typelevel.otel4s.trace.{SpanKind, StatusCode, TracerProvider}

import scala.concurrent.duration._

class ConsulServiceDiscoveryAlgTracingSpec extends CatsEffectSuite {
  import ConsulApi.ScriptedOutcome._

  private implicit val noopMeterProvider: MeterProvider[IO] = MeterProvider.noop[IO]

  private val continuallyUpdatingSpanName = "com.dwolla.consul.ConsulServiceDiscoveryAlg.continuallyUpdating"
  private val lookupSpanName = "com.dwolla.consul.ConsulServiceDiscoveryAlg.lookup"
  private val awaitingSpanName = "awaiting_service_availability"

  private val serviceNameKey = AttributeKey[String]("consul.service.name")
  private val urlFullKey = AttributeKey[String]("url.full")
  private val httpRequestMethodKey = AttributeKey[String]("http.request.method")

  private val serviceName = ServiceName("traced-service")
  private val longPollTimeout = 5.seconds
  private val consulBase = uri"http://consul.example:8500"
  private val service =
    ConsulApi.Service(
      serviceName,
      ip"10.0.0.1".some,
      ip"10.0.0.2",
      port"8080",
      isHealthy = true,
    )
  private val answers: ConsulApi.ScriptedOutcome = Answers(Vector(service))

  /** Runs `f` with a tracer provider that records spans in memory, then returns the spans finished along the way. */
  private def traced[A](f: TracerProvider[IO] => IO[A]): IO[(A, List[SpanData])] =
    TracesTestkit.inMemory[IO]().use { testkit =>
      f(testkit.tracerProvider).product(testkit.finishedSpans)
    }

  private def consulReturning(states: NonEmptyChain[Vector[ConsulApi.Service]]): Resource[IO, Client[IO]] =
    Random.scalaUtilRandomSeedInt[IO](42).toResource.flatMap { implicit random =>
      ConsulApi[IO](states, stateChangeRate = 10.seconds).map(consulApi => Client.fromHttpApp(consulApi.app))
    }

  private def alg(consulBaseUri: Uri, client: Client[IO])
                 (implicit tracerProvider: TracerProvider[IO]): IO[ConsulServiceDiscoveryAlg[IO]] =
    Random.scalaUtilRandomSeedInt[IO](42).flatMap { implicit random =>
      implicit val loggerFactory: LoggerFactory[IO] = NoOpFactory[IO]
      ConsulServiceDiscoveryAlg(consulBaseUri, longPollTimeout, client)
    }

  private def named(name: String)(spans: List[SpanData]): List[SpanData] = spans.filter(_.name == name)

  private def attribute(key: AttributeKey[String])(span: SpanData): Option[String] =
    span.attributes.elements.get(key).map(_.value)

  private def failedWithException(span: SpanData): Boolean =
    span.status.status == StatusCode.Error && span.events.elements.exists(_.name == "exception")

  private def parentOf(candidates: List[SpanData])(span: SpanData): Option[SpanData] =
    candidates.find(candidate => span.parentSpanContext.contains(candidate.spanContext))

  test("each background lookup runs in a new root span linked to the span that acquired it") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        for {
          tracer <- tracerProvider.get("test")
          alg <- alg(consulBase, client)
          _ <- tracer.span("caller").surround(alg.authoritiesForService(serviceName).use(identity))
        } yield ()
      }
    }

    TestControl.executeEmbed(program).map { case (_, spans) =>
      val callers = named("caller")(spans)
      assertEquals(callers.length, 1, spans)
      val caller = callers.head
      val roots = named(continuallyUpdatingSpanName)(spans)
      val lookups = named(lookupSpanName)(spans)

      assert(roots.nonEmpty, spans)
      assert(lookups.nonEmpty, spans)
      roots.foreach { root =>
        assertEquals(root.parentSpanContext, None)
        assert(root.links.elements.map(_.spanContext).contains(caller.spanContext), root)
        assertNotEquals(root.spanContext.traceIdHex, caller.spanContext.traceIdHex)
        assertEquals(attribute(serviceNameKey)(root), serviceName.value.some)
      }
      lookups.foreach { lookup =>
        assert(lookup.parentSpanContext.exists(parent => roots.exists(_.spanContext == parent)), lookup)
        assertEquals(lookup.kind, SpanKind.Client)
      }
      (roots ++ lookups).foreach { span =>
        assertEquals(span.instrumentationScope.name, "com.dwolla.consul")
        // qualified because org.http4s._ brings http4s's own BuildInfo into scope
        assertEquals(span.instrumentationScope.version, com.dwolla.consul.BuildInfo.version.some)
      }
    }
  }

  test("an instrumented Consul client's spans belong to the background root span, not to the caller's trace") {
    val clientSpanName = "consul-client-request"
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        for {
          tracer <- tracerProvider.get("test")
          // stands in for an otel4s-instrumented http4s client, which records a span for each request under the current context
          instrumentedClient = Client[IO](request => tracer.span(clientSpanName).surround(IO.unit).toResource >> client.run(request))
          alg <- alg(consulBase, instrumentedClient)
          _ <- tracer.span("caller").surround(alg.authoritiesForService(serviceName).use(identity))
        } yield ()
      }
    }

    TestControl.executeEmbed(program).map { case (_, spans) =>
      val callers = named("caller")(spans)
      assertEquals(callers.length, 1, spans)
      val caller = callers.head
      val lookups = named(lookupSpanName)(spans)
      val clientSpans = named(clientSpanName)(spans)

      assert(clientSpans.nonEmpty, spans)
      clientSpans.foreach { clientSpan =>
        assertNotEquals(clientSpan.spanContext.traceIdHex, caller.spanContext.traceIdHex, clientSpan)
        assert(parentOf(lookups)(clientSpan).isDefined, clientSpan)
      }
    }
  }

  test("a background lookup started outside any span is a root with no links") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        alg(consulBase, client).flatMap(_.authoritiesForService(serviceName).use(identity))
      }
    }

    TestControl.executeEmbed(program).map { case (authorities, spans) =>
      val roots = named(continuallyUpdatingSpanName)(spans)

      assertEquals(authorities.length, 1)
      assert(roots.nonEmpty, spans)
      roots.foreach { root =>
        assertEquals(root.parentSpanContext, None)
        assertEquals(root.links.elements, Vector.empty)
      }
    }
  }

  test("the lookup span records the service name, the request URL, and the method") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        alg(consulBase, client).flatMap(_.authoritiesForService(serviceName).use(identity))
      }
    }

    TestControl.executeEmbed(program).map { case (_, spans) =>
      val lookups = named(lookupSpanName)(spans)
      val firstLookupUrl = ConsulServiceDiscoveryAlg.serviceListUri(consulBase, serviceName, None, longPollTimeout).renderString

      assert(lookups.nonEmpty, spans)
      lookups.foreach { lookup =>
        assertEquals(attribute(serviceNameKey)(lookup), serviceName.value.some)
        assertEquals(attribute(httpRequestMethodKey)(lookup), "GET".some)
      }
      assert(lookups.flatMap(attribute(urlFullKey)).contains(firstLookupUrl), lookups)
    }
  }

  test("url.full redacts credentials in the Consul base URI") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        alg(uri"http://user:secret@consul.example:8500", client).flatMap(_.authoritiesForService(serviceName).use(identity))
      }
    }

    TestControl.executeEmbed(program).map { case (_, spans) =>
      val lookupUrls = named(lookupSpanName)(spans).map(attribute(urlFullKey))

      assert(lookupUrls.nonEmpty, spans)
      lookupUrls.foreach { url =>
        assert(url.exists(_.startsWith("http://REDACTED:REDACTED@consul.example:8500/v1/health/service/")), url)
      }
      spans.flatMap(_.attributes.elements.toList).foreach { attribute =>
        assert(!attribute.value.toString.contains("secret"), attribute)
      }
    }
  }

  test("url.full redacts an ACL token in the Consul base URI's query") {
    val token = "0b1d6f3e-ce4a-4b8a-9c0e-5a3a3f8a2e11"
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        alg(consulBase.withQueryParam("token", token), client).flatMap(_.authoritiesForService(serviceName).use(identity))
      }
    }

    TestControl.executeEmbed(program).map { case (authorities, spans) =>
      val lookupUrls = named(lookupSpanName)(spans).map(attribute(urlFullKey))

      assertEquals(authorities.length, 1)
      assert(lookupUrls.nonEmpty, spans)
      lookupUrls.foreach { url =>
        assert(url.exists(_.contains("token=REDACTED")), url)
      }
      spans.flatMap(_.attributes.elements.toList).foreach { attribute =>
        assert(!attribute.value.toString.contains(token), attribute)
      }
    }
  }

  test("each retry attempt runs in its own root span linked to the span that acquired it, and a failed attempt marks its lookup and root as errors") {
    val program = traced { implicit tracerProvider =>
      ConsulApi.scripted(Vector(failsImmediately, failsImmediately, failsImmediately, answers)).flatMap { case (client, requests) =>
        for {
          tracer <- tracerProvider.get("test")
          alg <- alg(consulBase, client)
          // at 10 s, a backoff sleep is in progress, so every attempt so far has finished its spans
          result <- tracer.span("caller").surround {
            alg.authoritiesForService(serviceName).use(getter => IO.sleep(10.seconds) >> (getter, requests).tupled)
          }
        } yield result
      }
    }

    TestControl.executeEmbed(program).map { case ((authorities, requests), spans) =>
      val callers = named("caller")(spans)
      assertEquals(callers.length, 1, spans)
      val caller = callers.head
      val roots = named(continuallyUpdatingSpanName)(spans)
      val lookups = named(lookupSpanName)(spans)
      val (failedLookups, succeededLookups) = lookups.partition(failedWithException)

      assertEquals(authorities.length, 1)
      assert(requests.length > 4, requests)
      assert(failedLookups.nonEmpty, spans)
      assert(succeededLookups.nonEmpty, spans)
      assertEquals(roots.length, requests.length, spans)
      assertEquals(roots.length, lookups.length, spans)
      assertEquals(roots.map(_.spanContext.traceIdHex).distinct.length, roots.length, roots)
      assertEquals(lookups.flatMap(parentOf(roots)).distinct.length, lookups.length, spans)
      failedLookups.foreach { lookup =>
        assert(parentOf(roots)(lookup).exists(failedWithException), spans)
      }
      roots.foreach { root =>
        assert(root.links.elements.map(_.spanContext).contains(caller.spanContext), root)
      }
    }
  }

  test("a lookup that skips entries it can't decode does not mark its spans as errors") {
    val body = Json.arr(service.asJson, ConsulServiceDiscoveryAlgSpec.hostnameEntry)

    val program = traced { implicit tracerProvider =>
      ConsulApi.scripted(Vector(AnswersWith(body), NeverAnswers)).flatMap { case (client, _) =>
        alg(consulBase, client).flatMap(_.authoritiesForService(serviceName).use(_ => IO.sleep(1.second)).timeout(1.minute))
      }
    }

    TestControl.executeEmbed(program).map { case (_, spans) =>
      // the lookup that skips, and the one that follows it, still in flight at release
      val lookups = named(lookupSpanName)(spans)

      assertEquals(lookups.length, 2, spans)
      (lookups ++ named(continuallyUpdatingSpanName)(spans)).foreach { span =>
        assertEquals(span.status.status, StatusCode.Unset, span)
        assertEquals(span.events.elements, Vector.empty, span)
      }
    }
  }

  test("releasing the resource while a lookup is in flight does not mark the background spans as errors") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        alg(consulBase, client).flatMap {
          // after the first lookup, the next one long-polls Consul for up to longPollTimeout, so it is in flight here
          _.authoritiesForService(serviceName).use(_ => IO.sleep(1.second))
        }
      }
    }

    TestControl.executeEmbed(program).map { case (_, spans) =>
      val roots = named(continuallyUpdatingSpanName)(spans)
      val longPollUrl = ConsulServiceDiscoveryAlg.serviceListUri(consulBase, serviceName, ConsulIndex(1L).some, longPollTimeout).renderString
      val inFlightLookups = named(lookupSpanName)(spans).filter(attribute(urlFullKey)(_).contains(longPollUrl))
      val inFlightRoots = inFlightLookups.flatMap(parentOf(roots))

      assertEquals(inFlightLookups.length, 1, spans)
      assertEquals(inFlightRoots.length, 1, spans)
      (inFlightRoots ++ inFlightLookups).foreach { span =>
        assertEquals(span.status.status, StatusCode.Unset, span)
        assertEquals(span.events.elements, Vector.empty, span)
      }
    }
  }

  test("a caller waiting for the first instance records awaiting_service_availability in its own trace") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain(Vector.empty, Vector(service))).use { client =>
        for {
          tracer <- tracerProvider.get("test")
          alg <- alg(consulBase, client)
          authority <- tracer.span("caller").surround(alg.authorityForService(serviceName).use(identity))
        } yield authority
      }
    }

    TestControl.executeEmbed(program).map { case (authority, spans) =>
      val callers = named("caller")(spans)
      assertEquals(callers.length, 1, spans)
      val caller = callers.head
      val awaiting = named(awaitingSpanName)(spans)

      assertEquals(authority.port, 8080.some)
      assertEquals(awaiting.length, 1, spans)
      awaiting.foreach { span =>
        assertEquals(span.parentSpanContext, caller.spanContext.some)
        assertEquals(attribute(serviceNameKey)(span), serviceName.value.some)
      }
    }
  }

  test("the first caller of a new discovery process records one awaiting_service_availability span covering the first lookup") {
    val program = traced { implicit tracerProvider =>
      ConsulApi.scripted(Vector(AnswersAfter(2.seconds, Vector(service)), NeverAnswers)).flatMap { case (client, _) =>
        alg(consulBase, client).flatMap(_.authorityForService(serviceName).use(identity))
      }
    }

    TestControl.executeEmbed(program).map { case (authority, spans) =>
      val awaiting = named(awaitingSpanName)(spans)

      assertEquals(authority.port, 8080.some)
      assertEquals(awaiting.map(span => span.endTimestamp.map(_ - span.startTimestamp)), List(2.seconds.some), spans)
    }
  }

  test("a caller that arrives once the first lookup has found instances records no awaiting_service_availability span") {
    val program = traced { implicit tracerProvider =>
      consulReturning(NonEmptyChain.one(Vector(service))).use { client =>
        alg(consulBase, client).flatMap(_.authorityForService(serviceName).use(getter => IO.sleep(1.second) >> getter))
      }
    }

    TestControl.executeEmbed(program).map { case (authority, spans) =>
      assertEquals(authority.port, 8080.some)
      assertEquals(named(awaitingSpanName)(spans), List.empty[SpanData])
    }
  }

  test("releasing the resource during a backoff sleep finalizes promptly with tracing on") {
    val program = traced { implicit tracerProvider =>
      ConsulApi.scripted(Vector(answers)).flatMap { case (client, requests) =>
        alg(consulBase, client).flatMap {
          _.authoritiesForService(serviceName).allocated.flatMap { case (_, release) =>
            for {
              _ <- IO.sleep(20.seconds)
              before <- IO.monotonic
              requestsBefore <- requests
              _ <- IO(assertEquals(requestsBefore.length, 8)) // 1 success + 7 failures, the last at 15.75 s, so a 16 s backoff is in progress
              _ <- release
              after <- IO.monotonic
              requestsAfter <- requests
            } yield (after - before, requestsAfter.length - requestsBefore.length)
          }
        }
      }
    }

    TestControl.executeEmbed(program).map { case ((releaseDuration, requestsDuringRelease), spans) =>
      assertEquals(releaseDuration, Duration.Zero)
      assertEquals(requestsDuringRelease, 0)
      spans.filter(_.status.status == StatusCode.Error).foreach { span =>
        assert(failedWithException(span), span) // an error comes from a failed lookup, never from the release
      }
    }
  }
}
