package posttrade.confirmation.domain

import io.circe.Codec

import java.time.Instant

/** Intent sent to a trade's confirmation aggregate. Commands can be rejected. */
enum Command:
  def tradeId: TradeId

  case BookTrade(tradeId: TradeId, details: TradeDetails, at: Instant)
  case SendConfirmation(tradeId: TradeId, channel: Channel, at: Instant)
  case Affirm(tradeId: TradeId, counterpartyRef: String, at: Instant)
  case Dispute(tradeId: TradeId, reason: DisputeReason, comment: String, at: Instant)
  case Amend(tradeId: TradeId, amendment: Amendment, at: Instant)
  case Cancel(tradeId: TradeId, reason: String, at: Instant)

/** Facts that have happened. Events are immutable and are the only source of truth for an aggregate. */
enum Event derives Codec.AsObject:
  def tradeId: TradeId
  def at: Instant

  case TradeBooked(tradeId: TradeId, details: TradeDetails, at: Instant)
  case ConfirmationSent(tradeId: TradeId, channel: Channel, version: Int, at: Instant)
  case TradeAffirmed(tradeId: TradeId, counterpartyRef: String, at: Instant)
  case TradeDisputed(tradeId: TradeId, reason: DisputeReason, comment: String, at: Instant)
  case TradeAmended(tradeId: TradeId, amendment: Amendment, details: TradeDetails, at: Instant)
  case TradeCancelled(tradeId: TradeId, reason: String, at: Instant)

enum Rejection:
  case TradeNotFound(tradeId: TradeId)
  case TradeAlreadyExists(tradeId: TradeId)
  case InvalidTransition(tradeId: TradeId, status: ConfirmationStatus, command: String)
  case InvalidDetails(tradeId: TradeId, reason: String)
  case ConcurrentModification(tradeId: TradeId)

  def message: String = this match
    case Rejection.TradeNotFound(id)                 => s"Trade ${id.value} not found"
    case Rejection.TradeAlreadyExists(id)            => s"Trade ${id.value} already exists"
    case Rejection.InvalidTransition(id, status, op) => s"Cannot $op trade ${id.value} while it is $status"
    case Rejection.InvalidDetails(id, reason)        => s"Invalid details for trade ${id.value}: $reason"
    case Rejection.ConcurrentModification(id)        => s"Trade ${id.value} was modified concurrently, retry"
