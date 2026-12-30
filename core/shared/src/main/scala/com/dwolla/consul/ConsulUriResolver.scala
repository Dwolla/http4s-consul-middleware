package com.dwolla.consul

import cats.effect.syntax.all._
import cats.effect._
import cats.syntax.all._
import cats.~>
import org.http4s.Uri.Host
import org.http4s._
import org.http4s.syntax.all._
import org.typelevel.keypool.KeyPool
import org.typelevel.log4cats.{Logger, LoggerFactory, LoggerName}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.{Tracer, TracerProvider}

trait ConsulUriResolver[F[_]] { self =>
  def resolve(uri: Uri): F[Uri]

  def mapK[G[_]](fk: F ~> G): ConsulUriResolver[G] = new ConsulUriResolver[G] {
    override def resolve(uri: Uri): G[Uri] =
      fk(self.resolve(uri))
  }
}

object ConsulUriResolver {
  private final val name = "com.dwolla.consul.ConsulUriResolver"

  def apply[F[_] : Temporal : LoggerFactory : TracerProvider](backgroundResolver: ConsulServiceDiscoveryAlg[F]): Resource[F, ConsulUriResolver[F]] =
    LoggerFactory[F]
      .create(LoggerName(name))
      .toResource
      .flatMap { implicit l =>
        LibraryTracer[F].toResource.flatMap { implicit tracer =>
          KeyPool.Builder(backgroundResolver.authorityForService)
            .build
            .map(ConsulUriResolver(_))
        }
      }

  private def apply[F[_] : MonadCancelThrow : Logger : Tracer](backgroundResolver: KeyPool[F, ServiceName, F[Uri.Authority]]): ConsulUriResolver[F] =
    new ConsulUriResolver[F] {
      override def resolve(uri: Uri): F[Uri] = uri match {
        case Uri(Some(scheme), Some(Uri.Authority(_, service, _)), _, _, _) if scheme == scheme"consul" =>
          Tracer[F].span(s"$name.resolve", Attribute("uri.original", ConsulServiceDiscoveryAlg.redactedUriString(uri))).use { span =>
            rewriteUri(uri, service)
              .flatTap { resolved =>
                span.addAttribute(Attribute("uri.resolved", ConsulServiceDiscoveryAlg.redactedUriString(resolved)))
              }
          }
        case _ =>
          Logger[F].trace(s"⚡️ using original ${ConsulServiceDiscoveryAlg.redactedUriString(uri)}").as(uri)
      }

      private def rewriteUri(source: Uri,
                             service: Host): F[Uri] =
        Logger[F].trace(s"💫 rewriting ${ConsulServiceDiscoveryAlg.redactedUriString(source)}") >>
          backgroundResolver
            .take(ServiceName(service.value))
            .use(_.value)
            .map(auth => source.copy(scheme = Uri.Scheme.http.some, authority = auth.some))
            .flatTap(newUri => Logger[F].trace(s"  rewrote ${ConsulServiceDiscoveryAlg.redactedUriString(source)} to ${ConsulServiceDiscoveryAlg.redactedUriString(newUri)}"))

    }
}
