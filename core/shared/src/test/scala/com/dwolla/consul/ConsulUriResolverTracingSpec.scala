package com.dwolla.consul

import cats.effect._
import cats.effect.testkit.TestControl
import cats.syntax.all._
import munit.CatsEffectSuite
import org.http4s._
import org.http4s.syntax.all._
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.noop.NoOpFactory
import org.typelevel.log4cats.testing.TestingLoggerFactory
import org.typelevel.otel4s.AttributeKey
import org.typelevel.otel4s.sdk.testkit.trace.TracesTestkit
import org.typelevel.otel4s.sdk.trace.data.SpanData
import org.typelevel.otel4s.trace.{StatusCode, TracerProvider}

class ConsulUriResolverTracingSpec extends CatsEffectSuite {
  private val resolveSpanName = "com.dwolla.consul.ConsulUriResolver.resolve"

  private val uriOriginalKey = AttributeKey[String]("uri.original")
  private val uriResolvedKey = AttributeKey[String]("uri.resolved")

  private val authority = Uri.Authority(host = Uri.RegName("svc.example"), port = 8080.some)

  /** A discovery algebra that always yields `authority`, whatever service is asked for. */
  private val fixedAuthority: ConsulServiceDiscoveryAlg[IO] = new ConsulServiceDiscoveryAlg[IO] {
    override def authoritiesForService(serviceName: ServiceName): Resource[IO, IO[Vector[Uri.Authority]]] =
      Vector(authority).pure[IO].pure[Resource[IO, *]]

    override def authorityForService(serviceName: ServiceName): Resource[IO, IO[Uri.Authority]] =
      authority.pure[IO].pure[Resource[IO, *]]
  }

  /** A discovery algebra whose getter always fails, whatever service is asked for. */
  private val failingLookup: ConsulServiceDiscoveryAlg[IO] = new ConsulServiceDiscoveryAlg[IO] {
    private val failure = new NoSuchElementException("no instances available")

    override def authoritiesForService(serviceName: ServiceName): Resource[IO, IO[Vector[Uri.Authority]]] =
      failure.raiseError[IO, Vector[Uri.Authority]].pure[Resource[IO, *]]

    override def authorityForService(serviceName: ServiceName): Resource[IO, IO[Uri.Authority]] =
      failure.raiseError[IO, Uri.Authority].pure[Resource[IO, *]]
  }

  /** Runs `f` with a tracer provider that records spans in memory, then returns the spans finished along the way. */
  private def traced[A](f: TracerProvider[IO] => IO[A]): IO[(A, List[SpanData])] =
    TracesTestkit.inMemory[IO]().use { testkit =>
      f(testkit.tracerProvider).product(testkit.finishedSpans)
    }

  private def resolver(discovery: ConsulServiceDiscoveryAlg[IO])
                      (implicit tracerProvider: TracerProvider[IO]): Resource[IO, ConsulUriResolver[IO]] = {
    implicit val loggerFactory: LoggerFactory[IO] = NoOpFactory[IO]
    ConsulUriResolver(discovery)
  }

  /** Resolves `uri` without tracing, then returns the resolved URI and every message logged along the way. */
  private def resolveLogging(uri: Uri): IO[(Uri, Vector[TestingLoggerFactory.LogMessage])] =
    TestingLoggerFactory.ref[IO]().flatMap { implicit loggerFactory: TestingLoggerFactory[IO] =>
      implicit val tracerProvider: TracerProvider[IO] = TracerProvider.noop[IO]
      ConsulUriResolver(fixedAuthority)
        .use(_.resolve(uri))
        .product(loggerFactory.logged)
    }

  private val token = "0b1d6f3e-ce4a-4b8a-9c0e-5a3a3f8a2e11"

  private def assertNoCredentialsLogged(logged: Vector[TestingLoggerFactory.LogMessage]): Unit = {
    assert(logged.nonEmpty, logged)
    logged.foreach { message =>
      assert(!message.message.contains("secret"), message)
      assert(!message.message.contains(token), message)
    }
  }

