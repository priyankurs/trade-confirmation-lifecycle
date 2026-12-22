package posttrade.confirmation.domain

import io.circe.{Codec, Decoder, Encoder}

import java.time.LocalDate

opaque type TradeId = String

object TradeId:
  def apply(raw: String): TradeId = raw.trim
  extension (id: TradeId) def value: String = id

  given Encoder[TradeId] = Encoder.encodeString
  given Decoder[TradeId] = Decoder.decodeString.emap { s =>
    if s.trim.isEmpty then Left("tradeId must not be empty") else Right(TradeId(s))
  }

/** Encodes a parameterless enum as its case name, e.g. "Buy", rather than circe's default {"Buy":{}}. */
private def enumCodec[E](values: Array[E], name: String): Codec[E] =
  Codec.from(
    Decoder.decodeString.emap(s => values.find(_.toString == s).toRight(s"Unknown $name '$s'")),
    Encoder.encodeString.contramap(_.toString)
  )

enum Side:
  case Buy, Sell

object Side:
  given Codec[Side] = enumCodec(Side.values, "side")

/** Confirmation channel the trade is confirmed over. */
enum Channel:
  case Fix, Swift, Ctm, Email

object Channel:
  given Codec[Channel] = enumCodec(Channel.values, "channel")

/** Why the counterparty refused to affirm. The first three map onto FIX ConfirmRejReason (tag 774). */
enum DisputeReason:
  case MismatchedAccount, MissingSettlementInstructions, EconomicsMismatch, Other

object DisputeReason:
  given Codec[DisputeReason] = enumCodec(DisputeReason.values, "dispute reason")

enum ConfirmationStatus:
  case Booked, ConfirmationSent, Affirmed, Disputed, Cancelled

object ConfirmationStatus:
  given Codec[ConfirmationStatus] = enumCodec(ConfirmationStatus.values, "status")

final case class TradeDetails(
    isin: String,
    side: Side,
    quantity: BigDecimal,
    price: BigDecimal,
    currency: String,
    tradeDate: LocalDate,
    settlementDate: LocalDate,
    counterparty: String,
    account: String
) derives Codec.AsObject:
  def grossAmount: BigDecimal = quantity * price

object TradeDetails:
  def validate(d: TradeDetails): Either[String, TradeDetails] =
    if d.quantity <= 0 then Left("quantity must be positive")
    else if d.price <= 0 then Left("price must be positive")
    else if d.settlementDate.isBefore(d.tradeDate) then Left("settlement date is before trade date")
    else if !d.currency.matches("[A-Z]{3}") then Left(s"currency '${d.currency}' is not an ISO 4217 code")
    else if d.counterparty.trim.isEmpty then Left("counterparty is required")
    else Right(d)

/** Fields that may be corrected before affirmation. */
final case class Amendment(
    quantity: Option[BigDecimal] = None,
    price: Option[BigDecimal] = None,
    settlementDate: Option[LocalDate] = None,
    account: Option[String] = None
) derives Codec.AsObject:
  def isEmpty: Boolean = quantity.isEmpty && price.isEmpty && settlementDate.isEmpty && account.isEmpty

  def applyTo(d: TradeDetails): TradeDetails =
    d.copy(
      quantity = quantity.getOrElse(d.quantity),
      price = price.getOrElse(d.price),
      settlementDate = settlementDate.getOrElse(d.settlementDate),
      account = account.getOrElse(d.account)
    )
