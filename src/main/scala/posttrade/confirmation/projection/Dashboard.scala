package posttrade.confirmation.projection

import cats.effect.{Concurrent, Ref}
import fs2.Stream
import io.circe.Codec
import posttrade.confirmation.domain.*
import posttrade.confirmation.domain.Event.*
import posttrade.confirmation.store.StoredEvent

import java.time.{Instant, LocalDate}

/** One row of the operations blotter. */
final case class TradeRow(
    tradeId: String,
    counterparty: String,
    isin: String,
    side: Side,
    quantity: BigDecimal,
    settlementDate: LocalDate,
    status: ConfirmationStatus,
    confirmationVersion: Int,
    disputeReason: Option[DisputeReason],
    lastUpdated: Instant,
    version: Long
) derives Codec.AsObject

final case class DashboardSummary(
    byStatus: Map[String, Int],
    awaitingAffirmation: List[TradeRow],
    disputed: List[TradeRow]
) derives Codec.AsObject

/** Read model (the "Q" in CQRS). Built only from events, so it can be thrown away and rebuilt at any time. */
final case class ReadModel(rows: Map[String, TradeRow]):

  def apply(stored: StoredEvent): ReadModel =
    val id = stored.streamId.value
    // ignore duplicates and replays of events we have already applied
    if rows.get(id).exists(_.version >= stored.version) then this
    else
      val updated: Option[TradeRow] = (stored.event, rows.get(id)) match
        case (TradeBooked(_, d, at), None) =>
          Some(
            TradeRow(id, d.counterparty, d.isin, d.side, d.quantity, d.settlementDate, ConfirmationStatus.Booked, 0, None, at, stored.version)
          )
        case (ConfirmationSent(_, _, v, at), Some(r)) =>
          Some(r.copy(status = ConfirmationStatus.ConfirmationSent, confirmationVersion = v, lastUpdated = at))
        case (TradeAffirmed(_, _, at), Some(r)) =>
          Some(r.copy(status = ConfirmationStatus.Affirmed, disputeReason = None, lastUpdated = at))
        case (TradeDisputed(_, reason, _, at), Some(r)) =>
          Some(r.copy(status = ConfirmationStatus.Disputed, disputeReason = Some(reason), lastUpdated = at))
        case (TradeAmended(_, _, d, at), Some(r)) =>
          Some(
            r.copy(quantity = d.quantity, settlementDate = d.settlementDate, status = ConfirmationStatus.Booked, lastUpdated = at)
          )
        case (TradeCancelled(_, _, at), Some(r)) =>
          Some(r.copy(status = ConfirmationStatus.Cancelled, lastUpdated = at))
        case _ => None
      updated.fold(this)(row => ReadModel(rows.updated(id, row.copy(version = stored.version))))

  def row(tradeId: TradeId): Option[TradeRow] = rows.get(tradeId.value)

  /** Unaffirmed trades settling by the next day after `asOf` - the queue ops chase before the affirmation cut-off. */
  def summary(asOf: LocalDate): DashboardSummary =
    val all = rows.values.toList
    DashboardSummary(
      byStatus = all.groupBy(_.status.toString).view.mapValues(_.size).toMap,
      awaitingAffirmation = all
        .filter(r => r.status == ConfirmationStatus.Booked || r.status == ConfirmationStatus.ConfirmationSent)
        .filter(r => !r.settlementDate.isAfter(asOf.plusDays(1)))
        .sortBy(_.settlementDate),
      disputed = all.filter(_.status == ConfirmationStatus.Disputed).sortBy(_.lastUpdated)
    )

object ReadModel:
  val empty: ReadModel = ReadModel(Map.empty)

  /** Keeps a `Ref[ReadModel]` up to date from a live event stream. Run it in the background. */
  def project[F[_]: Concurrent](events: Stream[F, StoredEvent], ref: Ref[F, ReadModel]): Stream[F, Unit] =
    events.evalMap(e => ref.update(_.apply(e)))
