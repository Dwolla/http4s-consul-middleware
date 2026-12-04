package com.dwolla.consul.http4s

import cats.effect._
import cats.effect.testkit.TestControl
import cats.syntax.all._
import com.dwolla.consul.{ConsulServiceDiscoveryAlg, ServiceName}
import munit.CatsEffectSuite
import org.http4s._
import org.http4s.client.Client
import org.http4s.syntax.all._
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.noop.NoOpFactory
import org.typelevel.otel4s.sdk.testkit.trace.TracesTestkit
import org.typelevel.otel4s.sdk.trace.data.SpanData
import org.typelevel.otel4s.trace.TracerProvider

class ConsulMiddlewareTracingSpec extends CatsEffectSuite {
  private val resolveSpanName = "com.dwolla.consul.ConsulUriResolver.resolve"

  private val authority = Uri.Authority(host = Uri.RegName("svc.example"), port = 8080.some)

  /** A discovery algebra that always yields `authority`, whatever service is asked for. */
  private val fixedAuthority: ConsulServiceDiscoveryAlg[IO] = new ConsulServiceDiscoveryAlg[IO] {
    override def authoritiesForService(serviceName: ServiceName): Resource[IO, IO[Vector[Uri.Authority]]] =
      Vector(authority).pure[IO].pure[Resource[IO, *]]

    override def authorityForService(serviceName: ServiceName): Resource[IO, IO[Uri.Authority]] =
      authority.pure[IO].pure[Resource[IO, *]]
  }

  /** A client that answers every request with 200 OK and records the URI each request arrived with. */
  private def recordingClient(received: Ref[IO, Vector[Uri]]): Client[IO] =
    Client.fromHttpApp(HttpApp[IO] { req =>
      received.update(_ :+ req.uri).as(Response[IO](Status.Ok))
    })

  private def named(name: String)(spans: List[SpanData]): List[SpanData] = spans.filter(_.name == name)

  test("ConsulMiddleware sends a consul URI's request to the discovered authority and resolves it in the caller's trace") {
    implicit val loggerFactory: LoggerFactory[IO] = NoOpFactory[IO]

    val program =
      TracesTestkit.inMemory[IO]().use { testkit =>
        implicit val tracerProvider: TracerProvider[IO] = testkit.tracerProvider

        Ref[IO].of(Vector.empty[Uri]).flatMap { received =>
          ConsulMiddleware(fixedAuthority)(recordingClient(received)).use { client =>
            tracerProvider.get("test").flatMap { tracer =>
              tracer.span("caller").surround(client.status(Request[IO](uri = uri"consul://svc/path")))
            }
          } >> received.get
        }.product(testkit.finishedSpans)
      }

    TestControl.executeEmbed(program).map { case (received, spans) =>
      val callers = named("caller")(spans)
      assertEquals(callers.length, 1, spans)
      val caller = callers.head
      val resolves = named(resolveSpanName)(spans)

      assertEquals(received, Vector(uri"http://svc.example:8080/path"))
      assertEquals(resolves.length, 1, spans)
      resolves.foreach { resolve =>
        assertEquals(resolve.parentSpanContext, caller.spanContext.some)
      }
    }
  }
}
