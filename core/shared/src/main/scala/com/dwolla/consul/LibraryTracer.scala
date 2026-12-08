package com.dwolla.consul

import org.typelevel.otel4s.trace.{Tracer, TracerProvider}

/**
 * The tracer this library records its spans with, identified by the library's instrumentation scope and version.
 */
private[consul] object LibraryTracer {
  val ScopeName: String = "com.dwolla.consul"

  def apply[F[_] : TracerProvider]: F[Tracer[F]] =
    TracerProvider[F].tracer(ScopeName).withVersion(BuildInfo.version).get
}
