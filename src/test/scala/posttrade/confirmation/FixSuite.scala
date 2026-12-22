package posttrade.confirmation

import munit.FunSuite
import posttrade.confirmation.domain.*
import posttrade.confirmation.fix.*

import java.nio.file.{Files, Paths}
import java.time.{Instant, LocalDate}

class FixSuite extends FunSuite:

  private val at = Instant.parse("2026-12-15T14:32:05Z")

  private def example(name: String): String = Files.readString(Paths.get("examples", name))

  test("validates BodyLength and CheckSum against the reference logon message") {
    // the commonly cited FIX 4.2 logon example: 9=65, 10=062
    val logon = "8=FIX.4.2|9=65|35=A|49=SERVER|56=CLIENT|34=177|52=20090107-18:15:16|98=0|108=30|10=062|"
    assert(FixCodec.parse(logon).isRight)
  }

  test("rejects a bad checksum") {
    val logon = "8=FIX.4.2|9=65|35=A|49=SERVER|56=CLIENT|34=177|52=20090107-18:15:16|98=0|108=30|10=063|"
    assertEquals(FixCodec.parse(logon), Left(FixError.BadChecksum("063", "062")))
  }

  test("rejects a wrong body length") {
    val logon = "8=FIX.4.2|9=64|35=A|49=SERVER|56=CLIENT|34=177|52=20090107-18:15:16|98=0|108=30|10=062|"
    assert(FixCodec.parse(logon).left.exists(_.isInstanceOf[FixError.BadBodyLength]))
  }

  test("rejects messages with a broken header") {
    assert(FixCodec.parse("35=A|8=FIX.4.4|9=5|10=000|").isLeft)
    assert(FixCodec.parse("8=FIX.4.4|9=5|35=A|").isLeft)
    assert(FixCodec.parse("garbage").isLeft)
  }

  test("encode and parse round-trip") {
    val raw = FixCodec.encode("FIX.4.4", List(35 -> "0", 49 -> "A", 56 -> "B", 34 -> "1"))
    val msg = FixCodec.parse(raw)
    assertEquals(msg.map(_.get(49)), Right(Some("A")))
  }

  test("ExecutionReport (35=8, 150=F) becomes BookTrade") {
    val cmd = FixCodec.parse(example("execution-report.fix")).flatMap(FixTranslator.toCommand(_, at))
    cmd match
      case Right(Command.BookTrade(id, d, _)) =>
        assertEquals(id, TradeId("EXEC-20261215-0001"))
        assertEquals(d.isin, "US0378331005")
        assertEquals(d.side, Side.Buy)
        assertEquals(d.quantity, BigDecimal(1000))
        assertEquals(d.price, BigDecimal("189.25"))
        assertEquals(d.settlementDate, LocalDate.of(2026, 12, 16))
        assertEquals(d.counterparty, "BRKAUS33")
      case other => fail(s"unexpected $other")
  }

  test("ConfirmationAck 940=2 / 774=2 becomes a dispute for missing SSIs") {
    val cmd = FixCodec.parse(example("confirmation-ack-rejected.fix")).flatMap(FixTranslator.toCommand(_, at))
    cmd match
      case Right(Command.Dispute(_, reason, comment, _)) =>
        assertEquals(reason, DisputeReason.MissingSettlementInstructions)
        assert(comment.contains("No SSI"))
      case other => fail(s"unexpected $other")
  }

  test("ConfirmationAck 940=3 becomes an affirmation") {
    val cmd = FixCodec.parse(example("confirmation-ack-affirmed.fix")).flatMap(FixTranslator.toCommand(_, at))
    assertEquals(cmd, Right(Command.Affirm(TradeId("EXEC-20261215-0001"), "BRKAUS33:217", at)))
  }

  test("non-trade ExecutionReports are not booked") {
    val ack = FixCodec.encode(
      "FIX.4.4",
      List(35 -> "8", 49 -> "BRK", 56 -> "US", 34 -> "2", 17 -> "E1", 150 -> "0") // 150=0 New
    )
    assert(FixCodec.parse(ack).flatMap(FixTranslator.toCommand(_, at)).left.exists(_.isInstanceOf[FixError.Unsupported]))
  }

  test("outbound Confirmation (35=AK) is valid FIX and becomes Replace after an amendment") {
    val details = TradeDetails(
      "US0378331005", Side.Buy, 1000, BigDecimal("189.25"), "USD",
      LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 16), "BRKAUS33", "FUND-A"
    )
    // `new` keeps the precise case type; an enum case's apply and copy both widen it to State
    val v1 = new State.Active(TradeId("T-1"), details, ConfirmationStatus.ConfirmationSent, 1, None)
    val v2 = new State.Active(v1.tradeId, v1.details, v1.status, 2, v1.lastDispute)

    val first  = FixCodec.parse(FixTranslator.confirmation(v1, "BUYSIDE", "BRKAUS33", 10, at))
    val second = FixCodec.parse(FixTranslator.confirmation(v2, "BUYSIDE", "BRKAUS33", 11, at))

    assertEquals(first.map(_.msgType), Right("AK"))
    assertEquals(first.map(_.get(Tags.ConfirmTransType)), Right(Some("0")))
    assertEquals(second.map(_.get(Tags.ConfirmTransType)), Right(Some("1")))
    assertEquals(first.map(_.get(Tags.GrossTradeAmt)), Right(Some("189250.00")))
  }
