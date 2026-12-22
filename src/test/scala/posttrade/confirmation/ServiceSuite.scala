package posttrade.confirmation

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import posttrade.confirmation.app.ConfirmationService
import posttrade.confirmation.domain.*
import posttrade.confirmation.projection.ReadModel
import posttrade.confirmation.store.InMemoryEventStore

import java.time.{Instant, LocalDate}
import scala.concurrent.duration.*

class ServiceSuite extends CatsEffectSuite:

  private val t0 = Instant.parse("2026-12-15T14:30:00Z")

  private def details = TradeDetails(
    "US0378331005", Side.Buy, 1000, BigDecimal("189.25"), "USD",
    LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 16), "BRKAUS33", "FUND-A"
  )

  test("events are persisted with contiguous versions and replay to the right state") {
    val id = TradeId("T-1")
    for
      store <- InMemoryEventStore.create[IO]
      svc    = ConfirmationService[IO](store)
      _     <- svc.handle(Command.BookTrade(id, details, t0))
      _     <- svc.handle(Command.SendConfirmation(id, Channel.Fix, t0))
      _     <- svc.handle(Command.Affirm(id, "ref", t0))
      hist  <- svc.history(id)
      state <- svc.state(id)
    yield
      assertEquals(hist.map(_.version), Vector(1L, 2L, 3L))
      state match
        case s: State.Active => assertEquals(s.status, ConfirmationStatus.Affirmed)
        case State.Empty     => fail("expected an active trade")
  }

  test("stale expectedVersion is rejected by the store") {
    val id = TradeId("T-2")
    for
      store  <- InMemoryEventStore.create[IO]
      first  <- store.append(id, 0, List(Event.TradeBooked(id, details, t0)))
      second <- store.append(id, 0, List(Event.TradeBooked(id, details, t0)))
    yield
      assert(first.isRight)
      assert(second.isLeft)
  }

  test("racing commands on one trade: exactly one cancel wins, the rest are rejected") {
    val id = TradeId("T-3")
    for
      store   <- InMemoryEventStore.create[IO]
      svc      = ConfirmationService[IO](store)
      _       <- svc.handle(Command.BookTrade(id, details, t0))
      results <- (1 to 20).toList.parTraverse(i => svc.handle(Command.Cancel(id, s"cancel-$i", t0)))
      hist    <- svc.history(id)
    yield
      assertEquals(results.count(_.isRight), 1)
      assertEquals(hist.size, 2)
  }

  test("read model follows the live event stream") {
    val id = TradeId("T-4")
    for
      store <- InMemoryEventStore.create[IO]
      svc    = ConfirmationService[IO](store)
      model <- IO.ref(ReadModel.empty)
      fiber <- ReadModel.project(store.subscribe, model).compile.drain.start
      _     <- IO.sleep(50.millis) // let the subscription start
      _     <- svc.handle(Command.BookTrade(id, details, t0))
      _     <- svc.handle(Command.SendConfirmation(id, Channel.Fix, t0))
      _     <- svc.handle(Command.Dispute(id, DisputeReason.MismatchedAccount, "wrong account", t0))
      row   <- model.get.map(_.row(id)).iterateUntil(_.exists(_.status == ConfirmationStatus.Disputed)).timeout(2.seconds)
      _     <- fiber.cancel
      sum   <- model.get.map(_.summary(LocalDate.of(2026, 12, 15)))
    yield
      assertEquals(row.map(_.disputeReason), Some(Some(DisputeReason.MismatchedAccount)))
      assertEquals(sum.disputed.map(_.tradeId), List("T-4"))
  }
