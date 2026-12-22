package posttrade.confirmation.store

import cats.effect.{Concurrent, Ref}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import fs2.Stream
import fs2.concurrent.Topic
import posttrade.confirmation.domain.{Event, TradeId}

/** An event as persisted: the stream it belongs to and its 1-based position in that stream. */
final case class StoredEvent(streamId: TradeId, version: Long, event: Event)

final case class VersionConflict(streamId: TradeId, expected: Long, actual: Long)

/** Append-only event store with optimistic concurrency control.
  *
  * `append` succeeds only if the stream is still at `expectedVersion`, which is how two concurrent commands against the
  * same trade (e.g. an affirmation from FIX and a cancel from the UI) are serialised without a lock.
  */
trait EventStore[F[_]]:
  def load(streamId: TradeId): F[Vector[StoredEvent]]
  def append(streamId: TradeId, expectedVersion: Long, events: List[Event]): F[Either[VersionConflict, Vector[StoredEvent]]]

  /** Every event appended after subscription, across all streams. Feeds projections. */
  def subscribe: Stream[F, StoredEvent]

object InMemoryEventStore:

  def create[F[_]: Concurrent]: F[EventStore[F]] =
    for
      streams <- Ref.of[F, Map[TradeId, Vector[StoredEvent]]](Map.empty)
      topic   <- Topic[F, StoredEvent]
      // serialises append + publish so subscribers always see a stream's events in version order
      writeLock <- Semaphore[F](1)
    yield new EventStore[F]:

      def load(streamId: TradeId): F[Vector[StoredEvent]] =
        streams.get.map(_.getOrElse(streamId, Vector.empty))

      def append(
          streamId: TradeId,
          expectedVersion: Long,
          events: List[Event]
      ): F[Either[VersionConflict, Vector[StoredEvent]]] =
        writeLock.permit.surround(appendAndPublish(streamId, expectedVersion, events))

      private def appendAndPublish(
          streamId: TradeId,
          expectedVersion: Long,
          events: List[Event]
      ): F[Either[VersionConflict, Vector[StoredEvent]]] =
        streams
          .modify[Either[VersionConflict, Vector[StoredEvent]]] { all =>
            val current = all.getOrElse(streamId, Vector.empty)
            val actual  = current.size.toLong
            if actual != expectedVersion then (all, Left(VersionConflict(streamId, expectedVersion, actual)))
            else
              val stored = events.zipWithIndex.map { case (e, i) => StoredEvent(streamId, actual + i + 1, e) }.toVector
              (all.updated(streamId, current ++ stored), Right(stored))
          }
          .flatTap {
            case Right(stored) => stored.traverse_(topic.publish1)
            case Left(_)       => Concurrent[F].unit
          }

      def subscribe: Stream[F, StoredEvent] = topic.subscribe(maxQueued = 1024)
