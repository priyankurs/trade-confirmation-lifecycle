package posttrade.confirmation.http

import cats.effect.{Async, Ref}
import cats.syntax.all.*
import io.circe.{Codec, Json}
import io.circe.syntax.*
// Only Json gets an entity codec; typed bodies go through decodeJson / asJson explicitly so that
// plain-text endpoints such as POST /fix are not accidentally treated as JSON strings.
import org.http4s.circe.*
import org.http4s.dsl.Http4sDsl
import org.http4s.{HttpRoutes, Response}
import posttrade.confirmation.app.ConfirmationService
import posttrade.confirmation.domain.*
import posttrade.confirmation.fix.{FixCodec, FixTranslator}
import posttrade.confirmation.projection.ReadModel

import java.time.{Instant, LocalDate, ZoneOffset}

final case class BookTradeRequest(tradeId: TradeId, details: TradeDetails) derives Codec.AsObject
final case class SendConfirmationRequest(channel: Channel) derives Codec.AsObject
final case class AffirmRequest(counterpartyRef: String) derives Codec.AsObject
final case class DisputeRequest(reason: DisputeReason, comment: String) derives Codec.AsObject
final case class CancelRequest(reason: String) derives Codec.AsObject
final case class StoredEventView(version: Long, event: Event) derives Codec.AsObject

/** REST API for operations users and upstream systems.
  *
  * {{{
  * POST /trades                          book a trade
  * POST /trades/{id}/confirmations       send (or re-send) the confirmation
  * POST /trades/{id}/affirm              counterparty affirmed
  * POST /trades/{id}/dispute             counterparty rejected the confirmation
  * POST /trades/{id}/amend               correct economics before affirmation
  * POST /trades/{id}/cancel              cancel
  * GET  /trades/{id}                     current row from the read model
  * GET  /trades/{id}/events              full audit trail from the event store
  * GET  /trades/{id}/confirmation.fix    the outbound 35=AK message for the current state
  * GET  /dashboard                       counts by status, affirmation queue, disputes
  * POST /fix                             ingest a raw FIX message (35=8 or 35=AU)
  * }}}
  */
final class Routes[F[_]: Async](service: ConfirmationService[F], readModel: Ref[F, ReadModel]) extends Http4sDsl[F]:

  private def now: F[Instant] = Async[F].realTimeInstant

  val routes: HttpRoutes[F] = HttpRoutes.of[F] {

    case req @ POST -> Root / "trades" =>
      for
        body <- req.decodeJson[BookTradeRequest]
        at   <- now
        resp <- run(Command.BookTrade(body.tradeId, body.details, at), created = true)
      yield resp

    case req @ POST -> Root / "trades" / id / "confirmations" =>
      req.decodeJson[SendConfirmationRequest].flatMap(b => now.flatMap(at => run(Command.SendConfirmation(TradeId(id), b.channel, at))))

    case req @ POST -> Root / "trades" / id / "affirm" =>
      req.decodeJson[AffirmRequest].flatMap(b => now.flatMap(at => run(Command.Affirm(TradeId(id), b.counterpartyRef, at))))

    case req @ POST -> Root / "trades" / id / "dispute" =>
      req.decodeJson[DisputeRequest].flatMap(b => now.flatMap(at => run(Command.Dispute(TradeId(id), b.reason, b.comment, at))))

    case req @ POST -> Root / "trades" / id / "amend" =>
      req.decodeJson[Amendment].flatMap(a => now.flatMap(at => run(Command.Amend(TradeId(id), a, at))))

    case req @ POST -> Root / "trades" / id / "cancel" =>
      req.decodeJson[CancelRequest].flatMap(b => now.flatMap(at => run(Command.Cancel(TradeId(id), b.reason, at))))

    case GET -> Root / "trades" / id =>
      readModel.get.map(_.row(TradeId(id))).flatMap {
        case Some(row) => Ok(row.asJson)
        case None      => NotFound(error(s"Trade $id not found"))
      }

    case GET -> Root / "trades" / id / "events" =>
      service.history(TradeId(id)).flatMap { events =>
        if events.isEmpty then NotFound(error(s"Trade $id not found"))
        else Ok(events.map(e => StoredEventView(e.version, e.event)).asJson)
      }

    case GET -> Root / "trades" / id / "confirmation.fix" =>
      (service.state(TradeId(id)), now).tupled.flatMap {
        case (active: State.Active, at) =>
          Ok(FixCodec.pretty(FixTranslator.confirmation(active, "BUYSIDE", active.details.counterparty, 1, at)))
        case _ => NotFound(error(s"Trade $id not found"))
      }

    case GET -> Root / "dashboard" =>
      for
        at    <- now
        model <- readModel.get
        resp  <- Ok(model.summary(LocalDate.ofInstant(at, ZoneOffset.UTC)).asJson)
      yield resp

    case req @ POST -> Root / "fix" =>
      for
        raw  <- req.as[String]
        at   <- now
        resp <- ingestFix(raw, at)
      yield resp
  }

  private def run(command: Command, created: Boolean = false): F[Response[F]] =
    service.handle(command).flatMap {
      case Right(events) =>
        val body = Json.obj("tradeId" -> command.tradeId.asJson, "events" -> events.asJson)
        if created then Created(body) else Ok(body)
      case Left(r: Rejection.TradeNotFound)          => NotFound(error(r.message))
      case Left(r: Rejection.ConcurrentModification) => Conflict(error(r.message))
      case Left(r)                                   => UnprocessableEntity(error(r.message))
    }

  private def ingestFix(raw: String, at: Instant): F[Response[F]] =
    FixCodec.parse(raw).flatMap(FixTranslator.toCommand(_, at)) match
      case Left(err)      => BadRequest(error(err.message))
      case Right(command) => run(command)

  private def error(message: String): Json = Json.obj("error" -> message.asJson)
