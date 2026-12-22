package com.dwolla.consul

import cats._
import cats.data._
import cats.effect._
import cats.effect.std._
import cats.effect.syntax.all._
import cats.effect.testkit.TestControl
import cats.syntax.all._
import com.comcast.ip4s.Arbitraries._
import com.comcast.ip4s._
import com.dwolla.consul.ConsulApi.Service._
import com.dwolla.consul.ConsulApi.ServiceProgression
import com.dwolla.consul.arbitraries._
import io.circe.literal._
import io.circe.syntax._
import io.circe.{Encoder, Json}
import fs2._
import fs2.concurrent.SignallingRef
import munit.{CatsEffectSuite, ScalaCheckEffectSuite}
import org.http4s.Uri.Host
import org.http4s._
import org.http4s.circe._
import org.http4s.client.Client
import org.http4s.dsl.Http4sDsl
import org.http4s.laws.discipline.arbitrary.{http4sTestingArbitraryForAuthority, http4sTestingArbitraryForUri}
import org.http4s.syntax.all._
import org.scalacheck.Arbitrary.arbitrary
import org.scalacheck._
import org.scalacheck.effect.PropF
import org.typelevel.log4cats.testing.TestingLoggerFactory
import org.typelevel.otel4s.trace.TracerProvider

import scala.concurrent.duration._

