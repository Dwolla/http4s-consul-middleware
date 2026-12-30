package com.dwolla.consul
package examples

import cats.effect._
import cats.effect.std.{Console, Random}
import cats.syntax.all._
import com.dwolla.consul.examples.ConsulMiddlewareApp.consulAwareClient
import com.dwolla.consul.http4s.ConsulMiddleware
import fs2.Stream
// Compression[IO] for the OTLP exporter: Scala.js has no instance outside fs2-io's implicits
import fs2.io.compression._
import fs2.io.net.Network
import org.http4s.Method.GET
import org.http4s._
import org.http4s.client.Client
import org.http4s.client.dsl.Http4sClientDsl
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.syntax.all._
import org.typelevel.log4cats.noop.NoOpFactory
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.sdk.OpenTelemetrySdk
import org.typelevel.otel4s.sdk.exporter.otlp.autoconfigure.OtlpExportersAutoConfigure
import org.typelevel.otel4s.trace.TracerProvider

import scala.concurrent.duration._

class ConsulMiddlewareApp[F[_] : Async : Console : LoggerFactory : Network : TracerProvider : MeterProvider] extends Http4sClientDsl[F] {
  val exampleConsulUri: Uri = uri"consul://httpd/"

  def run: F[Unit] =
    Random.scalaUtilRandom[F].flatMap { implicit random =>
      TracerProvider[F].get("ConsulMiddlewareApp").flatMap { tracer =>
        (for {
          client <- Stream.resource(consulAwareClient[F])
          _ <- Stream.repeatEval {
            tracer
              .span("request")
              .surround(client.successful(GET(exampleConsulUri)))
              .flatMap {
                case true => Console[F].println("🔮 success")
                case false => Console[F].println("🔮 failure")
              }
          }
            .metered(2.seconds)
        } yield ())
          .take(1)
          .compile
          .drain
      }
    }
}

object ConsulMiddlewareApp extends IOApp.Simple {
  private implicit val loggerFactory: LoggerFactory[IO] = NoOpFactory[IO]

  override def run: IO[Unit] =
    OpenTelemetrySdk
      .autoConfigured[IO] {
        // a default service name; OTEL_SERVICE_NAME or -Dotel.service.name still take precedence
        _.addPropertiesLoader(Map("otel.service.name" -> "ConsulMiddlewareApp").pure[IO])
          .addExportersConfigurer(OtlpExportersAutoConfigure[IO])
      }
      .map(_.sdk)
      .use { sdk =>
        implicit val tracerProvider: TracerProvider[IO] = sdk.tracerProvider
        implicit val meterProvider: MeterProvider[IO] = sdk.meterProvider
        new ConsulMiddlewareApp[IO].run
      }

  private[ConsulMiddlewareApp] def consulAwareClient[F[_] : Async : Random : LoggerFactory : Network : TracerProvider : MeterProvider]: Resource[F, Client[F]] =
    (consulServiceDiscoveryAlg[F], normalClient[F])
      .parMapN(ConsulMiddleware(_)(_))
      .flatten

  private def consulServiceDiscoveryAlg[F[_] : Async : Random : LoggerFactory : Network : TracerProvider : MeterProvider]: Resource[F, ConsulServiceDiscoveryAlg[F]] =
    longPollClient[F].evalMap(ConsulServiceDiscoveryAlg(uri"http://localhost:8500", 1.minute, _))

  // ConsulServiceDiscoveryAlg bounds each lookup itself, so this client turns off Ember's header and idle timeouts
  private def longPollClient[F[_] : Async : Network]: Resource[F, Client[F]] =
    EmberClientBuilder
      .default[F]
      .withTimeout(Duration.Inf)
      .withIdleConnectionTime(Duration.Inf)
      .build

  private def normalClient[F[_] : Async : Network]: Resource[F, Client[F]] =
    EmberClientBuilder
      .default[F]
      .withTimeout(20.seconds)
      .build

}
