package com.dwolla

import cats._
import io.circe.Encoder
import natchez.TraceableValue
import org.http4s.Header.Single
import org.http4s.QueryParamDecoder.fromUnsafeCast
import org.http4s._
import org.typelevel.ci._
import org.typelevel.otel4s.{Attribute, AttributeKey}

import scala.concurrent.duration._
import scala.util.matching.Regex

package object consul {
  case object OnlyHealthyServices {
    implicit val onlyHealthyServicesQueryParam: QueryParam[OnlyHealthyServices.type] = QueryParam.fromKey("passing")
  }
}

package consul {
  final case class ServiceName(value: String) extends AnyVal {
    override def toString: String = value
  }

  object ServiceName {
    private val serviceNameKey: AttributeKey[String] = AttributeKey[String]("consul.service.name")

    implicit val serviceNameSegmentEncoder: Uri.Path.SegmentEncoder[ServiceName] = Uri.Path.SegmentEncoder[String].contramap(_.value)

    implicit val serviceNameEncoder: Encoder[ServiceName] = Encoder[String].contramap(_.value)
    implicit val serviceNameTraceableValue: TraceableValue[ServiceName] = TraceableValue.stringToTraceValue.contramap(_.value)
    implicit val serviceNameAttribute: Attribute.From[ServiceName, String] = _.value
    implicit val serviceNameAttributeMake: Attribute.Make[ServiceName, String] = Attribute.Make.const(serviceNameKey)
  }

  /* The Consul documentation (https://developer.hashicorp.com/consul/api-docs/features/blocking#implementation-details) says
   * that "clients should sanity check that their index is at least 1 after each blocking response is handled"
   * so it should be safe to use a Long and confirm in the parser that the value is positive.
   */
  final case class ConsulIndex(value: Long) extends AnyVal {
    override def toString: String = value.toString
  }

  object ConsulIndex {
    implicit val consulIndexHeader: Header[ConsulIndex, Single] = Header.create(
      ci"X-Consul-Index",
      _.value.toString,
      s =>
        ParseResult.fromTryCatchNonFatal("Consul index must be a positive integer value")(s.toLong)
          .flatMap {
            case x if x > 0 => Right(ConsulIndex(x))
            case x => Left(ParseFailure("Consul index must be greater than 0", s"Found $x <= 0"))
          }
    )
    implicit val consulIndexQueryParam: QueryParam[ConsulIndex] = QueryParam.fromKey("index")
    implicit val consulIndexQueryParamEncoder: QueryParamEncoder[ConsulIndex] = QueryParamEncoder[Long].contramap(_.value)
    implicit val consulIndexQueryParamDecoder: QueryParamDecoder[ConsulIndex] = QueryParamDecoder[Long].map(ConsulIndex(_))
    implicit val consulIndexTraceableValue: TraceableValue[ConsulIndex] = TraceableValue.longToTraceValue.contramap(_.value)
    // no Attribute.Make: an index has no single conventional key, so callers choose one
    implicit val consulIndexAttribute: Attribute.From[ConsulIndex, Long] = _.value
    implicit val consulIndexOrdering: Order[ConsulIndex] = Order.by(_.value)
  }

  final case class WaitPeriod(value: FiniteDuration) extends AnyVal {
    override def toString: String = value.toString
  }

  object WaitPeriod {
    private val waitSecondsKey: AttributeKey[Long] = AttributeKey[Long]("consul.wait.seconds")
    private val regex: Regex = """(?<value>\d+)(?<unit>[sm])""".r
    implicit val waitQueryParam: QueryParam[WaitPeriod] = QueryParam.fromKey("wait")
    implicit val waitQueryParamEncoder: QueryParamEncoder[WaitPeriod] = QueryParamEncoder[String].contramap(d => s"${d.value.toSeconds}s")
    implicit val waitQueryParamDecoder: QueryParamDecoder[WaitPeriod] =
      fromUnsafeCast[WaitPeriod] { _.value match {
        case regex(value, "s") =>
          WaitPeriod(value.toInt.seconds)
        case regex(value, "m") =>
          WaitPeriod((value.toInt * 60).seconds)
        case other => throw new MatchError(other)
      }}("WaitPeriod")
    implicit val waitPeriodTraceableValue: TraceableValue[WaitPeriod] =
      TraceableValue.stringToTraceValue.contramap(wp => s"${wp.value.toMillis} ms")
    implicit val waitPeriodSecondsAttribute: Attribute.From[WaitPeriod, Long] = _.value.toSeconds
    implicit val waitPeriodAttributeMake: Attribute.Make[WaitPeriod, Long] = Attribute.Make.const(waitSecondsKey)
  }
}
