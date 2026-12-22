package posttrade.confirmation.app

import cats.Monad
import cats.syntax.all.*
import posttrade.confirmation.domain.*
import posttrade.confirmation.store.{EventStore, StoredEvent}

/** Command side: load → replay → decide → append, retrying on optimistic-concurrency conflicts. */
final class ConfirmationService[F[_]: Monad](store: EventStore[F], maxRetries: Int = 3):

  def handle(command: Command): F[Either[Rejection, List[Event]]] =
    attempt(command, maxRetries)

  def state(tradeId: TradeId): F[State] =
    store.load(tradeId).map(stored => TradeConfirmation.replay(stored.map(_.event)))

  def history(tradeId: TradeId): F[Vector[StoredEvent]] =
    store.load(tradeId)

  private def attempt(command: Command, retriesLeft: Int): F[Either[Rejection, List[Event]]] =
    store.load(command.tradeId).flatMap { stored =>
      val current = TradeConfirmation.replay(stored.map(_.event))
      TradeConfirmation.decide(command, current) match
        case Left(rejection) => rejection.asLeft[List[Event]].pure[F]
        case Right(Nil)      => List.empty[Event].asRight[Rejection].pure[F]
        case Right(events) =>
          store.append(command.tradeId, stored.size.toLong, events).flatMap {
            case Right(_)                   => events.asRight[Rejection].pure[F]
            case Left(_) if retriesLeft > 0 => attempt(command, retriesLeft - 1)
            case Left(_) =>
              (Rejection.ConcurrentModification(command.tradeId): Rejection).asLeft[List[Event]].pure[F]
          }
    }
