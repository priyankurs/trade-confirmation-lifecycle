package posttrade.confirmation.store

import cats.effect.Async
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.sqlstate
import fs2.Stream
import fs2.concurrent.Topic
import io.circe.parser.decode
import io.circe.syntax.*
import posttrade.confirmation.domain.{Event, TradeId}

/** Postgres-backed event store (see `src/main/resources/schema.sql`).
  *
  * Optimistic concurrency comes from the `(stream_id, version)` primary key: two writers that read the same version both
  * try to insert `version + 1`, and the loser gets a unique-violation, which is mapped to [[VersionConflict]].
  *
  * Live subscription uses an in-process topic, which is fine for a single instance. With several instances you would
  * tail the table, use LISTEN/NOTIFY, or publish to Kafka through an outbox.
  */
final class PostgresEventStore[F[_]: Async] private (xa: Transactor[F], topic: Topic[F, StoredEvent])
    extends EventStore[F]:

  def load(streamId: TradeId): F[Vector[StoredEvent]] =
    sql"""SELECT version, payload::text
          FROM events
          WHERE stream_id = ${streamId.value}
          ORDER BY version"""
      .query[(Long, String)]
      .to[Vector]
      .transact(xa)
      .flatMap(_.traverse { case (version, payload) =>
        Async[F].fromEither(decode[Event](payload)).map(StoredEvent(streamId, version, _))
      })

  def append(
      streamId: TradeId,
      expectedVersion: Long,
      events: List[Event]
  ): F[Either[VersionConflict, Vector[StoredEvent]]] =
    val stored = events.zipWithIndex.map { case (e, i) => StoredEvent(streamId, expectedVersion + i + 1, e) }.toVector
    val rows   = stored.toList.map(s => (s.streamId.value, s.version, s.event.productPrefix, s.event.asJson.noSpaces))

    val insert = Update[(String, Long, String, String)](
      "INSERT INTO events (stream_id, version, event_type, payload) VALUES (?, ?, ?, ?::jsonb)"
    ).updateMany(rows)

    insert
      .transact(xa)
      .attemptSomeSqlState { case sqlstate.class23.UNIQUE_VIOLATION =>
        VersionConflict(streamId, expectedVersion, -1L) // actual version unknown without another read
      }
      .flatTap {
        case Right(_) => stored.traverse_(topic.publish1)
        case Left(_)  => Async[F].unit
      }
      .map(_.as(stored))

  def subscribe: Stream[F, StoredEvent] = topic.subscribe(maxQueued = 1024)

object PostgresEventStore:
  def create[F[_]: Async](xa: Transactor[F]): F[EventStore[F]] =
    Topic[F, StoredEvent].map(topic => new PostgresEventStore[F](xa, topic))
