package posttrade.confirmation

import munit.FunSuite
import posttrade.confirmation.domain.*
import posttrade.confirmation.domain.Command.*
import posttrade.confirmation.domain.Event.*

import java.time.{Instant, LocalDate}

/** Given / when / then tests for the decider: given past events, when a command arrives, then expect events or a
  * rejection. No effects, no mocks.
  */
class TradeConfirmationSuite extends FunSuite:

  private val id = TradeId("T-1")
  private val t0 = Instant.parse("2026-12-15T14:30:00Z")

  private val details = TradeDetails(
    isin = "US0378331005",
    side = Side.Buy,
    quantity = 1000,
    price = BigDecimal("189.25"),
    currency = "USD",
    tradeDate = LocalDate.of(2026, 12, 15),
    settlementDate = LocalDate.of(2026, 12, 16),
    counterparty = "BRKAUS33",
    account = "FUND-A"
  )

  private val booked   = TradeBooked(id, details, t0)
  private val sent     = ConfirmationSent(id, Channel.Fix, 1, t0)
  private val disputed = TradeDisputed(id, DisputeReason.MissingSettlementInstructions, "no SSI", t0)
  private val affirmed = TradeAffirmed(id, "BRKAUS33:217", t0)

  private def decideAfter(events: Event*)(command: Command): Either[Rejection, List[Event]] =
    TradeConfirmation.decide(command, TradeConfirmation.replay(events))

  private def statusAfter(events: Event*): ConfirmationStatus =
    TradeConfirmation.replay(events) match
      case s: State.Active => s.status
      case State.Empty     => fail("expected an active trade")

  test("booking a new trade emits TradeBooked") {
    assertEquals(decideAfter()(BookTrade(id, details, t0)), Right(List(booked)))
  }

  test("booking rejects invalid economics") {
    val bad = details.copy(settlementDate = LocalDate.of(2026, 12, 14))
    assert(decideAfter()(BookTrade(id, bad, t0)).left.exists(_.isInstanceOf[Rejection.InvalidDetails]))
  }

  test("booking the same trade twice is rejected") {
    assertEquals(decideAfter(booked)(BookTrade(id, details, t0)), Left(Rejection.TradeAlreadyExists(id)))
  }

  test("commands against an unknown trade are rejected") {
    assertEquals(decideAfter()(Affirm(id, "x", t0)), Left(Rejection.TradeNotFound(id)))
  }

  test("happy path: booked -> sent -> affirmed") {
    assertEquals(decideAfter(booked)(SendConfirmation(id, Channel.Fix, t0)), Right(List(sent)))
    assertEquals(decideAfter(booked, sent)(Affirm(id, "BRKAUS33:217", t0)), Right(List(affirmed)))
    assertEquals(statusAfter(booked, sent, affirmed), ConfirmationStatus.Affirmed)
  }

  test("cannot affirm before the confirmation is sent") {
    assert(decideAfter(booked)(Affirm(id, "x", t0)).left.exists(_.isInstanceOf[Rejection.InvalidTransition]))
  }

  test("a duplicate affirmation is an idempotent no-op") {
    assertEquals(decideAfter(booked, sent, affirmed)(Affirm(id, "resend", t0)), Right(Nil))
  }

  test("dispute -> amend -> re-send bumps the confirmation version") {
    val amendment = Amendment(account = Some("FUND-A-CUSTODY-2"))
    val amended   = decideAfter(booked, sent, disputed)(Amend(id, amendment, t0))
    val expected  = TradeAmended(id, amendment, details.copy(account = "FUND-A-CUSTODY-2"), t0)
    assertEquals(amended, Right(List(expected)))
    assertEquals(statusAfter(booked, sent, disputed, expected), ConfirmationStatus.Booked)
    assertEquals(
      decideAfter(booked, sent, disputed, expected)(SendConfirmation(id, Channel.Fix, t0)),
      Right(List(ConfirmationSent(id, Channel.Fix, 2, t0)))
    )
  }

  test("an affirmed trade cannot be amended, only cancelled") {
    val amendment = Amendment(price = Some(BigDecimal("190.00")))
    assert(decideAfter(booked, sent, affirmed)(Amend(id, amendment, t0)).left.exists(_.isInstanceOf[Rejection.InvalidTransition]))
    assertEquals(
      decideAfter(booked, sent, affirmed)(Cancel(id, "wrong price", t0)),
      Right(List(TradeCancelled(id, "wrong price", t0)))
    )
  }

  test("an empty amendment is rejected") {
    assert(decideAfter(booked)(Amend(id, Amendment(), t0)).left.exists(_.isInstanceOf[Rejection.InvalidDetails]))
  }

  test("a cancelled trade rejects everything") {
    val cancelled = TradeCancelled(id, "dup", t0)
    List[Command](SendConfirmation(id, Channel.Fix, t0), Affirm(id, "x", t0), Cancel(id, "again", t0)).foreach { cmd =>
      assert(decideAfter(booked, cancelled)(cmd).isLeft, cmd.toString)
    }
  }
