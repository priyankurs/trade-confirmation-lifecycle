package posttrade.confirmation.domain

import posttrade.confirmation.domain.Command.*
import posttrade.confirmation.domain.ConfirmationStatus as CS
import posttrade.confirmation.domain.Event.*

/** State of one trade's confirmation, rebuilt by folding its events. */
enum State:
  case Empty
  case Active(
      tradeId: TradeId,
      details: TradeDetails,
      status: ConfirmationStatus,
      confirmationVersion: Int,
      lastDispute: Option[DisputeReason]
  )

/** The confirmation aggregate, written as a pure "decider":
  *
  * {{{
  * decide : (Command, State) => Either[Rejection, List[Event]]
  * evolve : (State, Event)   => State
  * }}}
  *
  * Lifecycle:
  * {{{
  * Booked ──send──▶ ConfirmationSent ──affirm──▶ Affirmed
  *   ▲                  │
  *   │                dispute
  *   │                  ▼
  *   └────amend──── Disputed
  *
  * any non-cancelled state ──cancel──▶ Cancelled
  * }}}
  *
  * Rules a real affirmation desk cares about:
  *   - an amendment always sends the trade back to Booked, so the corrected economics must be re-confirmed;
  *   - affirmed trades cannot be amended - they are cancelled and re-booked (cancel / correct);
  *   - a duplicate affirmation (e.g. a FIX resend) is accepted as a no-op rather than an error.
  */
object TradeConfirmation:

  val initial: State = State.Empty

  def decide(command: Command, state: State): Either[Rejection, List[Event]] =
    (command, state) match
      case (BookTrade(id, details, at), State.Empty) =>
        TradeDetails
          .validate(details)
          .left
          .map(reason => Rejection.InvalidDetails(id, reason))
          .map(valid => List(TradeBooked(id, valid, at)))

      case (BookTrade(id, _, _), _: State.Active) =>
        Left(Rejection.TradeAlreadyExists(id))

      case (cmd, State.Empty) =>
        Left(Rejection.TradeNotFound(cmd.tradeId))

      case (cmd, active: State.Active) =>
        decideActive(cmd, active)

  private def decideActive(command: Command, s: State.Active): Either[Rejection, List[Event]] =
    def invalid(op: String): Either[Rejection, List[Event]] = Left(Rejection.InvalidTransition(s.tradeId, s.status, op))

    command match
      case SendConfirmation(id, channel, at) =>
        if s.status == CS.Booked then Right(List(ConfirmationSent(id, channel, s.confirmationVersion + 1, at)))
        else invalid("send a confirmation for")

      case Affirm(id, ref, at) =>
        s.status match
          case CS.ConfirmationSent => Right(List(TradeAffirmed(id, ref, at)))
          case CS.Affirmed         => Right(Nil) // idempotent: duplicate affirmation
          case _                   => invalid("affirm")

      case Dispute(id, reason, comment, at) =>
        if s.status == CS.ConfirmationSent then Right(List(TradeDisputed(id, reason, comment, at)))
        else invalid("dispute")

      case Amend(id, amendment, at) =>
        s.status match
          case CS.Booked | CS.ConfirmationSent | CS.Disputed =>
            if amendment.isEmpty then Left(Rejection.InvalidDetails(id, "amendment changes nothing"))
            else
              TradeDetails
                .validate(amendment.applyTo(s.details))
                .left
                .map(reason => Rejection.InvalidDetails(id, reason))
                .map(updated => List(TradeAmended(id, amendment, updated, at)))
          case CS.Affirmed  => invalid("amend (cancel and re-book instead)")
          case CS.Cancelled => invalid("amend")

      case Cancel(id, reason, at) =>
        if s.status == CS.Cancelled then invalid("cancel")
        else Right(List(TradeCancelled(id, reason, at)))

      case BookTrade(id, _, _) =>
        Left(Rejection.TradeAlreadyExists(id))

  def evolve(state: State, event: Event): State =
    (state, event) match
      case (State.Empty, TradeBooked(id, details, _)) =>
        State.Active(id, details, CS.Booked, confirmationVersion = 0, lastDispute = None)

      case (s: State.Active, ConfirmationSent(_, _, version, _)) =>
        s.copy(status = CS.ConfirmationSent, confirmationVersion = version)

      case (s: State.Active, TradeAffirmed(_, _, _)) =>
        s.copy(status = CS.Affirmed)

      case (s: State.Active, TradeDisputed(_, reason, _, _)) =>
        s.copy(status = CS.Disputed, lastDispute = Some(reason))

      case (s: State.Active, TradeAmended(_, _, details, _)) =>
        s.copy(details = details, status = CS.Booked)

      case (s: State.Active, TradeCancelled(_, _, _)) =>
        s.copy(status = CS.Cancelled)

      // Events are facts that were valid when they were written, so anything else is a corrupt stream.
      case (s, e) =>
        throw new IllegalStateException(s"Cannot apply ${e.getClass.getSimpleName} to $s")

  def replay(events: Iterable[Event]): State = events.foldLeft(initial)(evolve)