class ConsulServiceDiscoveryAlgSpec
  extends CatsEffectSuite
    with ScalaCheckEffectSuite
    with cats.effect.std.ArbitraryRandom {
  private implicit val noopTracerProvider: TracerProvider[IO] = TracerProvider.noop[IO]

  test("Consul service lookup URI construction") {
    Prop.forAll { (consulBase: Uri,
                   serviceName: ServiceName,
                   index: Option[ConsulIndex],
                   longPollTimeout: FiniteDuration) =>
      val output = ConsulServiceDiscoveryAlg.serviceListUri(consulBase, serviceName, index, longPollTimeout)

      val expected =
        index
          .as(longPollTimeout)
          .foldLeft {
            (consulBase / "v1" / "health" / "service" / serviceName.value)
              .withQueryParam("passing")
              .withOptionQueryParam("index", index)
          } { (uri, wait) =>
            uri.withQueryParam("wait", s"${wait.toSeconds}s")
          }

      assertEquals(output, expected)
    }
  }

  private val redactedUserInfo = Uri.UserInfo("REDACTED", "REDACTED".some)

  private val genUserInfo: Gen[Uri.UserInfo] =
    for {
      username <- arbitrary[String]
      password <- arbitrary[Option[String]]
    } yield Uri.UserInfo(username, password)

  private def withoutTokenParameters(uri: Uri): Uri =
    if (uri.query.pairs.exists(_._1 == "token")) uri.copy(query = Query.fromVector(uri.query.pairs.filterNot(_._1 == "token")))
    else uri

  test("redacting a URI without user info or a token renders it unchanged") {
    Prop.forAll { (uri: Uri) =>
      val withoutUserInfo = withoutTokenParameters(uri.copy(authority = uri.authority.map(_.copy(userInfo = None))))

      assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(withoutUserInfo), withoutUserInfo.renderString)
    }
  }

  test("redacting a URI without an authority or a token renders it unchanged") {
    Prop.forAll { (uri: Uri) =>
      val withoutAuthority = withoutTokenParameters(uri.copy(authority = None))

      assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(withoutAuthority), withoutAuthority.renderString)
    }
  }

  test("redacting a URI replaces any user info with REDACTED:REDACTED") {
    Prop.forAll(arbitrary[Uri], arbitrary[Uri.Authority], genUserInfo) { (uri: Uri, authority: Uri.Authority, userInfo: Uri.UserInfo) =>
      val withUserInfo = withoutTokenParameters(uri).copy(authority = authority.copy(userInfo = userInfo.some).some)
      val redacted = withoutTokenParameters(uri).copy(authority = authority.copy(userInfo = redactedUserInfo.some).some)

      assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(withUserInfo), redacted.renderString)
    }
  }

  test("redacting a URI redacts a username given without a password") {
    assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(uri"http://user@consul.example:8500/v1"), "http://REDACTED:REDACTED@consul.example:8500/v1")
  }

  test("redacting a URI replaces the value of a token query parameter with REDACTED") {
    Prop.forAll(arbitrary[Uri], Gen.uuid) { (uri: Uri, token: java.util.UUID) =>
      val withoutCredentials = withoutTokenParameters(uri.copy(authority = uri.authority.map(_.copy(userInfo = None))))

      assertEquals(
        ConsulServiceDiscoveryAlg.redactedUriString(withoutCredentials.withQueryParam("token", token.toString)),
        withoutCredentials.withQueryParam("token", "REDACTED").renderString,
      )
    }
  }

  test("redacting a URI replaces every token value wherever it appears, and leaves a token without a value alone") {
    assertEquals(
      ConsulServiceDiscoveryAlg.redactedUriString(uri"http://consul.example:8500/v1?token=a&dc=x&token&token=b"),
      "http://consul.example:8500/v1?token=REDACTED&dc=x&token&token=REDACTED",
    )
  }

  test("redacting a parsed URI without a token keeps its query exactly as written") {
    assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(uri"http://consul.example:8500/v1?dc=a%2Fb&flag&x=1+2"), "http://consul.example:8500/v1?dc=a%2Fb&flag&x=1+2")
  }

  test("redacting a Consul lookup URI hides an ACL token given in the base URI's query") {
    val token = "0b1d6f3e-ce4a-4b8a-9c0e-5a3a3f8a2e11"
    val lookupUri = ConsulServiceDiscoveryAlg.serviceListUri(uri"http://consul.example:8500".withQueryParam("token", token), ServiceName("svc"), None, 5.seconds)

    val redacted = ConsulServiceDiscoveryAlg.redactedUriString(lookupUri)

    assert(!redacted.contains(token), redacted)
    assert(redacted.contains("token=REDACTED"), redacted)
  }

  test("authoritiesForService returns the URIs for the service returned by Consul") {
    PropF.forAllF { (services: Vector[ConsulApi.Service],
                     randomInstance: Random[IO],
                    ) =>
      implicit val random: Random[IO] = randomInstance

      val program =
        TestingLoggerFactory.ref[IO]()
          .flatMap { implicit loggerFactory: TestingLoggerFactory[IO] =>
            ConsulApi[IO](NonEmptyChain.of(services), 10.seconds)
              .map(consulApi => Client.fromHttpApp(consulApi.app))
              .use { http4sClient =>
                for {
                  alg <- ConsulServiceDiscoveryAlg(uri"/", 5.seconds, http4sClient)
                  serviceName <- Random[IO].shuffleVector(services).map(_.headOption.map(_.name).getOrElse(ServiceName("missing")))
                  output <- alg.authoritiesForService(serviceName).use(_.delayBy(10.millis)) // delay a bit to make sure the background request is also made
                  expected = services.collect {
                    case ConsulApi.Service(`serviceName`, Some(host), _, port, true) =>
                      Uri.Authority(None, Host.fromIpAddress(host), port.value.some)
                    case ConsulApi.Service(`serviceName`, None, host, port, true) =>
                      Uri.Authority(None, Host.fromIpAddress(host), port.value.some)
                  }
                } yield {
                  assertEquals(output, expected)
                }
              }
          }

      TestControl.executeEmbed(program)
    }
  }

  test("discovery never logs the credentials in the Consul base URI") {
    val token = "0b1d6f3e-ce4a-4b8a-9c0e-5a3a3f8a2e11"
    val consulBase = uri"http://user:secret@consul.example:8500".withQueryParam("token", token)
    val service = ConsulApi.Service(ServiceName("svc"), ip"10.0.0.1".some, ip"10.0.0.2", port"8080", isHealthy = true)

    val program =
      Random.scalaUtilRandomSeedInt[IO](42).flatMap { implicit random =>
        TestingLoggerFactory.ref[IO]().flatMap { implicit loggerFactory: TestingLoggerFactory[IO] =>
          ConsulApi[IO](NonEmptyChain.one(Vector(service)), stateChangeRate = 10.seconds)
            .map(consulApi => Client.fromHttpApp(consulApi.app))
            .use { client =>
              ConsulServiceDiscoveryAlg(consulBase, 5.seconds, client).flatMap(_.authoritiesForService(service.name).use(identity))
            }
            .product(loggerFactory.logged)
        }
      }

    TestControl.executeEmbed(program).map { case (authorities, logged) =>
      assertEquals(authorities.length, 1)
      assert(logged.exists(_.message.contains("consul.example")), logged.mkString("\n")) // the base URI was logged
      logged.foreach { message =>
        assert(!message.message.contains("secret"), message)
        assert(!message.message.contains(token), message)
      }
    }
  }

  test("authorityForService returns a randomly selected instance, and blocks when no instances are available") {
    val forceHealthy = true.some

    PropF.forAllF { (serviceName: ServiceName,
                     serviceProgressionGenerator: ServiceProgression,
                     randomInstance: Random[IO],
                    ) =>
      implicit val random: Random[IO] = randomInstance

      val serviceProgression = serviceProgressionGenerator(serviceName, forceHealthy)

      val program =
        TestingLoggerFactory.ref[IO]()
          .flatMap { implicit loggerFactory: TestingLoggerFactory[IO] =>
            ConsulApi[IO](serviceProgression, stateChangeRate = 10.seconds)
              .map(consulApi => Client.fromHttpApp(consulApi.app))
              .evalMap(ConsulServiceDiscoveryAlg(uri"/", longPollTimeout = 5.seconds, _))
              .flatMap(_.authorityForService(serviceName))
              .use { getRandomAuthority =>
                serviceProgression.traverse(_ => getRandomAuthority)
              }
              .product(loggerFactory.logged)
          }

      TestControl.executeEmbed(program)
        .map { case (output: NonEmptyChain[Uri.Authority] @unchecked, logged) =>
          // TODO could we do more assertions? it's not obvious how because the selected instances will be randomly picked
          assertEquals(output.length, serviceProgression.length)
          assert(output.toList.forall(_.host.toString.nonEmpty))
          assert(!logged.exists(_.throwOpt.isDefined), logged.filter(message => message.throwOpt.isDefined).mkString("\n"))
        }
    }
  }

  private val backoffServiceName = ServiceName("backoff-test-service")
  private val backoffService =
    ConsulApi.Service(
      backoffServiceName,
      ip"10.0.0.1".some,
      ip"10.0.0.2",
      port"8080",
      isHealthy = true,
    )
  private val backoffServiceAuthority =
    Uri.Authority(None, Host.fromIpAddress(ip"10.0.0.1"), 8080.some)

  private def scriptedConsul(outcomes: Vector[Boolean]): IO[(Client[IO], IO[Vector[(Boolean, FiniteDuration)]])] =
    ConsulApi.scripted(backoffService, outcomes)

  private def withAlg[A](client: Client[IO])(f: ConsulServiceDiscoveryAlg[IO] => IO[A]): IO[A] =
    Random.scalaUtilRandomSeedInt[IO](42).flatMap { implicit random =>
      TestingLoggerFactory.ref[IO]().flatMap { implicit loggerFactory: TestingLoggerFactory[IO] =>
        ConsulServiceDiscoveryAlg(uri"/", 5.seconds, client).flatMap(f)
      }
    }

  private def gaps(times: Vector[FiniteDuration]): Vector[FiniteDuration] =
    times.zip(times.drop(1)).map { case (a, b) => b - a }

  test("failed lookups are retried with exponential backoff capped at 30 seconds") {
    val program =
      scriptedConsul(Vector(true)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use { getter =>
            IO.sleep(100.seconds) >> (getter, requests).tupled
          }
        }
      }

    TestControl.executeEmbed(program).map { case (served, requests) =>
      assertEquals(served, Vector(backoffServiceAuthority))
      assertEquals(
        gaps(requests.collect { case (false, at) => at }.take(10)),
        Vector(250.millis, 500.millis, 1.second, 2.seconds, 4.seconds, 8.seconds, 16.seconds, 30.seconds, 30.seconds),
      )
    }
  }

  test("the backoff resets after a successful lookup") {
    val program =
      scriptedConsul(Vector(true, false, false, false, true)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(10.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { requests =>
      val successIndex = 4
      assertEquals(requests(successIndex)._1, true)
      assertEquals(requests(successIndex + 1)._2, requests(successIndex)._2) // success adds no delay
      assertEquals(requests(successIndex + 2)._2 - requests(successIndex + 1)._2, 250.millis)
    }
  }

  test("releasing the resource during a backoff sleep finalizes promptly") {
    val program =
      scriptedConsul(Vector(true)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).allocated.flatMap { case (_, release) =>
            for {
              _ <- IO.sleep(20.seconds) // 16 s backoff has elapsed, so the 30 s sleep is in progress
              before <- IO.monotonic
              requestsBefore <- requests
              _ = assertEquals(requestsBefore.length, 8) // 1 success + 7 failures, the last at 15.75 s, so a 30 s backoff is in progress
              _ <- release
              after <- IO.monotonic
              requestsAfter <- requests
            } yield (after - before, requestsAfter.length - requestsBefore.length)
          }
        }
      }

    TestControl.executeEmbed(program).map { case (releaseDuration, requestsDuringRelease) =>
      assertEquals(releaseDuration, Duration.Zero)
      assertEquals(requestsDuringRelease, 0)
    }
  }
}

