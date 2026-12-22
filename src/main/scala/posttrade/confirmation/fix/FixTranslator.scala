package posttrade.confirmation.fix

import posttrade.confirmation.domain.*

import java.time.format.DateTimeFormatter
import java.time.{Instant, LocalDate, ZoneOffset}
import scala.util.Try

/** Maps FIX application messages onto domain commands, and domain state onto outbound FIX confirmations.
  *
  * Inbound:
  *   - `35=8` ExecutionReport with ExecType Trade (`150=F`, or `1`/`2` for FIX 4.2 fills) → [[Command.BookTrade]]
  *   - `35=AU` ConfirmationAck with AffirmStatus `940=3` → [[Command.Affirm]], `940=2` → [[Command.Dispute]]
  *
  * Outbound:
  *   - `35=AK` Confirmation, sent as New (`666=0`) on the first version and Replace (`666=1`) after an amendment.
  *
  * This is a focused subset of FIX 4.4 for the confirmation workflow, not a full session layer: sequence numbers,
  * resend requests and heartbeats belong to a FIX engine such as QuickFIX/J.
  */
object FixTranslator:

  private val FixDate     = DateTimeFormatter.BASIC_ISO_DATE // yyyyMMdd
  private val FixDateTime = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC)

  def toCommand(msg: FixMessage, receivedAt: Instant): Either[FixError, Command] =
    msg.msgType match
      case "8"   => executionReport(msg, receivedAt)
      case "AU"  => confirmationAck(msg, receivedAt)
      case other => Left(FixError.Unsupported(s"MsgType=$other"))

  private def executionReport(msg: FixMessage, at: Instant): Either[FixError, Command] =
    for
      execType <- msg.require(Tags.ExecType)
      _ <- Either.cond(
             Set("F", "1", "2").contains(execType),
             (),
             FixError.Unsupported(s"ExecutionReport with ExecType=$execType (only trades are booked)")
           )
      execId   <- msg.require(Tags.ExecID)
      isin     <- parseIsin(msg)
      side     <- parseSide(msg)
      qty      <- parseDecimal(msg, Tags.LastQty)
      px       <- parseDecimal(msg, Tags.LastPx)
      ccy      <- msg.require(Tags.Currency)
      tradeDt  <- parseDate(msg, Tags.TradeDate)
      settleDt <- parseDate(msg, Tags.SettlDate)
      cpty     <- msg.require(Tags.SenderCompID)
      account  <- msg.require(Tags.Account)
    yield Command.BookTrade(
      TradeId(execId),
      TradeDetails(isin, side, qty, px, ccy, tradeDt, settleDt, cpty, account),
      at
    )

  private def confirmationAck(msg: FixMessage, at: Instant): Either[FixError, Command] =
    for
      confirmId <- msg.require(Tags.ConfirmID)
      status    <- msg.require(Tags.AffirmStatus)
      command   <- ackToCommand(msg, TradeId(confirmId), status, at)
    yield command

  private def ackToCommand(msg: FixMessage, id: TradeId, affirmStatus: String, at: Instant): Either[FixError, Command] =
    affirmStatus match
      case "3" =>
        val ref = s"${msg.get(Tags.SenderCompID).getOrElse("?")}:${msg.get(Tags.MsgSeqNum).getOrElse("?")}"
        Right(Command.Affirm(id, ref, at))
      case "2" =>
        val reason = msg.get(Tags.ConfirmRejReason) match
          case Some("1") => DisputeReason.MismatchedAccount
          case Some("2") => DisputeReason.MissingSettlementInstructions
          case _         => DisputeReason.Other
        Right(Command.Dispute(id, reason, msg.get(Tags.Text).getOrElse(""), at))
      case "1" =>
        Left(FixError.Unsupported("AffirmStatus=1 (received) does not change the trade's state"))
      case other =>
        Left(FixError.InvalidValue(Tags.AffirmStatus, other))

  /** Renders a `35=AK` Confirmation for the given trade state. */
  def confirmation(
      trade: State.Active,
      senderCompId: String,
      targetCompId: String,
      msgSeqNum: Int,
      sendingTime: Instant
  ): String =
    val d = trade.details
    FixCodec.encode(
      "FIX.4.4",
      List(
        Tags.MsgType          -> "AK",
        Tags.SenderCompID     -> senderCompId,
        Tags.TargetCompID     -> targetCompId,
        Tags.MsgSeqNum        -> msgSeqNum.toString,
        Tags.SendingTime      -> FixDateTime.format(sendingTime),
        Tags.ConfirmID        -> trade.tradeId.value,
        Tags.ConfirmTransType -> (if trade.confirmationVersion <= 1 then "0" else "1"), // New / Replace
        Tags.ConfirmType      -> "2",                                                  // Confirmation
        Tags.ConfirmStatus    -> "4",                                                  // Confirmed
        Tags.TransactTime     -> FixDateTime.format(sendingTime),
        Tags.TradeDate        -> FixDate.format(d.tradeDate),
        Tags.AllocAccount     -> d.account,
        Tags.AllocQty         -> d.quantity.bigDecimal.toPlainString,
        Tags.Side             -> (if d.side == Side.Buy then "1" else "2"),
        Tags.SecurityID       -> d.isin,
        Tags.SecurityIDSource -> "4", // ISIN
        Tags.AvgPx            -> d.price.bigDecimal.toPlainString,
        Tags.Currency         -> d.currency,
        Tags.GrossTradeAmt    -> d.grossAmount.bigDecimal.toPlainString,
        Tags.SettlDate        -> FixDate.format(d.settlementDate)
      )
    )

  private def parseIsin(msg: FixMessage): Either[FixError, String] =
    msg.get(Tags.SecurityIDSource) match
      case Some("4") => msg.require(Tags.SecurityID)
      case Some(other) => Left(FixError.Unsupported(s"SecurityIDSource=$other (only ISIN, 22=4, is supported)"))
      case None        => Left(FixError.MissingTag(Tags.SecurityIDSource, msg.msgType))

  private def parseSide(msg: FixMessage): Either[FixError, Side] =
    msg.require(Tags.Side).flatMap {
      case "1"   => Right(Side.Buy)
      case "2"   => Right(Side.Sell)
      case other => Left(FixError.InvalidValue(Tags.Side, other))
    }

  private def parseDecimal(msg: FixMessage, tag: Int): Either[FixError, BigDecimal] =
    msg.require(tag).flatMap(v => Try(BigDecimal(v)).toOption.toRight(FixError.InvalidValue(tag, v)))

  private def parseDate(msg: FixMessage, tag: Int): Either[FixError, LocalDate] =
    msg.require(tag).flatMap(v => Try(LocalDate.parse(v, FixDate)).toOption.toRight(FixError.InvalidValue(tag, v)))
