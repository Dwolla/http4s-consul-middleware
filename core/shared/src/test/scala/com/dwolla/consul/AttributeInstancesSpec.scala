package com.dwolla.consul

import munit.ScalaCheckSuite
import org.scalacheck.Prop._
import org.typelevel.otel4s.{Attribute, AttributeKey}

import scala.concurrent.duration._

class AttributeInstancesSpec extends ScalaCheckSuite {
  property("a service name attribute is consul.service.name with the name") {
    forAll { (name: String) =>
      val attribute = Attribute.from(ServiceName(name))

      assertEquals(attribute.key.name, "consul.service.name")
      assertEquals(attribute.value, name)
    }
  }

  property("a service name under another key carries the name") {
    forAll { (name: String) =>
      assertEquals(AttributeKey.string("example.text")(ServiceName(name)).value, name)
    }
  }

  property("a Consul index attribute is the index as a number") {
    forAll { (index: Long) =>
      assertEquals(AttributeKey.long("example.number")(ConsulIndex(index)).value, index)
    }
  }

  test("a wait attribute is consul.wait.seconds with the wait in whole seconds") {
    List(55.seconds -> 55L, 2.minutes -> 120L, 1500.millis -> 1L).foreach { case (wait, seconds) =>
      val attribute = Attribute.from(WaitPeriod(wait))

      assertEquals(attribute.key.name, "consul.wait.seconds")
      assertEquals(attribute.value, seconds)
    }
  }
}