object ConsulApi {
  type ServiceProgression = (ServiceName, Option[Boolean]) => NonEmptyChain[Vector[ConsulApi.Service]]

  case class Service(name: ServiceName, address: Option[IpAddress], nodeAddress: IpAddress, port: Port, isHealthy: Boolean)

  object Service {
    implicit val showService: Show[Service] = Show.fromToString
    implicit val eqService: Eq[Service] = Eq.fromUniversalEquals

    val genService: Gen[(ServiceName, Option[Boolean]) => Service] =
      for {
        address <- arbitrary[Option[IpAddress]]
        nodeAddress <- arbitrary[IpAddress]
        port <- arbitrary[Port]
        healthy <- arbitrary[Boolean]
      } yield { (serviceName: ServiceName, healthOverride: Option[Boolean]) =>
        Service(serviceName, address, nodeAddress, port, healthOverride.getOrElse(healthy))
      }

    implicit val arbService: Arbitrary[Service] = Arbitrary {
      arbitrary[ServiceName].flatMap { (sn: ServiceName) =>
        genService.map(_(sn, None))
      }
    }

    /** Generates a random ordering of the indexes `0 until size`, by sorting them on generated keys. */
    private def genPermutation(size: Int): Gen[Vector[Int]] =
      Gen.listOfN(size, arbitrary[Long]).map(_.toVector.zipWithIndex.sortBy(_._1).map(_._2))

