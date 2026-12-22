package posttrade.confirmation

import cats.effect.{IO, IOApp, Ref, Resource}
import com.comcast.ip4s.*
import doobie.Transactor
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.middleware.Logger
import org.typelevel.log4cats.LoggerFactory
import org.typelevel.log4cats.slf4j.Slf4jFactory
import posttrade.confirmation.app.ConfirmationService
import posttrade.confirmation.http.Routes
import posttrade.confirmation.projection.ReadModel
import posttrade.confirmation.store.{EventStore, InMemoryEventStore, PostgresEventStore}

/** Starts the HTTP API on port 8080.
  *
  * Uses the in-memory event store by default. Set `EVENT_STORE=postgres` (plus `DB_URL`, `DB_USER`, `DB_PASSWORD`) to
  * use Postgres - `docker compose up -d` starts one with the schema already applied.
  */
object Main extends IOApp.Simple:

  given LoggerFactory[IO] = Slf4jFactory.create[IO]

  def run: IO[Unit] = app.useForever

  private def app: Resource[IO, Unit] =
    for
      store     <- Resource.eval(eventStore)
      readModel <- Resource.eval(Ref.of[IO, ReadModel](ReadModel.empty))
      _         <- ReadModel.project(store.subscribe, readModel).compile.drain.background
      service    = ConfirmationService[IO](store)
      httpApp    = Logger.httpApp(logHeaders = false, logBody = true)(Routes[IO](service, readModel).routes.orNotFound)
      _ <- EmberServerBuilder
             .default[IO]
             .withHost(ipv4"0.0.0.0")
             .withPort(port"8080")
             .withHttpApp(httpApp)
             .build
      _ <- Resource.eval(IO.println("Trade confirmation service listening on http://localhost:8080"))
    yield ()

  private def eventStore: IO[EventStore[IO]] =
    sys.env.get("EVENT_STORE").map(_.toLowerCase) match
      case Some("postgres") =>
        val xa = Transactor.fromDriverManager[IO](
          driver = "org.postgresql.Driver",
          url = sys.env.getOrElse("DB_URL", "jdbc:postgresql://localhost:5432/confirmations"),
          user = sys.env.getOrElse("DB_USER", "postgres"),
          password = sys.env.getOrElse("DB_PASSWORD", "postgres"),
          logHandler = None
        )
        IO.println("Using Postgres event store") *> PostgresEventStore.create[IO](xa)
      case _ =>
        IO.println("Using in-memory event store") *> InMemoryEventStore.create[IO]