  private def named(name: String)(spans: List[SpanData]): List[SpanData] = spans.filter(_.name == name)

  private def attribute(key: AttributeKey[String])(span: SpanData): Option[String] =
    span.attributes.elements.get(key).map(_.value)

  test("resolving a consul URI records a resolve span in the caller's trace with the original and resolved URIs") {
    val program = traced { implicit tracerProvider =>
      resolver(fixedAuthority).use { resolver =>
        tracerProvider.get("test").flatMap { tracer =>
          tracer.span("caller").surround(resolver.resolve(uri"consul://svc/path"))
        }
      }
    }

    TestControl.executeEmbed(program).map { case (resolved, spans) =>
      val callers = named("caller")(spans)
      assertEquals(callers.length, 1, spans)
      val caller = callers.head
      val resolves = named(resolveSpanName)(spans)

      assertEquals(resolved, uri"http://svc.example:8080/path")
      assertEquals(resolves.length, 1, spans)
      resolves.foreach { resolve =>
        assertEquals(resolve.parentSpanContext, caller.spanContext.some)
        assertEquals(attribute(uriOriginalKey)(resolve), "consul://svc/path".some)
        assertEquals(attribute(uriResolvedKey)(resolve), "http://svc.example:8080/path".some)
      }
    }
  }

  test("a non-consul URI passes through unchanged and records no span") {
    val original = uri"https://example.com/path?query=value"
    val program = traced { implicit tracerProvider =>
      resolver(fixedAuthority).use(_.resolve(original))
    }

    TestControl.executeEmbed(program).map { case (resolved, spans) =>
      assertEquals(resolved, original)
      assertEquals(spans, Nil)
    }
  }

  test("the resolve span redacts user info in the URIs it records") {
    val program = traced { implicit tracerProvider =>
      resolver(fixedAuthority).use(_.resolve(uri"consul://user:secret@svc/path"))
    }

    TestControl.executeEmbed(program).map { case (resolved, spans) =>
      val resolves = named(resolveSpanName)(spans)

      assertEquals(resolved, uri"http://svc.example:8080/path")
      assertEquals(resolves.length, 1, spans)
      resolves.foreach { resolve =>
        assertEquals(attribute(uriOriginalKey)(resolve), "consul://REDACTED:REDACTED@svc/path".some)
        assertEquals(attribute(uriResolvedKey)(resolve), "http://svc.example:8080/path".some)
      }
      spans.flatMap(_.attributes.elements.toList).foreach { attribute =>
        assert(!attribute.value.toString.contains("secret"), attribute)
      }
    }
  }

  test("a resolve that fails still records the original URI") {
    val program = traced { implicit tracerProvider =>
      resolver(failingLookup).use(_.resolve(uri"consul://svc/path").attempt)
    }

    TestControl.executeEmbed(program).map { case (result, spans) =>
      val resolves = named(resolveSpanName)(spans)

      assert(result.isLeft, result)
      assertEquals(resolves.length, 1, spans)
      resolves.foreach { resolve =>
        assertEquals(attribute(uriOriginalKey)(resolve), "consul://svc/path".some)
        assertEquals(attribute(uriResolvedKey)(resolve), None)
        assertEquals(resolve.status.status, StatusCode.Error)
      }
    }
  }

  test("resolving a consul URI never logs its credentials") {
    val original = uri"consul://user:secret@svc/path".withQueryParam("token", token)

    TestControl.executeEmbed(resolveLogging(original)).map { case (resolved, logged) =>
      assertEquals(resolved, uri"http://svc.example:8080/path".withQueryParam("token", token))
      assertNoCredentialsLogged(logged)
    }
  }

  test("passing a non-consul URI through never logs its credentials") {
    val original = uri"https://user:secret@example.com/path".withQueryParam("token", token)

    TestControl.executeEmbed(resolveLogging(original)).map { case (resolved, logged) =>
      assertEquals(resolved, original)
      assertNoCredentialsLogged(logged)
    }
  }
}