    val genServiceListThatMayContainTheGivenName: Gen[(ServiceName, Option[Boolean]) => Vector[Service]] =
      for {
        namedGen <- Gen.option(genService)
        otherServices <- Gen.listOf(arbService.arbitrary)
        permutation <- genPermutation(namedGen.toVector.length + otherServices.length)
      } yield { (serviceName: ServiceName, healthOverride: Option[Boolean]) =>
        val namedService: Option[Service] = namedGen.map(_(serviceName, healthOverride))
        val services = namedService.toVector ++ otherServices

        permutation.map(services(_))
      }

    val genServiceListThatDoesContainTheGivenName: Gen[(ServiceName, Option[Boolean]) => Vector[Service]] =
      for {
        namedGen <- genService
        otherServices <- Gen.listOf(arbService.arbitrary)
        permutation <- genPermutation(1 + otherServices.length)
      } yield { (serviceName: ServiceName, healthOverride: Option[Boolean]) =>
        val namedService: Service = namedGen(serviceName, healthOverride)
        val services = namedService +: otherServices.toVector

        permutation.map(services(_))
      }

    val genServiceProgression: Gen[ServiceProgression] =
      for {
        last <- genServiceListThatDoesContainTheGivenName
        others <- Gen.listOf(genServiceListThatMayContainTheGivenName)
      } yield { (serviceName: ServiceName, healthOverride: Option[Boolean]) =>
        NonEmptyChain
          .one(last)
          .prependChain(Chain.fromSeq(others)) // prepend the others so we always finish in a state where we have a service of the given name
          .map(_(serviceName, healthOverride))
      }

    implicit val arbServiceProgression: Arbitrary[ServiceProgression] =
      Arbitrary(genServiceProgression)

    implicit val encoder: Encoder[Service] = a =>
      json"""{
          "Node": {
            "Address": ${a.nodeAddress.toString}
          },
          "Service": {
            "Service": ${a.name},
            "Address": ${a.address.map(_.toString).getOrElse("")},
            "Port": ${a.port.value}
          },
          "Checks": [
            {
              "Status": ${(if (a.isHealthy) "passing" else "critical"): String}
            }
          ]
        }"""
  }

