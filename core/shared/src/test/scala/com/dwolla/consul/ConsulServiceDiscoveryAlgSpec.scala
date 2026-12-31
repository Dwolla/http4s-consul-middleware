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
import io.circe.{Encoder, Errors, Json}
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
import org.typelevel.log4cats.extras.LogLevel
import org.typelevel.log4cats.testing.TestingLoggerFactory
import org.typelevel.log4cats.testing.TestingLoggerFactory.LogMessage
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.sdk.testkit.trace.TracesTestkit
import org.typelevel.otel4s.sdk.trace.IdGenerator
import org.typelevel.otel4s.trace.TracerProvider

import scala.concurrent.duration._

class ConsulServiceDiscoveryAlgSpec
  extends CatsEffectSuite
    with ScalaCheckEffectSuite
    with cats.effect.std.ArbitraryRandom {
  import ConsulApi.ScriptedOutcome._
  import ConsulServiceDiscoveryAlgSpec._

  private implicit val noopTracerProvider: TracerProvider[IO] = TracerProvider.noop[IO]
  private implicit val noopMeterProvider: MeterProvider[IO] = MeterProvider.noop[IO]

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

  /** Consul's ACL token, and the query parameters the semantic conventions say to redact by default. */
  private val sensitiveQueryParameters = Set("token", "X-Amz-Signature", "X-Amz-Credential", "X-Amz-Security-Token", "sig", "X-Goog-Signature")

  private def withoutSensitiveParameters(uri: Uri): Uri =
    if (uri.query.pairs.exists(pair => sensitiveQueryParameters.contains(pair._1)))
      uri.copy(query = Query.fromVector(uri.query.pairs.filterNot(pair => sensitiveQueryParameters.contains(pair._1))))
    else uri

  test("redacting a URI without user info or a sensitive query parameter renders it unchanged") {
    Prop.forAll { (uri: Uri) =>
      val withoutUserInfo = withoutSensitiveParameters(uri.copy(authority = uri.authority.map(_.copy(userInfo = None))))

      assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(withoutUserInfo), withoutUserInfo.renderString)
    }
  }

  test("redacting a URI without an authority or a sensitive query parameter renders it unchanged") {
    Prop.forAll { (uri: Uri) =>
      val withoutAuthority = withoutSensitiveParameters(uri.copy(authority = None))

      assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(withoutAuthority), withoutAuthority.renderString)
    }
  }

  test("redacting a URI replaces any user info with REDACTED:REDACTED") {
    Prop.forAll(arbitrary[Uri], arbitrary[Uri.Authority], genUserInfo) { (uri: Uri, authority: Uri.Authority, userInfo: Uri.UserInfo) =>
      val withUserInfo = withoutSensitiveParameters(uri).copy(authority = authority.copy(userInfo = userInfo.some).some)
      val redacted = withoutSensitiveParameters(uri).copy(authority = authority.copy(userInfo = redactedUserInfo.some).some)

      assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(withUserInfo), redacted.renderString)
    }
  }

  test("redacting a URI redacts a username given without a password") {
    assertEquals(ConsulServiceDiscoveryAlg.redactedUriString(uri"http://user@consul.example:8500/v1"), "http://REDACTED:REDACTED@consul.example:8500/v1")
  }

  test("redacting a URI replaces the value of a token query parameter with REDACTED") {
    Prop.forAll(arbitrary[Uri], Gen.uuid) { (uri: Uri, token: java.util.UUID) =>
      val withoutCredentials = withoutSensitiveParameters(uri.copy(authority = uri.authority.map(_.copy(userInfo = None))))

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

  test("redacting a URI replaces the values of the semantic conventions' default sensitive query parameters with REDACTED") {
    val genSemconvSensitiveKey = Gen.oneOf(sensitiveQueryParameters - "token")

    Prop.forAll(arbitrary[Uri], genSemconvSensitiveKey, Gen.uuid) { (uri: Uri, key: String, value: java.util.UUID) =>
      val withoutCredentials = withoutSensitiveParameters(uri.copy(authority = uri.authority.map(_.copy(userInfo = None))))

      assertEquals(
        ConsulServiceDiscoveryAlg.redactedUriString(withoutCredentials.withQueryParam(key, value.toString)),
        withoutCredentials.withQueryParam(key, "REDACTED").renderString,
      )
    }
  }

  test("redacting a URI matches sensitive query parameter names case-sensitively") {
    assertEquals(
      ConsulServiceDiscoveryAlg.redactedUriString(uri"http://consul.example:8500/v1?SIG=a&Token=b"),
      "http://consul.example:8500/v1?SIG=a&Token=b",
    )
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
  private val backoffServiceAddress = ip"10.0.0.1"
  private val backoffServicePort = port"8080"
  private val backoffService =
    ConsulApi.Service(backoffServiceName, backoffServiceAddress.some, ip"10.0.0.2", backoffServicePort, isHealthy = true)
  private val backoffServiceAuthority =
    Uri.Authority(None, Host.fromIpAddress(backoffServiceAddress), backoffServicePort.value.some)

  private val answers: ConsulApi.ScriptedOutcome = Answers(Vector(backoffService))
  private val answersWithNoInstances: ConsulApi.ScriptedOutcome = Answers(Vector.empty)

  /** Runs `f` with an alg built on `client`, and returns its result with everything the alg logged. */
  private def withAlg[A](client: Client[IO],
                         longPollTimeout: FiniteDuration = 5.seconds,
                         tracerProvider: TracerProvider[IO] = noopTracerProvider)
                        (f: ConsulServiceDiscoveryAlg[IO] => IO[A]): IO[(A, Vector[LogMessage])] =
    Random.scalaUtilRandomSeedInt[IO](42).flatMap { implicit random =>
      TestingLoggerFactory.ref[IO]().flatMap { implicit loggerFactory: TestingLoggerFactory[IO] =>
        ConsulServiceDiscoveryAlg(uri"/", longPollTimeout, client)(Temporal[IO], loggerFactory, random, tracerProvider, noopMeterProvider)
          .flatMap(f)
          .product(loggerFactory.logged)
      }
    }

  /** The timeout the alg puts on each lookup: Consul may hold a long poll up to 1/16 longer than asked, plus a second. */
  private def clientSideTimeout(longPollTimeout: FiniteDuration): FiniteDuration =
    longPollTimeout * 17 / 16 + 1.second

  private def gaps(times: Vector[FiniteDuration]): Vector[FiniteDuration] =
    times.zip(times.drop(1)).map { case (a, b) => b - a }

  private def retryWarnings(logged: Vector[LogMessage]): Vector[LogMessage] =
    logged.filter(message => message.level == LogLevel.Warn && message.message.contains("retrying"))

  test("after a successful lookup, failed lookups are retried with exponential backoff capped at 30 seconds, each logging a warning") {
    val program =
      ConsulApi.scripted(Vector(answers)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use { getter =>
            IO.sleep(100.seconds) >> (getter, requests).tupled
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((served, requests), logged) =>
      val failedRequests = requests.filterNot(_.answered)
      assertEquals(served, Vector(backoffServiceAuthority))
      assertEquals(
        gaps(failedRequests.map(_.startedAt).take(10)),
        Vector(250.millis, 500.millis, 1.second, 2.seconds, 4.seconds, 8.seconds, 16.seconds, 30.seconds, 30.seconds),
      )
      assertEquals(retryWarnings(logged).map(_.throwOpt), failedRequests.as(ConsulApi.scriptedFailure.some))
    }
  }

  test("the backoff resets after a successful lookup") {
    val program =
      ConsulApi.scripted(Vector(answers, failsImmediately, failsImmediately, failsImmediately, answers)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(10.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { case (requests, _) =>
      val successIndex = 4
      assert(requests(successIndex).answered)
      assertEquals(requests(successIndex + 1).startedAt, requests(successIndex).startedAt) // success adds no delay
      assertEquals(requests(successIndex + 2).startedAt - requests(successIndex + 1).startedAt, 250.millis)
    }
  }

  test("until a lookup succeeds, retries are at most a second apart, so a cold request unblocks soon after Consul recovers") {
    val program =
      ConsulApi.scripted(Vector.fill(8)(failsImmediately) :+ answers).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use { getter =>
            (IO.monotonic, getter, requests).tupled
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((availableAt, served, requests), _) =>
      val firstSuccessIndex = 8
      assertEquals(
        gaps(requests.take(firstSuccessIndex + 1).map(_.startedAt)),
        Vector(250.millis, 500.millis, 1.second, 1.second, 1.second, 1.second, 1.second, 1.second),
      )
      assert(requests(firstSuccessIndex).answered)
      assertEquals(availableAt, requests(firstSuccessIndex).startedAt)
      assertEquals(served, Vector(backoffServiceAuthority))
    }
  }

  test("while the last successful lookup found no instances, retries are at most a second apart") {
    val program =
      ConsulApi.scripted(Vector(answersWithNoInstances)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(10.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { case (requests, _) =>
      assertEquals(
        gaps(requests.drop(1).take(7).map(_.startedAt)),
        Vector(250.millis, 500.millis, 1.second, 1.second, 1.second, 1.second),
      )
    }
  }

  test("a lookup that fails after running at least 30 seconds is retried immediately and resets the backoff") {
    val program =
      ConsulApi.scripted(Vector(answers) ++ Vector.fill(8)(FailsAfter(30.seconds))).flatMap { case (client, requests) =>
        withAlg(client, longPollTimeout = 60.seconds) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(400.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { case (requests, _) =>
      val slowFailureStarts = requests.slice(1, 9).map(_.startedAt)
      val firstFastFailureIndex = 9
      assertEquals(gaps(slowFailureStarts), Vector.fill(7)(30.seconds))
      assertEquals(requests(firstFastFailureIndex).startedAt - slowFailureStarts.last, 30.seconds)
      assertEquals(
        gaps(requests.slice(firstFastFailureIndex, firstFastFailureIndex + 3).map(_.startedAt)),
        Vector(250.millis, 500.millis),
      )
    }
  }

  test("after a lookup that fails slowly, the retry waits only what's left of the delay since the lookup started") {
    val program =
      ConsulApi.scripted(Vector(answers) ++ Vector.fill(10)(FailsAfter(5.seconds))).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(150.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { case (requests, _) =>
      assertEquals(
        gaps(requests.slice(1, 11).map(_.startedAt)),
        Vector(5.seconds, 5.seconds, 5.seconds, 5.seconds, 5.seconds, 8.seconds, 16.seconds, 30.seconds, 30.seconds),
      )
    }
  }

  test("a lookup that hits the client-side timeout in under 30 seconds waits only what's left of the delay") {
    val program =
      ConsulApi.scripted(Vector(answers) ++ Vector.fill(10)(NeverAnswers)).flatMap { case (client, requests) =>
        withAlg(client, longPollTimeout = 5.seconds) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(150.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { case (requests, _) =>
      val timeout = clientSideTimeout(5.seconds) // 6.3125 s
      assertEquals(
        gaps(requests.slice(1, 11).map(_.startedAt)),
        Vector(timeout, timeout, timeout, timeout, timeout, 8.seconds, 16.seconds, 30.seconds, 30.seconds),
      )
    }
  }

  test("a lookup that hits the client-side timeout after at least 30 seconds is retried immediately") {
    val program =
      ConsulApi.scripted(Vector(answers) ++ Vector.fill(8)(NeverAnswers)).flatMap { case (client, requests) =>
        withAlg(client, longPollTimeout = 60.seconds) {
          _.authoritiesForService(backoffServiceName).use(_ => IO.sleep(600.seconds) >> requests)
        }
      }

    TestControl.executeEmbed(program).map { case (requests, _) =>
      assertEquals(gaps(requests.slice(1, 9).map(_.startedAt)), Vector.fill(7)(clientSideTimeout(60.seconds))) // 64.75 s
    }
  }

  test("a lookup whose response body stalls after the headers fails at the client-side timeout and is retried") {
    val movedServiceAddress = ip"10.0.0.3"
    val movedService = backoffService.copy(address = movedServiceAddress.some)
    val program =
      ConsulApi.scripted(Vector(answers, BodyNeverEnds, Answers(Vector(movedService)), NeverAnswers)).flatMap { case (client, requests) =>
        withAlg(client, longPollTimeout = 5.seconds) {
          _.authoritiesForService(backoffServiceName).use { getter =>
            IO.sleep(10.seconds) >> (getter, requests).tupled
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((served, requests), logged) =>
      val timeout = clientSideTimeout(5.seconds) // 6.3125 s
      assertEquals(requests.take(3).map(_.startedAt), Vector(Duration.Zero, Duration.Zero, timeout))
      assertEquals(served, Vector(Uri.Authority(None, Host.fromIpAddress(movedServiceAddress), backoffServicePort.value.some)))
      val firstWarning = retryWarnings(logged).headOption.flatMap(_.throwOpt)
      assert(firstWarning.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]), firstWarning)
      assert(!logged.exists(_.level == LogLevel.Error), logged)
    }
  }

  test("a failure to start a lookup's span is logged and retried with backoff") {
    val program =
      tracerProviderThatCannotStartSpans.use { tracerProvider =>
        ConsulApi.scripted(Vector(answers)).flatMap { case (client, requests) =>
          withAlg(client, tracerProvider = tracerProvider) {
            _.authoritiesForService(backoffServiceName).use_.timeoutTo(5.seconds, IO.unit) >> requests
          }
        }
      }

    TestControl.executeEmbed(program).map { case (requests, logged) =>
      assertEquals(requests, Vector.empty[ConsulApi.ScriptedRequest])
      // attempts at 0, 0.25, 0.75, 1.75, 2.75, 3.75, and 4.75 s, with no instances known, so at most a second apart
      assertEquals(retryWarnings(logged).map(_.throwOpt), Vector.fill(7)(spanStartFailure.some))
    }
  }

  test("authorityForService acquires without waiting for Consul, and its getter keeps waiting while Consul doesn't answer") {
    val program =
      ConsulApi.scripted(Vector.fill(20)(NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authorityForService(backoffServiceName)
            .use(getter => IO.monotonic.product(getter.timeout(60.seconds).attempt))
            .timeout(120.seconds)
        }
      }

    TestControl.executeEmbed(program).map { case ((acquiredAt, waited), _) =>
      assertEquals(acquiredAt, Duration.Zero)
      assert(waited.left.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]), waited)
    }
  }

  test("authorityForService's getter returns an instance once the first lookup answers") {
    val program =
      ConsulApi.scripted(Vector(AnswersAfter(3.seconds, Vector(backoffService)), NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authorityForService(backoffServiceName).use { getter =>
            (IO.monotonic, getter, IO.monotonic).tupled
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((acquiredAt, authority, returnedAt), _) =>
      assertEquals(acquiredAt, Duration.Zero)
      assertEquals(authority, backoffServiceAuthority)
      assertEquals(returnedAt, 3.seconds)
    }
  }

  test("canceling authorityForService's getter while the first lookup runs leaves discovery running for later callers") {
    val program =
      ConsulApi.scripted(Vector(AnswersAfter(5.seconds, Vector(backoffService)), NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authorityForService(backoffServiceName).use { getter =>
            (getter.timeout(2.seconds).attempt, getter, IO.monotonic).tupled
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((canceled, authority, returnedAt), _) =>
      assert(canceled.left.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]), canceled)
      assertEquals(authority, backoffServiceAuthority)
      assertEquals(returnedAt, 5.seconds)
    }
  }

  test("authoritiesForService still waits for the first lookup before it's acquired") {
    val program =
      ConsulApi.scripted(Vector(AnswersAfter(3.seconds, Vector(backoffService)), NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(getter => IO.monotonic.product(getter))
        }
      }

    TestControl.executeEmbed(program).map { case ((acquiredAt, authorities), _) =>
      assertEquals(acquiredAt, 3.seconds)
      assertEquals(authorities, Vector(backoffServiceAuthority))
    }
  }

  test("calling authorityForService's getter once at startup waits for an instance, but acquiring authoritiesForService waits only for Consul's first answer") {
    // Consul first answers with no instances, then with one 5 s later (within the lookup timeout of about 6.3 s)
    val script = Vector(answersWithNoInstances, AnswersAfter(5.seconds, Vector(backoffService)), NeverAnswers)

    def timeToAcquire[A](acquire: ConsulServiceDiscoveryAlg[IO] => Resource[IO, A]): IO[FiniteDuration] =
      ConsulApi.scripted(script).flatMap { case (client, _) =>
        withAlg(client) { alg =>
          IO.monotonic.flatMap(start => acquire(alg).use(_ => IO.monotonic.map(_ - start)))
        }
      }.map(_._1)

    val program =
      (
        timeToAcquire(_.authorityForService(backoffServiceName).evalTap(identity)),
        timeToAcquire(_.authoritiesForService(backoffServiceName)),
      ).tupled

    TestControl.executeEmbed(program).map { case (withAuthorityForService, withAuthoritiesForService) =>
      assertEquals(withAuthorityForService, 5.seconds)
      assertEquals(withAuthoritiesForService, Duration.Zero)
    }
  }

  test("releasing the resource during a backoff sleep finalizes promptly") {
    val program =
      ConsulApi.scripted(Vector(answers)).flatMap { case (client, requests) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).allocated.flatMap { case (_, release) =>
            for {
              _ <- IO.sleep(20.seconds) // the 7th failure was at 15.75 s, so its 16 s backoff sleep is in progress
              before <- IO.monotonic
              requestsBefore <- requests
              _ <- IO(assertEquals(requestsBefore.length, 8)) // 1 success + 7 failures, the last at 15.75 s, so a 16 s backoff is in progress
              _ <- release
              after <- IO.monotonic
              requestsAfter <- requests
            } yield (after - before, requestsAfter.length - requestsBefore.length)
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((releaseDuration, requestsDuringRelease), _) =>
      assertEquals(releaseDuration, Duration.Zero)
      assertEquals(requestsDuringRelease, 0)
    }
  }

  private val partlyDecodableServiceName = ServiceName("partly-decodable-service")

  private def decodableService(address: Option[IpAddress], nodeAddress: IpAddress, port: Port): ConsulApi.Service =
    ConsulApi.Service(partlyDecodableServiceName, address, nodeAddress, port, isHealthy = true)

  private val genDecodableService: Gen[ConsulApi.Service] =
    for {
      address <- arbitrary[Option[IpAddress]]
      nodeAddress <- arbitrary[IpAddress]
      port <- arbitrary[Port]
    } yield decodableService(address, nodeAddress, port)

  private val genEntry: Gen[Either[Json, ConsulApi.Service]] =
    Gen.oneOf(genUndecodableEntry.map(_.asLeft), genDecodableService.map(_.asRight))

  private def warnings(logged: Vector[LogMessage]): Vector[LogMessage] =
    logged.filter(_.level == LogLevel.Warn)

  test("a lookup yields exactly the entries it can decode, warning once if it skipped any, and fails if it can decode none") {
    PropF.forAllF(Gen.resize(10, Gen.listOf(genEntry))) { (entries: List[Either[Json, ConsulApi.Service]]) =>
      val body = Json.fromValues(entries.map(_.fold(identity, _.asJson)))
      val decodable = entries.toVector.collect { case Right(service) =>
        Uri.Authority(None, Host.fromIpAddress(service.address.getOrElse(service.nodeAddress)), service.port.value.some)
      }
      val skipped = entries.count(_.isLeft)
      val noneDecodable = entries.nonEmpty && decodable.isEmpty

      val program =
        // the second answer is what's seen if the lookup of `body` fails; it's delayed so it can't replace `body`'s first
        ConsulApi.scripted(Vector(AnswersWith(body), AnswersAfter(1.second, Vector(backoffService)), NeverAnswers)).flatMap { case (client, _) =>
          withAlg(client) {
            _.authoritiesForService(partlyDecodableServiceName).use(identity).timeout(1.minute)
          }
        }

      TestControl.executeEmbed(program).map { case (authorities, logged) =>
        if (noneDecodable) {
          assertEquals(authorities, Vector(backoffServiceAuthority))
          assertEquals(retryWarnings(logged).length, 1, logged)
          assertEquals(warnings(logged), retryWarnings(logged))
        } else {
          assertEquals(authorities, decodable)
          assertEquals(warnings(logged).length, if (skipped == 0) 0 else 1, logged)
          warnings(logged).foreach { warning =>
            assert(warning.message.contains(partlyDecodableServiceName.value), warning.message)
            assert(warning.message.contains(s"skipped $skipped of ${entries.length} "), warning.message)
            assert(warning.message.contains("could not be decoded"), warning.message)
          }
        }
        logged.foreach(message => assert(!message.message.contains(nodeMetadata), message.message))
      }
    }
  }

  test("a lookup skips an entry whose addresses are both hostnames, naming the field it couldn't decode") {
    val body = Json.arr(backoffService.asJson, hostnameEntry)

    val program =
      ConsulApi.scripted(Vector(AnswersWith(body), NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(identity).timeout(1.minute)
        }
      }

    TestControl.executeEmbed(program).map { case (authorities, logged) =>
      assertEquals(authorities, Vector(backoffServiceAuthority))
      assertEquals(warnings(logged).length, 1, logged)
      warnings(logged).foreach { warning =>
        assert(warning.message.contains(backoffServiceName.value), warning.message)
        assert(warning.message.contains("skipped 1 of 2 "), warning.message)
        assert(warning.message.contains(".Service.Address: IP address could not be decoded"), warning.message)
        assert(warning.message.contains(".Node.Address: IP address could not be decoded"), warning.message)
      }
    }
  }

  test("when every entry is undecodable, the lookup fails and is retried, so authoritiesForService waits for one it can decode") {
    val program =
      ConsulApi.scripted(Vector(AnswersWith(Json.arr(hostnameEntry)), answers, NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(identity).timeout(1.minute)
        }
      }

    TestControl.executeEmbed(program).map { case (authorities, logged) =>
      assertEquals(authorities, Vector(backoffServiceAuthority))
      assertEquals(retryWarnings(logged).length, 1, logged)
      assertEquals(warnings(logged), retryWarnings(logged))
      assertEquals(retryWarnings(logged).map(_.throwOpt.collect { case Errors(failures) => failures.length }), Vector(2.some), logged)
    }
  }

  test("a lookup whose response has an entry that isn't an object fails and is retried") {
    val body = Json.arr(backoffService.asJson, Json.fromString("not an entry"))

    val program =
      ConsulApi.scripted(Vector(AnswersWith(body), answers, NeverAnswers)).flatMap { case (client, _) =>
        withAlg(client) {
          _.authoritiesForService(backoffServiceName).use(identity).timeout(1.minute)
        }
      }

    TestControl.executeEmbed(program).map { case (authorities, logged) =>
      assertEquals(authorities, Vector(backoffServiceAuthority))
      assertEquals(retryWarnings(logged).map(_.throwOpt.collect { case _: Errors => () }), Vector(().some), logged)
    }
  }

  test("releasing the resource while a lookup is in flight finalizes promptly") {
    val program =
      ConsulApi.scripted(Vector(answers, NeverAnswers)).flatMap { case (client, requests) =>
        withAlg(client, longPollTimeout = 60.seconds) {
          _.authoritiesForService(backoffServiceName).allocated.flatMap { case (_, release) =>
            for {
              _ <- IO.sleep(10.seconds) // the second lookup started at 0 s and is still waiting on Consul
              requestsBefore <- requests
              _ <- IO(assertEquals(requestsBefore.length, 2))
              before <- IO.monotonic
              _ <- release
              after <- IO.monotonic
              requestsAfter <- requests
            } yield (after - before, requestsAfter.length - requestsBefore.length)
          }
        }
      }

    TestControl.executeEmbed(program).map { case ((releaseDuration, requestsDuringRelease), _) =>
      assertEquals(releaseDuration, Duration.Zero)
      assertEquals(requestsDuringRelease, 0)
    }
  }
}
object ConsulServiceDiscoveryAlgSpec {
  /** Stands in for the node metadata a Consul entry can carry, which must stay out of the logs. */
  private val nodeMetadata = "node-metadata-marker"

  private def rawEntry(serviceAddress: String, nodeAddress: String, port: Int): Json =
    json"""{
      "Node": {"Address": $nodeAddress, "Meta": {"note": $nodeMetadata}},
      "Service": {"Address": $serviceAddress, "Port": $port}
    }"""

  private[consul] val hostnameEntry: Json = rawEntry("service.example.com", "node.example.com", 8080)

  private val genHostname: Gen[String] = Gen.identifier.map(_ + ".example.com")

  /** An entry with no IP address to use, or with a port out of range. */
  private val genUndecodableEntry: Gen[Json] =
    Gen.oneOf(
      for {
        serviceAddress <- Gen.oneOf(Gen.const(""), genHostname)
        nodeAddress <- genHostname
        port <- arbitrary[Port]
      } yield rawEntry(serviceAddress, nodeAddress, port.value),
      for {
        address <- arbitrary[IpAddress]
        port <- Gen.oneOf(Gen.choose(Int.MinValue, -1), Gen.choose(65536, Int.MaxValue))
      } yield rawEntry(address.toString, address.toString, port),
    )

  private val spanStartFailure = new RuntimeException("simulated failure to start a span")

  /** A real SDK tracer provider whose spans can't start, because generating a span's ID fails. */
  private[consul] val tracerProviderThatCannotStartSpans: Resource[IO, TracerProvider[IO]] =
    Random.scalaUtilRandomSeedInt[IO](42).toResource.flatMap { random =>
      val randomThatFails = random.mapK(new (IO ~> IO) {
        override def apply[A](fa: IO[A]): IO[A] = spanStartFailure.raiseError[IO, A]
      })

      TracesTestkit
        .inMemory[IO](_.addTracerProviderCustomizer(_.withIdGenerator(IdGenerator.random[IO](Monad[IO], randomThatFails))))
        .map(_.tracerProvider)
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

    /** A few other services are enough to show they're filtered out. At full size, a generated progression
      * holds up to size² services, and generating and serving that many makes the progression property slow
      * enough on Scala.js to hit munit's 30 s test timeout.
      */
    private val genOtherServices: Gen[List[Service]] = Gen.resize(10, Gen.listOf(arbService.arbitrary))

    /** Generates a random ordering of the indexes `0 until size`, by sorting them on generated keys. */
    private def genPermutation(size: Int): Gen[Vector[Int]] =
      Gen.listOfN(size, arbitrary[Long]).map(_.toVector.zipWithIndex.sortBy(_._1).map(_._2))

    val genServiceListThatMayContainTheGivenName: Gen[(ServiceName, Option[Boolean]) => Vector[Service]] =
      for {
        namedGen <- Gen.option(genService)
        otherServices <- genOtherServices
        permutation <- genPermutation(namedGen.toVector.length + otherServices.length)
      } yield { (serviceName: ServiceName, healthOverride: Option[Boolean]) =>
        val namedService: Option[Service] = namedGen.map(_(serviceName, healthOverride))
        val services = namedService.toVector ++ otherServices

        permutation.map(services(_))
      }

    val genServiceListThatDoesContainTheGivenName: Gen[(ServiceName, Option[Boolean]) => Vector[Service]] =
      for {
        namedGen <- genService
        otherServices <- genOtherServices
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

  sealed trait ScriptedOutcome
  object ScriptedOutcome {
    final case class Answers(instances: Vector[Service]) extends ScriptedOutcome
    final case class AnswersAfter(duration: FiniteDuration, instances: Vector[Service]) extends ScriptedOutcome
    final case class FailsAfter(duration: FiniteDuration) extends ScriptedOutcome
    case object NeverAnswers extends ScriptedOutcome
    /** Answers with `body` as it is, for responses that `Service` can't express. */
    final case class AnswersWith(body: Json) extends ScriptedOutcome
    /** Sends the response headers, then a body that never sends a byte or ends. */
    case object BodyNeverEnds extends ScriptedOutcome
    val failsImmediately: ScriptedOutcome = FailsAfter(Duration.Zero)
  }

  final case class ScriptedRequest(answered: Boolean, startedAt: FiniteDuration)

  val scriptedFailure = new java.io.IOException("simulated Consul failure")

  /** A Consul stub whose Nth request answers or fails as `outcomes(N)` says, recording whether it
    * answered and when it started. Requests beyond the script fail immediately, until `maxRequests`,
    * after which they hang so that a missing backoff shows up as a failed assertion instead of an
    * endless loop in simulated time.
    */
  def scripted(outcomes: Vector[ScriptedOutcome]): IO[(Client[IO], IO[Vector[ScriptedRequest]])] = {
    import ScriptedOutcome._

    val maxRequests = 100

    Ref[IO].of(Vector.empty[ScriptedRequest]).map { requests =>
      val app = HttpApp[IO] { _ =>
        IO.monotonic
          .flatMap { now =>
            requests.modify { seen =>
              val outcome = outcomes.lift(seen.length).getOrElse(failsImmediately)
              val answered = outcome match {
                case Answers(_) | AnswersAfter(_, _) | AnswersWith(_) => true
                case FailsAfter(_) | NeverAnswers | BodyNeverEnds => false
              }
              (seen :+ ScriptedRequest(answered, now), (seen.length, outcome))
            }
          }
          .flatMap {
            case (requestNumber, _) if requestNumber >= maxRequests =>
              IO.never
            case (_, Answers(instances)) =>
              Response[IO](Status.Ok).withEntity(instances.asJson).pure[IO]
            case (_, AnswersAfter(duration, instances)) =>
              Response[IO](Status.Ok).withEntity(instances.asJson).pure[IO].delayBy(duration)
            case (_, FailsAfter(duration)) =>
              scriptedFailure.raiseError[IO, Response[IO]].delayBy(duration)
            case (_, AnswersWith(body)) =>
              Response[IO](Status.Ok).withEntity(body).pure[IO]
            case (_, NeverAnswers) =>
              IO.never
            case (_, BodyNeverEnds) =>
              Response[IO](Status.Ok).withBodyStream(Stream.never[IO]).pure[IO]
          }
      }

      // Unlike Client.fromHttpApp, which drains a response's body when it's released, this hands each response back
      // as the app made it, so releasing one whose body never ends (BodyNeverEnds) doesn't wait for it forever.
      (Client[IO](app(_).toResource), requests.get)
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
