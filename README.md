# Trade Confirmation Lifecycle Service

[![CI](https://github.com/priyankurs/trade-confirmation-lifecycle/actions/workflows/ci.yml/badge.svg)](https://github.com/priyankurs/trade-confirmation-lifecycle/actions/workflows/ci.yml)

An **event-sourced, CQRS** service that runs a trade through the post-trade confirmation workflow: booking from a
FIX execution, confirming to the counterparty, handling affirmations and disputes, amending, and cancelling. Every
change goes on an append-only audit trail.

Built with Scala 3, Cats Effect, FS2, http4s, circe and doobie (Postgres).

## What it demonstrates

| Area | How |
|---|---|
| Confirmation workflow | `Booked → ConfirmationSent → Affirmed`, with `Disputed → amend → re-confirm` and cancel / correct after affirmation |
| Event sourcing | The aggregate is a pure **decider** (`decide: (Command, State) => Either[Rejection, List[Event]]`, `evolve: (State, Event) => State`). State is never stored, only rebuilt from events |
| Optimistic concurrency | `append(streamId, expectedVersion, events)`. On Postgres this is enforced by the `(stream_id, version)` primary key. Conflicting commands are retried against fresh state |
| CQRS | A separate read model (ops blotter and affirmation queue) is projected from the live event stream and can be rebuilt at any time |
| FIX 4.4 | Hand-written tag=value codec with BodyLength(9) and CheckSum(10) validation. `35=8` ExecutionReport → book; `35=AU` ConfirmationAck → affirm / dispute; outbound `35=AK` Confirmation as New or Replace |
| Audit | Events are immutable. A database trigger blocks `UPDATE` and `DELETE` on the events table |
| Testing | Given / when / then decider tests with no mocks, FIX codec tests (including the standard logon checksum example), and a race test showing exactly one of 20 concurrent cancels wins |

## Architecture

```mermaid
flowchart LR
    FIX[Broker FIX session<br/>35=8 / 35=AU] -->|POST /fix| API
    UI[Ops UI / upstream] -->|REST| API
    API[http4s Routes] --> SVC[ConfirmationService<br/>load → decide → append]
    SVC --> AGG[TradeConfirmation<br/>pure decider]
    SVC --> ES[(EventStore<br/>in-memory or Postgres)]
    ES -->|subscribe| PROJ[ReadModel projection]
    PROJ --> API
    API -->|GET confirmation.fix| AK[35=AK Confirmation]
```

### Lifecycle

```mermaid
stateDiagram-v2
    [*] --> Booked: BookTrade (FIX 35=8)
    Booked --> ConfirmationSent: SendConfirmation (35=AK, 666=0)
    ConfirmationSent --> Affirmed: Affirm (35=AU, 940=3)
    ConfirmationSent --> Disputed: Dispute (35=AU, 940=2)
    Disputed --> Booked: Amend
    ConfirmationSent --> Booked: Amend
    Booked --> Booked: Amend
    Booked --> ConfirmationSent: re-send (666=1 Replace)
    Booked --> Cancelled
    ConfirmationSent --> Cancelled
    Disputed --> Cancelled
    Affirmed --> Cancelled: cancel / correct
```

Business rules enforced in the decider:

- Any amendment sends the trade back to `Booked`. The corrected economics have to be confirmed again, and the next
  confirmation goes out as a FIX Replace.
- An affirmed trade can't be amended. It's cancelled and re-booked, which is how cancel / correct works in practice.
- A duplicate affirmation (for example a FIX resend) is a no-op, not an error.
- Economics are validated on booking and on every amendment: positive quantity and price, settlement date not before
  trade date, ISO currency.

## Running it

```bash
sbt test
sbt run                     # in-memory event store on :8080
./examples/demo.sh          # in another terminal: one trade through dispute, amend and affirmation
```

With Postgres:

```bash
docker compose up -d        # applies src/main/resources/schema.sql
EVENT_STORE=postgres sbt run
```

### API

| Method | Path | Purpose |
|---|---|---|
| POST | `/trades` | Book a trade |
| POST | `/trades/{id}/confirmations` | Send the confirmation |
| POST | `/trades/{id}/affirm` | Counterparty affirmed |
| POST | `/trades/{id}/dispute` | Counterparty rejected |
| POST | `/trades/{id}/amend` | Correct quantity, price, settlement date or account |
| POST | `/trades/{id}/cancel` | Cancel |
| GET | `/trades/{id}` | Current row from the read model |
| GET | `/trades/{id}/events` | Full event history |
| GET | `/trades/{id}/confirmation.fix` | Outbound `35=AK` for the current state |
| GET | `/dashboard` | Counts by status, affirmation queue, open disputes |
| POST | `/fix` | Ingest a raw FIX message (`\|` or SOH delimited) |

Rejections map to HTTP status: unknown trade → 404, concurrent modification → 409, invalid transition or economics → 422.

### Example: FIX in

`examples/execution-report.fix` (shown with `|` for SOH):

```
8=FIX.4.4|9=254|35=8|49=BRKAUS33|56=BUYSIDE|34=215|52=20261215-14:32:05.120|37=ORD-77812|
17=EXEC-20261215-0001|150=F|39=2|1=FUND-A|55=AAPL|48=US0378331005|22=4|54=1|38=1000|32=1000|
31=189.25|151=0|14=1000|6=189.25|15=USD|75=20261215|64=20261216|60=20261215-14:32:05.118|10=065|
```

becomes `BookTrade(EXEC-20261215-0001, Buy 1000 US0378331005 @ 189.25 USD, settle 2026-12-16, cpty BRKAUS33)`.

## Project layout

```
src/main/scala/posttrade/confirmation/
  domain/       Model (opaque TradeId, enums, TradeDetails, Amendment), Protocol (Command / Event / Rejection),
                TradeConfirmation (decider)
  store/        EventStore algebra, in-memory implementation (Ref + Topic), Postgres implementation (doobie)
  app/          ConfirmationService: load → replay → decide → append with retry
  projection/   ReadModel and dashboard
  fix/          FixCodec (framing, checksum), FixTranslator (35=8, 35=AU → commands, state → 35=AK)
  http/         http4s routes and DTOs
src/main/resources/schema.sql   events table, immutability trigger
examples/                       FIX messages and a curl walkthrough
```

## Scope

The FIX layer covers the application messages in this workflow, not a session layer. Logon, heartbeats, sequence
number recovery and resend requests belong in a FIX engine such as QuickFIX/J, which would sit in front of `/fix`.

## Possible extensions

- Transactional outbox → Kafka (fs2-kafka) for downstream settlement and regulatory reporting
- Snapshots for long-lived streams
- Catch-up subscription from `global_seq` so projections can be rebuilt from Postgres after a restart
- Affirmation SLA alerts (for example unaffirmed trades at the T+0 cut-off on US T+1 flow)
