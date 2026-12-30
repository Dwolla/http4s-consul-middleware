package com.dwolla.consul
package examples

import cats.effect._
import cats.effect.std.{Console, Random}
import cats.effect.syntax.all._
import cats.syntax.all._
import fs2.Stream
// Compression[IO] for the OTLP exporter: Scala.js has no instance outside fs2-io's implicits
import fs2.io.compression._
import fs2.io.net.Network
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

class ConsulServiceDiscoveryAlgApp[F[_] : Async : Console : LoggerFactory : Network : TracerProvider : MeterProvider] extends Http4sClientDsl[F] {
  private val serviceName = ServiceName("httpd")

  def run: F[Unit] =
    Random.scalaUtilRandom[F].flatMap { implicit random =>
      Stream.resource {
        // ConsulServiceDiscoveryAlg bounds each lookup itself, so this client turns off Ember's header and idle timeouts
        EmberClientBuilder
          .default[F]
          .withTimeout(Duration.Inf)
          .withIdleConnectionTime(Duration.Inf)
          .build
          .evalMap(ConsulServiceDiscoveryAlg(uri"http://localhost:8500", 1.minute, _))
      }
        .flatMap { alg =>
          Stream
            .resource(Console[F].println(s"🔭 checking service ${serviceName.value}").toResource >> alg.authoritiesForService(serviceName))
            .flatMap { s =>
              Stream.eval(s)
                .repeatN(5)
                .metered(5.seconds)
                .changes
            }
        }
        .evalMap(Console[F].println(_))
        .compile
        .drain
    }
}

object ConsulServiceDiscoveryAlgApp extends IOApp.Simple {
  private implicit val loggerFactory: LoggerFactory[IO] = NoOpFactory[IO]

  override def run: IO[Unit] =
    OpenTelemetrySdk
      .autoConfigured[IO] {
        // a default service name; OTEL_SERVICE_NAME or -Dotel.service.name still take precedence
        _.addPropertiesLoader(Map("otel.service.name" -> "ConsulServiceDiscoveryAlgApp").pure[IO])
          .addExportersConfigurer(OtlpExportersAutoConfigure[IO])
      }
      .map(_.sdk)
      .use { sdk =>
        implicit val tracerProvider: TracerProvider[IO] = sdk.tracerProvider
        implicit val meterProvider: MeterProvider[IO] = sdk.meterProvider
        new ConsulServiceDiscoveryAlgApp[IO].run
      }
}