  class PartiallyAppliedConsulApi[F[_]](val dummy: Unit = ()) extends AnyVal {
    def apply[G[_] : Foldable : FunctorFilter](services: NonEmptyChain[G[Service]],
                                               stateChangeRate: FiniteDuration,
                                              )(implicit
                                                F: Temporal[F],
                                                R: Random[F],
                                                E: Eq[G[ConsulApi.Service]],
                                              ): Resource[F, ConsulApi[F]] =
      Supervisor[F].flatMap { supervisor =>
        SignallingRef[F].of((services.head, ConsulIndex(1L))).toResource
          .evalMap { ref =>
            supervisor.supervise {
              Stream.emits(services.tail.toList)
                .metered[F](stateChangeRate)
                .zipWith(Stream.unfold(ConsulIndex(2L) /* start at 2 because this will be the first updated value */) { idx =>
                  (idx, ConsulIndex(idx.value + 1)).some
                })((a, b) => a -> b)
                .evalMap(ref.set)
                .compile
                .drain
            }.as(new ConsulApiImpl(ref))
          }
      }
  }

  /** A Consul stub whose Nth request returns `service` if `outcomes(N)` is true, and fails immediately otherwise.
    * Requests beyond the script fail too, until `maxRequests`, after which they hang so that a missing
    * backoff shows up as a failed assertion instead of an endless loop in simulated time.
    *
    * @return the client, and an effect reporting each request's outcome and the monotonic time it arrived
    */
  def scripted(service: Service, outcomes: Vector[Boolean]): IO[(Client[IO], IO[Vector[(Boolean, FiniteDuration)]])] = {
    val maxRequests = 100

    Ref[IO].of(Vector.empty[(Boolean, FiniteDuration)]).map { requests =>
      val app = HttpApp[IO] { _ =>
        for {
          now <- IO.monotonic
          seen <- requests.get
          succeed = outcomes.lift(seen.length).getOrElse(false)
          _ <- requests.update(_ :+ (succeed -> now))
          response <-
            if (seen.length >= maxRequests) IO.never
            else if (succeed) Response[IO](Status.Ok).withEntity(Vector(service).asJson).pure[IO]
            else new java.io.IOException("simulated Consul failure").raiseError[IO, Response[IO]]
        } yield response
      }

      (Client.fromHttpApp(app), requests.get)
    }
  }

  def apply[F[_]] = new PartiallyAppliedConsulApi[F]()
}

trait ConsulApi[F[_]] {
  def routes: HttpRoutes[F]
  def app: HttpApp[F]
}

private class ConsulApiImpl[F[_] : Temporal : Random, G[_] : Foldable : FunctorFilter](state: SignallingRef[F, (G[ConsulApi.Service], ConsulIndex)])
                                                                                      (implicit E: Eq[G[ConsulApi.Service]])
  extends ConsulApi[F]
    with Http4sDsl[F] {

  object OnlyHealthyServices extends FlagQueryParamMatcher("passing")
  object ConsulIndexParam extends OptionalQueryParamDecoderMatcher[com.dwolla.consul.ConsulIndex]("index")
  object WaitPeriod extends OptionalQueryParamDecoderMatcher[com.dwolla.consul.WaitPeriod]("wait")

  private def servicesAsJson(services: G[ConsulApi.Service],
                             serviceName: ServiceName): Json =
    services.filter {
      case ConsulApi.Service(`serviceName`, _, _, _, isHealthy) => isHealthy
      case _ => false
    }.asJson(Encoder.encodeFoldable)

  override def routes: HttpRoutes[F] = HttpRoutes.of {
    case GET -> Root / "v1" / "health" / "service" / serviceName :? OnlyHealthyServices(true) :? ConsulIndexParam(idx) :? WaitPeriod(timeout) =>
      state.changes.getAndDiscreteUpdates.use {
        case ((services, currentIndex), _) if idx.exists(_ < currentIndex) =>
          // return immediately regardless of wait
          Ok(servicesAsJson(services, ServiceName(serviceName)), currentIndex)

        case ((services, currentIndex), updates) =>
          // if the wait timeout is set, wait to respond until a state change happens or the timeout expires.
          // otherwise respond immediately with the current state

          timeout
            .toOptionT
            .map(_.value)
            .semiflatMap { wait =>
              Random[F]
                .nextDouble.map(_ / 16.0)
                .map(_.millis)
                .map(wait + _)
            }
            .value
            .flatMap {
              _
                .flatTraverse(updates.head.compile.last.timeoutTo(_, none[(G[ConsulApi.Service], ConsulIndex)].pure[F]))
                .flatMap {
                  case Some((services, nextIndex)) =>
                    Ok(servicesAsJson(services, ServiceName(serviceName)), nextIndex)
                  case None =>
                    Ok(servicesAsJson(services, ServiceName(serviceName)), currentIndex)
                }
            }
      }
  }

  def app: HttpApp[F] = routes.orNotFound
}
