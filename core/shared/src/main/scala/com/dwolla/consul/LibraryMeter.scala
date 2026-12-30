package com.dwolla.consul

import org.typelevel.otel4s.metrics.{Meter, MeterProvider}

/**
 * The meter this library records its metrics with, identified by the same instrumentation scope and version as
 * `LibraryTracer`.
 */
private[consul] object LibraryMeter {
  def apply[F[_] : MeterProvider]: F[Meter[F]] =
    MeterProvider[F].meter(LibraryTracer.ScopeName).withVersion(BuildInfo.version).get
}
