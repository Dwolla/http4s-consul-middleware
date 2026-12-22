package com.dwolla.consul

import munit.ScalaCheckSuite
import org.scalacheck.Prop._

import scala.concurrent.duration._

class DomainWrappersSpec extends ScalaCheckSuite {
  property("a service name prints as its bare value") {
    forAll { (s: String) =>
      assertEquals(ServiceName(s).toString, s)
      assertEquals(s"${ServiceName(s)}", s)
    }
  }

  property("a Consul index prints as its bare value") {
    forAll { (n: Long) =>
      assertEquals(ConsulIndex(n).toString, n.toString)
    }
  }

  test("a wait period prints as its bare duration") {
    assertEquals(WaitPeriod(55.seconds).toString, "55 seconds")
  }

  property("service names with equal values are equal and hash alike") {
    forAll { (s: String) =>
      assertEquals(ServiceName(s), ServiceName(s))
      assertEquals(ServiceName(s).hashCode, ServiceName(s).hashCode)
    }
  }

  property("Consul indexes with equal values are equal and hash alike") {
    forAll { (n: Long) =>
      assertEquals(ConsulIndex(n), ConsulIndex(n))
      assertEquals(ConsulIndex(n).hashCode, ConsulIndex(n).hashCode)
    }
  }

  property("wait periods with equal values are equal and hash alike") {
    forAll { (n: Int) =>
      assertEquals(WaitPeriod(n.seconds), WaitPeriod(n.seconds))
      assertEquals(WaitPeriod(n.seconds).hashCode, WaitPeriod(n.seconds).hashCode)
    }
  }

  property("service names with different values are not equal") {
    forAll { (a: String, b: String) =>
      (a != b) ==> (ServiceName(a) != ServiceName(b))
    }
  }

  property("Consul indexes with different values are not equal") {
    forAll { (a: Long, b: Long) =>
      (a != b) ==> (ConsulIndex(a) != ConsulIndex(b))
    }
  }

  property("wait periods with different values are not equal") {
    forAll { (a: Int, b: Int) =>
      (a != b) ==> (WaitPeriod(a.seconds) != WaitPeriod(b.seconds))
    }
  }
}
