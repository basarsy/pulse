# Pulse — Connected Vehicle & Fleet OTA Platform

[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://oracle.com/java/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.3-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![Spring Modulith](https://img.shields.io/badge/Spring-Modulith-6db33f.svg)](https://spring.io/projects/spring-modulith)
[![React](https://img.shields.io/badge/React-18-blue.svg)](https://react.dev/)
[![TypeScript](https://img.shields.io/badge/TypeScript-5-blue.svg)](https://www.typescriptlang.org/)
[![Vite](https://img.shields.io/badge/Vite-5-646CFF.svg)](https://vitejs.dev/)
[![Kafka](https://img.shields.io/badge/Apache%20Kafka-3.7-black.svg)](https://kafka.apache.org/)
[![Kubernetes](https://img.shields.io/badge/Kubernetes-K8s-326CE5.svg)](https://kubernetes.io/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue.svg)](https://www.postgresql.org/)
[![Redis](https://img.shields.io/badge/Redis-7-red.svg)](https://redis.io/)
[![Prometheus](https://img.shields.io/badge/Prometheus-Monitoring-e6522c.svg)](https://prometheus.io/)
[![Grafana](https://img.shields.io/badge/Grafana-Dashboard-orange.svg)](https://grafana.com/)
[![CI](https://github.com/basarsy/pulse/actions/workflows/ci.yml/badge.svg)](https://github.com/basarsy/pulse/actions/workflows/ci.yml)

**Pulse** is a connected vehicle and fleet OTA update platform (BMW-inspired). It combines **Remote Vehicle Services** (real-time vehicle status and remote commands over asynchronous channels), **Fleet OTA Update Management** (software releases, staged canary rollouts, and automatic pausing when too many updates fail), **Telemetry & Observability** (vehicle health ingestion, audit logging, circuit breakers, Prometheus/Grafana), and a **Fleet Dashboard** built with React & TypeScript.

![The Pulse fleet dashboard with the demo fleet: 30 vehicles online, a rollout in progress and live command results](docs/media/overview.png)

To try it locally, run `docker compose up --build` and sign in as `admin@pulse.demo` / `demo-admin` (see [Try the demo](#try-the-demo)).

---

## 🏗️ Architecture: a modular monolith

Pulse is a single deployable Spring Boot application (`pulse-monolith`) organised into **domain modules**. Module boundaries are enforced by [Spring Modulith](https://spring.io/projects/spring-modulith): `ModularityTests` fails the build on dependency cycles between modules or on access to another module's internal packages.

| Module | Responsibility |
|---|---|
| `auth` | Users, roles, JWT issuance/validation, HTTP security configuration |
| `vehicle` | Vehicle registry, ownership & access policy, connectivity (heartbeats) |
| `command` | Remote command lifecycle, idempotency & rate limiting, Kafka dispatch, WebSocket push |
| `ota` | Software versions, staged rollout campaigns, per-vehicle update tracking |
| `telemetry` | Telemetry ingestion and history |
| `simulator` | Optional vehicle simulator (heartbeats, command/OTA execution, telemetry) |
| `common`, `domain`, `messaging`, `config` | Shared kernel: audit log, error handling, domain enums, Kafka topics & event payloads |
| `websocket` | STOMP broker, subscription authorisation, live updates shared between pods over Redis pub/sub |

Each module owns its Kafka producers/consumers and WebSocket notifications. Where a dependency would point "backwards", modules communicate through Spring application events. For example, `vehicle` publishes `VehicleReconnectedEvent` and `command` flushes queued commands in response.

```mermaid
flowchart LR
    subgraph App["pulse-monolith (Spring Boot, 2 replicas in k8s)"]
        AUTH[auth]
        VEH[vehicle]
        CMD[command]
        OTA[ota]
        TEL[telemetry]
        SIM[simulator]
        WS[websocket]
        SK["shared kernel<br/>common · domain · messaging"]
    end

    CMD --> VEH
    OTA --> VEH
    TEL --> VEH
    SIM --> VEH
    VEH --> AUTH
    CMD --> AUTH
    OTA --> AUTH
    VEH -. VehicleReconnectedEvent .-> CMD
    CMD --> WS
    OTA --> WS
    WS --> AUTH
    WS --> VEH

    DASH[React dashboard] -->|/api, /ws-pulse| App
    App --> PG[(PostgreSQL 16)]
    App <-->|rate limits · live updates between pods| RD[(Redis 7)]
    App <-->|commands · OTA · heartbeats · telemetry| KF[(Kafka)]
    PROM[Prometheus / Grafana] -->|/actuator/prometheus| App
```

`mvn verify` also generates PlantUML diagrams of the actual module graph in `pulse-monolith/target/spring-modulith-docs`.

> An earlier iteration split the system into microservices (vehicle-registry, command, OTA, gateway). It was removed in favour of this modular monolith: the services duplicated most of the monolith's code and were never deployable end-to-end. The enforced module boundaries keep the option open to extract a service later.

---

## 🧭 Design decisions

Each decision below lists the problem, what Pulse does, what was ruled out, and the test that proves it. Design docs for every change since the command lifecycle work (PR #4) are in [`docs/superpowers/specs/`](docs/superpowers/specs/).

Most of them show up on the path of a single remote command. In Kubernetes, the request, the Kafka result and the browser's WebSocket can each land on a different pod:

```mermaid
sequenceDiagram
    autonumber
    participant B as Browser
    participant A as Pod handling the request
    participant DB as PostgreSQL
    participant K as Kafka
    participant V as Vehicle
    participant C as Pod consuming the result
    participant R as Redis
    participant S as Pod holding the browser's WebSocket
    B->>A: POST /api/v1/vehicles/{id}/commands
    A->>DB: one transaction: command row + outbox row (online vehicle, offline ones wait in PENDING)
    A-->>B: 202 Accepted
    A->>K: after commit: vehicle.commands (retried until delivered or expired)
    K->>V: command
    V->>K: vehicle.command-results
    K->>C: result (retried with backoff, then to the dead-letter topic)
    C->>DB: forward-only status change
    C->>R: after commit: live update, queued for a background sender
    R->>S: live update
    S->>B: STOMP /topic/vehicles/{id}/commands
```

### 1. Kafka sends go through a transactional outbox

- **Problem:** a command is saved in Postgres and sent to Kafka. Sending inside the transaction can send a command whose transaction then rolls back. Sending after the commit loses the command if Kafka is down at that moment.
- **Decision:**
  - The service publishes an event inside its transaction. Spring Modulith stores it in the `event_publication` table in that same transaction, and a listener sends it to Kafka only after the commit.
  - A scheduled job resubmits failed publications every 10 seconds, except while the Kafka circuit breaker is open, and purges completed ones after 7 days. Delivery is therefore at least once.
  - Sends run on 4 threads of their own and hold no database connection while they wait for Kafka. Before, each ran on a new thread inside a transaction, so starting a rollout while Kafka hung took all 10 connections and the API stopped answering.
  - Only failed publications are resubmitted, since others may still be waiting for a thread. One that nobody finished within 5 minutes, because its pod stopped, counts as failed too.
  - A command carries `expiresAt`, 60 seconds after it was sent, when it times out for the user. The relay doesn't send it after that, and the vehicle must not execute it: a message can wait in Kafka, so checking on the server isn't enough. The vehicle must also ignore a command id it has already executed, since a send that seemed to fail can still have arrived. The simulator follows both rules.
  - Before every attempt, a `LOCK` is checked for a newer `UNLOCK` sent to the same vehicle, and the other way round. If there is one, the older command is cancelled ("Replaced by a newer UNLOCK command") instead of arriving last and undoing it. Instructions of an aborted rollout aren't sent either.
  - The Kafka client gives up on a send after 9 seconds. By default it keeps trying in the background for 2 minutes, after the producer has counted the send as failed.
  - Incoming messages are retried with exponential backoff. Malformed ones go straight to `<topic>.DLT`, so no message is dropped silently.
- **Why not Kafka transactions:** they make Kafka writes atomic with each other, not with the Postgres write.
- **Proof:**
  - [`KafkaRoundTripTest`](pulse-monolith/src/test/java/com/pulse/connected/KafkaRoundTripTest.java) drives commands and a two-stage rollout through Kafka and the vehicle simulator, then checks that the outbox drains.
  - [`ReplacedCommandTest`](pulse-monolith/src/test/java/com/pulse/connected/command/ReplacedCommandTest.java) checks which newer commands replace an older one.
  - [`KafkaErrorHandlingTest`](pulse-monolith/src/test/java/com/pulse/connected/KafkaErrorHandlingTest.java) checks that malformed results land in the dead-letter topic.
  - [`SlowKafkaTest`](pulse-monolith/src/test/java/com/pulse/connected/messaging/SlowKafkaTest.java) blocks 30 sends at once: no database connection is held, and each message is sent once. Messages left behind by a stopped pod are sent.
  - [`CommandKafkaRelayTest`](pulse-monolith/src/test/java/com/pulse/connected/command/CommandKafkaRelayTest.java) and [`VehicleSimulatorRunnerTest`](pulse-monolith/src/test/java/com/pulse/connected/simulator/VehicleSimulatorRunnerTest.java): an expired command is neither sent nor executed, and one delivered twice is executed once.

### 2. The database enforces idempotency keys

- **Problem:** keys were checked in Redis, with a unique constraint in Postgres behind them. The two stores disagreed:
  - Two identical requests racing each other both missed in Redis, and the loser hit the constraint with a `500`.
  - After 24 hours Redis forgot the key but the constraint didn't, so a retry also got a `500`.
  - Retries used up the rate limit, and the same key with a different command type silently returned the earlier command.
- **Decision:**
  - A unique constraint on (issuer, idempotency key). The request that loses the race to insert reads the winner back and returns it, so a retry gets the original command instead of an error.
  - Keys never expire. Reusing a key for another vehicle or another command type returns a `409`.
  - Redis now does only rate limiting. A retry of a known key returns before the rate limit is checked, so it isn't counted; only the loser of a simultaneous race uses a slot.
  - The rate limit fails open: while Redis is unreachable it is skipped and counted (`pulse.commands.ratelimit.skipped`), so an outage never blocks remote commands. A circuit breaker stops calling Redis after the first few failures, so later commands don't wait out the Redis timeout (one trial call every 30s checks whether Redis is back).
- **Ruled out:**
  - `INSERT … ON CONFLICT`: it bypasses the JPA entity.
  - A Postgres advisory lock: an extra round trip on every command that has a key.
  - Keeping Redis with a reservation step: two stores that can disagree.
- **Proof:**
  - [`IdempotencyRaceTest`](pulse-monolith/src/test/java/com/pulse/connected/IdempotencyRaceTest.java) fires 8 identical requests at once against real Postgres. One command is created, and all 8 responses carry its id.
  - [`LiveUpdatesAcrossInstancesTest`](pulse-monolith/src/test/java/com/pulse/connected/LiveUpdatesAcrossInstancesTest.java) starts an instance whose Redis is unreachable: 6 commands are all accepted with `202`, every skip is counted, and the breaker is open.

### 3. Rollout progress is handled one event at a time per campaign

- **Problem:** progress events were handled on one thread, which doesn't scale with the fleet. With more threads, the last updates of a stage race each other: each transaction misses the others' updates, so the stage never advances, or two of them both start the next stage.
- **Decision:**
  - Progress events are consumed on 3 threads, one per partition.
  - Each event locks its campaign row (`SELECT … FOR UPDATE`) before reading the update. Events for one campaign run one after another, while different campaigns still run in parallel.
  - Each event costs a fixed number of queries: one count grouped by stage and status, instead of loading every update.
  - Status changes only move forward, so a late or duplicate event can't undo a finished update.
- **Ruled out:**
  - Optimistic retry on every event: constant retries under load, and events could use up their retries and end in the dead-letter topic.
  - Keying Kafka messages by campaign: vehicles would need to know their campaign, and one big rollout would be pinned to one thread.
- **Proof:** [`RolloutConcurrencyTest`](pulse-monolith/src/test/java/com/pulse/connected/ota/RolloutConcurrencyTest.java) fires the last 5 events of a stage in parallel against real Postgres. The stage advances exactly once, and stage 2 gets exactly 5 vehicles.

### 4. Each scheduled job runs once across replicas

- **Problem:** with 2 replicas, every `@Scheduled` job would run twice, and two outbox resubmission runs would send duplicate Kafka messages. That is why the app ran as a single replica until this change.
- **Decision:** [ShedLock](https://github.com/lukas-krecan/ShedLock), with the locks in Postgres and the database's clock. Each of the eight jobs takes its lock row first, and a replica that finds the row taken skips that run.
- **Ruled out:**
  - Hand-written advisory locks: custom code instead of a well-known library.
  - Electing one leader instance: heavy for eight small jobs, and a stuck leader stops all of them.
- **Proof:**
  - [`SchedulerLockTest`](pulse-monolith/src/test/java/com/pulse/connected/SchedulerLockTest.java) shows that a second run at the same time is skipped while the first holds the lock.
  - [`ScheduledJobLockCoverageTest`](pulse-monolith/src/test/java/com/pulse/connected/ScheduledJobLockCoverageTest.java) fails the build if a new `@Scheduled` method has no lock.

### 5. Live updates reach every pod, and only after the commit

- **Problem:** four separate bugs.
  - Each pod's STOMP broker is in memory, so an update reached only the browsers connected to the pod that handled the Kafka event.
  - Spring sends to each browser through a thread pool, so even on a single pod two updates could arrive swapped. A command could then show `SENT` after it was already `ACKNOWLEDGED`.
  - Updates were sent inside the database transaction, so if it rolled back, a browser had already seen a state that was never saved.
  - A quiet connection carried nothing, so nginx closed it after 60 seconds. The dashboard reconnected but didn't load what it had missed, so a command could show `SENT` until the page was reloaded.
- **Decision:**
  - Every pod publishes its updates to a Redis channel, and delivers the other pods' updates to its own browsers one at a time.
  - Sending to Redis happens on a background thread with a bounded queue. If Redis is down or slow, updates for other pods are dropped and counted in `pulse.live.updates.forward.failed`, and the code that publishes them never waits for Redis.
  - Updates published inside a transaction are held until it commits, then sent in publish order; if it rolls back, nothing is sent. A failed send is logged and the rest still go.
  - The broker is set to preserve publish order. Order holds within one transaction and one thread. Two transactions that commit a few milliseconds apart on different threads (for example two vehicles reporting progress for one campaign) or on different pods can reach a browser in either order. Versions on every update ([design decision 6](#6-live-updates-carry-the-version-of-the-state-they-show)) let the dashboard drop the stale one.
  - The app starts even when Redis is down, and subscribes once Redis is back.
  - The server sends a heartbeat every 10 seconds, on its own thread. It asks for none back: browsers slow timers in hidden tabs to about one a minute, so the server would drop those tabs.
  - Each time the connection comes up, pages with live updates reload what they show. Notifications for events missed meanwhile are not shown.
- **Ruled out:**
  - A STOMP relay to RabbitMQ: a new broker for one feature.
  - A Kafka topic that every instance reads: a consumer group per instance, and stale groups to clean up.
- **Proof:** [`LiveUpdatesAcrossInstancesTest`](pulse-monolith/src/test/java/com/pulse/connected/LiveUpdatesAcrossInstancesTest.java) starts a second real app instance and checks four things:
  - an update published on one instance reaches clients on both, once each;
  - 100 updates arrive on the other instance in order;
  - 5000 updates on a single instance arrive in order;
  - an instance starts without Redis.

  [`LiveUpdatesWebSocketTest`](pulse-monolith/src/test/java/com/pulse/connected/LiveUpdatesWebSocketTest.java) shows with a real STOMP client that an update published in a transaction that rolls back never reaches the browser, and that a quiet connection gets heartbeats. [`RolloutDetailPage.test.tsx`](pulse-dashboard/src/pages/RolloutDetailPage.test.tsx) shows that a rollout that changed while the connection was down is current after a reconnect.

### 6. Live updates carry the version of the state they show

- **Problem:** two updates committed a few milliseconds apart, on different threads or pods, can reach a browser in either order (decision 5), and the dashboard showed whichever arrived last. A command could show `SENT` after `ACKNOWLEDGED` (the first is sent from the request thread, the second from the Kafka listener that handles the vehicle's reply), or a rollout could show a stage it had already left (its updates are triggered by different vehicles' events, on different threads). A page load races updates the same way: a load that read the database before a commit can resolve after that commit's update.
- **Decision:**
  - Every command, vehicle OTA update and rollout carries `version`, in live updates and REST responses alike: its row's JPA `@Version`. Apart from the demo seeder at startup, each writer to these rows either holds the rollout's row lock (rollouts, and their vehicles' updates) or is checked by optimistic locking (commands), so the version grows in commit order, on any pod. Vehicle OTA updates got a `version` column for this.
  - Hibernate raises the version when it writes the row, which used to happen after the update was built. Paths that publish a command or a vehicle's OTA update now save with `saveAndFlush` first, so the update carries the version its transaction commits.
  - A rollout's update also shows its stages and vehicle counts, which live in other tables and leave the rollout row untouched. Its version is raised explicitly before every rollout update and on every vehicle progress event it applies: pending changes are flushed, an `UPDATE … SET version = version + 1` runs on the row the transaction already holds, and the entity is refreshed. Not `PESSIMISTIC_FORCE_INCREMENT`: Hibernate applies that once per transaction, so a second update in the same transaction could repeat a version.
  - On the pages that receive live updates, the dashboard ignores an update or a page load that has a lower version than the item it shows ([`utils/versions.ts`](pulse-dashboard/src/utils/versions.ts)).
- **Ruled out:**
  - A number from a Postgres sequence or Redis taken when publishing: it is taken before the commit, so two transactions can take numbers in the opposite order to their commits.
  - Timestamps: clocks differ between pods, and two updates can share a millisecond.
- **Proof:** [`LiveUpdateVersionsTest`](pulse-monolith/src/test/java/com/pulse/connected/LiveUpdateVersionsTest.java) runs a command, a vehicle's OTA update and a two-stage rollout to the end over a real STOMP connection. For each, the versions are distinct, a higher version never shows an earlier state, and the highest equals what the REST API returns afterwards. [`RolloutVersionTest`](pulse-monolith/src/test/java/com/pulse/connected/ota/RolloutVersionTest.java) publishes a rollout twice in one transaction, without changing it in between, and gets two versions. [`versions.test.ts`](pulse-dashboard/src/utils/versions.test.ts) covers the dashboard's rule.

### 7. DTOs are records, and tests pin their JSON

- **Problem:** about 1,550 lines of hand-written getters, setters and builders. Replacing them is only safe if the JSON that the dashboard and the Kafka consumers read stays exactly the same.
- **Decision:** all 25 DTOs are Java records. Before the conversion, two tests pinned the current JSON and passed on the old classes. After it, they passed on the records with their assertions unchanged.
- **Ruled out:**
  - Keeping builders on the biggest records: the boilerplate comes back.
  - Lombok: a new dependency the project had avoided.
- **Proof:**
  - [`DtoJsonContractTest`](pulse-monolith/src/test/java/com/pulse/connected/DtoJsonContractTest.java) reads every DTO from JSON, writes it back, and compares the two exactly.
  - [`ResponseMappingContractTest`](pulse-monolith/src/test/java/com/pulse/connected/ResponseMappingContractTest.java) runs each mapper with a different value in every field, so two arguments of the same type passed in the wrong order make it fail.

### 8. In Kubernetes, each component accepts only the traffic it needs

- **Problem:** inside the cluster, any pod could reach Redis and Kafka, neither of which asks for credentials, and Postgres.
- **Decision:**
  - A default rule denies all incoming traffic in the `pulse` namespace. One rule per component then allows exactly the connections Pulse uses:
    - ingress → app and dashboard;
    - dashboard → app;
    - app → Postgres, Redis and Kafka;
    - Prometheus → app;
    - Grafana → Prometheus.

    Grafana itself is only reachable through `kubectl port-forward`.
  - Redis also requires a password from `app-secrets`.
- **Ruled out:**
  - Rules for outgoing traffic too: DNS and every external call would need explicit exceptions, for little gain once incoming traffic is locked down.
  - Kafka authentication: a much larger change. The rules already confine Kafka to the app.
- **Proof:**
  - A CI job starts a real kind cluster and applies the policies and Redis. A pod labelled as the app gets `PONG` with the password and `NOAUTH` without it. Any other pod in the namespace can't connect, and neither can a pod in another namespace that copies the app's labels ([`network-policies.sh`](k8s/tests/network-policies.sh)).
  - An app instance with the right Redis password rate-limits through Redis; one with a wrong password still accepts commands and writes nothing to Redis ([`LiveUpdatesAcrossInstancesTest`](pulse-monolith/src/test/java/com/pulse/connected/LiveUpdatesAcrossInstancesTest.java)).

### 9. Writers to a vehicle's row only write their own columns

- **Problem:** heartbeats, telemetry and OTA installs all change the `vehicles` row, each from its own Kafka listener thread. Each loaded the vehicle and saved it back, and Hibernate writes every column on save. So a heartbeat that loaded the row just before an install committed wrote the old software version back: the dashboard showed the wrong version, and the next rollout stage instructed the vehicle again.
- **Decision:**
  - Each writer runs one `UPDATE` of only its own columns: heartbeats set the connectivity state and `lastSeenAt`, telemetry the latest reading, an install the software version.
  - A heartbeat detects the reconnect in the same statement (`… WHERE connectivity_state <> 'ONLINE'`), so of two simultaneous heartbeats only one reports it.
- **Ruled out:**
  - `@Version` on the vehicle: a heartbeat every 15 seconds would make the other writers fail and retry constantly.
  - `@DynamicUpdate`: it writes only the changed columns, but still from a loaded copy, and relies on every writer setting nothing else.
- **Proof:** [`VehicleConcurrentWritesTest`](pulse-monolith/src/test/java/com/pulse/connected/vehicle/VehicleConcurrentWritesTest.java) holds an uncommitted install's row lock while a heartbeat, then a telemetry reading, reads the row and waits for it. After the install commits, the new version is still there. Against the previous telemetry code, the test fails with the old version written back.

### 10. Nothing waits forever for a vehicle

- **Problem:** two ways work could stall with no error.
  - A rollout stage advances only once all of its vehicles have finished, and OTA updates had no timeout. One vehicle going offline mid-download held the whole rollout `IN_PROGRESS` forever.
  - Queued commands were sent by the reconnect flush, which ran inside the heartbeat's handling. If the flush failed, the retried heartbeat found the vehicle already online and never flushed again. A command committed just after the flush read the queue was missed too. Either way the command waited until it expired, although the vehicle was listening.
- **Decision:**
  - Every OTA update records when its vehicle last reported (`last_progress_at`). A locked job marks updates with no progress for 30 minutes (`pulse.ota.update-timeout`) as `TIMED_OUT`. The check is repeated under the campaign's row lock, so progress that arrives meanwhile keeps the update running.
  - `TIMED_OUT` finishes the update for its stage, but it isn't a failure: only installs that didn't succeed count towards the threshold. Timed-out vehicles are left out of the failure rate altogether, so parked cars neither pause a rollout nor dilute real failures (1 failed and 2 timed out of 4 is 1 of 2, not 1 of 4). If the vehicle later reports its outcome, the outcome replaces the timeout.
  - `VehicleReconnectedEvent` goes through the outbox ([design decision 1](#1-kafka-sends-go-through-a-transactional-outbox)), so a failed flush is resubmitted. A second locked job sends queued commands of vehicles that are already online. If both reach a command at once, optimistic locking makes one roll back, so a command is never sent twice.
- **Ruled out:**
  - A timeout per stage: one slow vehicle would fail the whole stage, and fast stages would still wait out the full time.
  - Counting a timeout as `FAILED`: in a real fleet a stage holds cars that are parked for hours, so rollouts would pause on unreachable cars, not on bad software.
  - Counting timed-out vehicles in the failure rate's denominator: each silent car would lower the rate and hide real failures.
- **Proof:**
  - [`OtaUpdateTimeoutTest`](pulse-monolith/src/test/java/com/pulse/connected/ota/OtaUpdateTimeoutTest.java): a silent vehicle's update times out while one that still reports keeps going; a stage where 2 of 3 vehicles timed out completes despite a 10% threshold; 1 failed and 2 timed out of 4 pauses at a 40% threshold; a late install replaces the timeout and records the vehicle's version; an update that reported after the job picked it isn't timed out.
  - [`QueuedCommandFlushTest`](pulse-monolith/src/test/java/com/pulse/connected/command/QueuedCommandFlushTest.java): a reconnect sends the queued command through a completed outbox publication, and the job sends a queued command that missed the flush.

### 11. Sessions can be revoked, and live connections end with their token

- **Problem:** refresh tokens were stateless JWTs valid for 24 hours. Logging out only cleared the browser's storage, so a leaked refresh token kept minting access tokens and nothing could revoke it. A STOMP session was authenticated once, on CONNECT, and kept receiving live updates after its access token expired.
- **Decision:**
  - A refresh token is an opaque random value stored as its SHA-256 hash (`refresh_tokens`). Every refresh replaces it with a new one in the same family (one family per login).
  - Presenting a replaced token again is treated as theft and revokes the whole family, unless it was replaced less than 10 seconds ago (two tabs refreshing at once). The revocation repeats until nothing changes, so a successor that a concurrent refresh adds meanwhile is revoked too.
  - A family ends 7 days after sign-in (`session-max-ms`) however often it is refreshed: each new token expires at the earlier of 24 hours and that end, so a stolen token can't be kept alive by refreshing it.
  - `POST /auth/logout` revokes the family; the dashboard clears its storage first, then sends it.
  - On CONNECT, each replica schedules a close of that WebSocket session (code `4001`) for the moment its access token expires. The dashboard refreshes before reconnecting, and stops reconnecting once the session is over.
- **Ruled out:**
  - A Redis denylist of logged-out tokens: no rotation or theft detection, and Redis on the login path.
  - A per-user token version: logout would end every device's session.
  - A periodic sweep of WebSocket sessions: every scheduled job holds a cluster-wide lock, but sessions live on one replica.
- **Proof:**
  - [`RefreshTokenFlowTest`](pulse-monolith/src/test/java/com/pulse/connected/auth/RefreshTokenFlowTest.java): a refresh returns a new token and the old one stops working; reusing an old token revokes the session; logout revokes it.
  - [`RefreshTokenConcurrentReuseTest`](pulse-monolith/src/test/java/com/pulse/connected/auth/RefreshTokenConcurrentReuseTest.java) reuses an old token while an uncommitted refresh holds the next token's row lock and has added its successor. Every token of the family ends up revoked, including that successor; with a single revoking `UPDATE`, the successor stays valid.
  - [`LiveUpdatesWebSocketTest`](pulse-monolith/src/test/java/com/pulse/connected/LiveUpdatesWebSocketTest.java) connects a real WebSocket client with an access token that expires within seconds; the server closes it with code `4001`.

---

## 🚀 Key Capabilities

- **Asynchronous Command Engine**: Remote commands (`LOCK`, `UNLOCK`, `REMOTE_START`, etc.) are queued and dispatched via Kafka, executed asynchronously by vehicles, and pushed in real time over STOMP WebSockets. A vehicle is marked offline after 60s without a heartbeat; commands for offline vehicles are queued and flushed when it reconnects. Queued commands expire after 15 minutes, so a stale `UNLOCK` never fires hours later, and dispatched commands time out 60s after they were sent. Queued commands are also sent by a periodic job if a vehicle is online but its reconnect flush missed them. Late or duplicate results never reopen a finished command. All limits are configurable (`pulse.connectivity.*`, `pulse.commands.*`).
- **Fleet OTA Updates**: Staged canary rollouts (5% → 25% → 100%) with failure-rate monitoring that automatically pauses a rollout above a configurable threshold. A vehicle that reports no progress for 30 minutes is marked `TIMED_OUT`, so one silent vehicle cannot stall a rollout; timeouts are not failures and never pause it. Stages are increasing whole percentages ending at 100 and the threshold is 0–100; anything else is rejected with a `400` that names the problem.
- **Telemetry Ingestion Pipeline**: Vehicle diagnostics (battery/fuel level, odometer, engine temperature, GPS) consumed from Kafka (`vehicle.telemetry`) and persisted in `telemetry_snapshots`.
- **Security**: Short-lived JWT access tokens plus rotating, revocable refresh tokens (stored hashed; reuse revokes the session; logout revokes it), role-based access control (`OWNER`, `FAMILY_MEMBER`, `DEALER_STAFF`, `FLEET_ADMIN`, `SYSTEM_ADMIN`), and per-vehicle authorization on every vehicle-scoped endpoint. Self-registration always creates an `OWNER` and requires an 8–72 character password of at most 72 UTF-8 bytes (bcrypt ignores the rest). Dealer staff and fleet admins register vehicles, which are created without an owner; an owner claims one with its VIN and the one-time claim code staff were given at registration (stored hashed, cleared on claim), and failed claims are throttled per user like sign-in (5 failures within 15 minutes, then `429`). Sign-in is throttled per account: after 5 failures within 15 minutes, attempts get `429` with `Retry-After` until the window ends, even with the right password; unknown emails are counted the same way and checked against a dummy hash, so neither the response nor its timing reveals whether an account exists. Each attempt is counted atomically before the password check, so a burst of parallel guesses gets no more than 5 tries. Trade-off: knowing someone's email is enough to lock them out for 15 minutes. Like the command rate limit, the throttle is skipped while Redis is unreachable.
- **Idempotency & Rate Limiting**: per-user idempotency keys enforced by the database (a retry returns the original command, even when identical requests race; keys never expire; reusing a key for another vehicle or command type is a `409`), and a Redis fixed-window rate limit that only counts new commands (10 commands/min, `429` when exceeded), skipped and counted while Redis is unreachable.
- **Reliable Messaging**: Transactional outbox for everything sent to vehicles, retries with backoff and dead-letter topics for everything received, plus Resilience4j circuit breaker and retry on Kafka sends.
- **Live Fleet Dashboard**: React app with live command status, OTA rollout planning and progress over authenticated WebSockets (STOMP), with per-vehicle subscription authorisation.
- **Observability**: Asynchronous audit log, Micrometer domain metrics (including outbox backlog and dead letters), Prometheus and a provisioned Grafana dashboard.
- **Vehicle Simulator**: Mock ECU that emits heartbeats and telemetry and executes commands and OTA updates (enable with `SIMULATOR_ENABLED=true` or the `local` profile).
- **Kubernetes Ready**: Kustomize manifests for the app, dashboard, Postgres, Kafka, Redis, Prometheus, Grafana and an Nginx ingress; secrets are generated from a git-ignored env file. A default-deny network policy lets each component accept only the traffic it needs, and Redis requires a password.

![A staged rollout of v1.2.0 to the 12 demo Pulse Aurora vehicles: 25% first, then the rest, updated live as the simulator installs it (the simulator fails about 1 install in 10)](docs/media/rollout-live.gif)

---

## 📌 Development Roadmap & Progress

<details>
<summary><b>Done: phases 0–10</b>, from the first scaffold to horizontal scaling and records (click to expand)</summary>

- [x] **Phase 0 — Project Setup & Baseline**
  - Spring Boot 3.3.5 scaffold & Java 21 baseline
  - Flyway database migrations
  - Infrastructure setup (`docker-compose.yml` with Postgres 16, Redis 7, Kafka in KRaft mode)
- [x] **Phase 1 — Auth & Vehicle Core**
  - User registration (`/api/v1/auth/register`) & login (`/api/v1/auth/login`) with BCrypt password hashing
  - Short-lived JWT access tokens (`JwtService`, `JwtAuthenticationFilter`) and rotating, revocable refresh tokens with reuse detection and logout (`RefreshTokenService`)
  - Per-account login throttling in Redis (`FailureThrottle`), proven by `LoginThrottlingTest`
  - Role-Based Access Control
  - Vehicle registry CRUD & VIN uniqueness checks (`/api/v1/vehicles`)
  - SpEL method-security ownership and family member authorization (`/api/v1/vehicles/{id}/authorize`)
  - Fleet-wide vehicle management endpoint (`/api/v1/fleet/vehicles`)
- [x] **Phase 2 — Remote Command Engine**
  - Remote command state machine (`PENDING` -> `SENT` -> `ACKNOWLEDGED` -> `COMPLETED` / `FAILED` / `TIMED_OUT` / `CANCELLED`; final states are final)
  - Kafka command pipeline (`vehicle.commands` and `vehicle.command-results`)
  - Real-time STOMP WebSocket push channel (`/topic/vehicles/{vehicleId}/commands`)
  - Database-backed idempotency keys and Redis rate limiting (10 commands/min per user)
  - Scheduled command timeout job (`@Scheduled`): queue expiry and execution timeout, plus heartbeat-based offline detection
- [x] **Phase 3 — OTA & Fleet Rollout Engine**
  - Software version package registry (`/api/v1/software-versions`)
  - Staged canary rollout campaign state machine (`DRAFT` -> `IN_PROGRESS` -> `PAUSED` -> `COMPLETED` / `ABORTED`)
  - Automated failure threshold monitoring with auto-pause
  - Per-vehicle update status lifecycle (`PENDING` -> `DOWNLOADING` -> `DOWNLOADED` -> `INSTALLING` -> `INSTALLED` / `FAILED` -> `ROLLED_BACK`; `TIMED_OUT` when a vehicle goes silent)
  - Kafka OTA pipeline (`ota.vehicle-instructions` and `ota.vehicle-update-status`) and WebSocket progress streaming
- [x] **Phase 4 — Telemetry & Observability**
  - Telemetry ingestion (`/api/v1/vehicles/{id}/telemetry/latest`, `/history`) and Kafka consumer (`vehicle.telemetry`)
  - Resilience4j `@CircuitBreaker` and `@Retry` on the Kafka producers
  - Asynchronous audit logging (`AuditLogService`, JSONB metadata)
  - Micrometer domain metrics and Prometheus endpoint; Prometheus & Grafana in Docker Compose
- [x] **Phase 5 — Kubernetes & React Dashboard**
  - Kustomize manifests (`k8s/`) and the `pulse-dashboard` React 18 + Vite + TypeScript UI
- [x] **Phase 6 — Modular monolith consolidation & hardening**
  - Removed the microservices and the shared `pulse-common` jar; one deployable app
  - Domain modules verified by Spring Modulith (`ModularityTests`)
  - End-to-end `ApplicationSmokeTest` against real Postgres and Redis (Testcontainers) and embedded Kafka
  - Security fixes: no role escalation on sign-up, typed access/refresh tokens, per-vehicle command authorization, per-user idempotency keys, authenticated telemetry ingest, locked-down actuator
- [x] **Phase 7 — Reliable messaging & rollout correctness**
  - Transactional outbox (Spring Modulith event publication registry): commands and OTA instructions are sent to Kafka only after commit and retried until delivered
  - Consumer retries with exponential backoff and dead-letter topics (`<topic>.DLT`) instead of silently dropped messages
  - Staged rollouts: per-stage failure evaluation, no re-instruction of earlier-stage vehicles, forward-only update status transitions, optimistic locking on campaigns
  - `KafkaRoundTripTest` drives commands and a multi-stage rollout through Kafka and the simulator end to end
- [x] **Phase 8 — Live dashboard & observability**
  - STOMP connections authenticated with the access token; every subscription authorised (vehicle topics per vehicle, rollout/wildcard topics for admins)
  - Dashboard wired to the API: vehicles, live command status, telemetry and OTA history, rollout planning and live progress; silent token refresh
  - Missing/expired tokens return 401 (so clients can refresh) and authorisation failures 403
  - Provisioned Grafana dashboard plus metrics for outbox backlog, dead letters and OTA outcomes
- [x] **Phase 9 — Horizontal scaling**
  - ESLint 9 for the dashboard, enforced in CI with zero warnings
  - `@Scheduled` jobs locked with ShedLock in Postgres, so each runs once per interval across replicas
  - Live updates shared between pods over Redis pub/sub, so while Redis is reachable a browser gets an update once, whichever pod produced it. Sending to Redis happens off the request thread: if Redis is down or slow, cross-pod updates are dropped and counted rather than slowing rollouts or commands
  - Outbox no longer republishes every incomplete event on startup (the locked resubmit job retries instead)
  - Kubernetes runs 2 app replicas; a two-instance integration test proves cross-pod delivery
- [x] **Phase 10 — Correctness & code quality**
  - Rollout stages and the failure threshold are validated on create (`400` naming the problem)
  - Parallel OTA progress events are serialised per campaign with a row lock, and each event costs a fixed number of queries
  - All 25 DTOs are Java records; `DtoJsonContractTest` and `ResponseMappingContractTest` pin their JSON
  - README: design decisions, each linked to the test that proves it
  - Commands keep working while Redis is down: the rate limit fails open behind a circuit breaker
  - Live updates are sent only after the database commit, never for a rolled-back transaction
  - Demo data for the local stack (`DEMO_ENABLED`) and a script that re-captures the README screenshot and GIF
  - Dashboard redesign: design tokens, CSS Modules, real icons, a stage timeline for rollouts, accessible contrast and focus
  - Kubernetes network policies for every component (default deny, proven in a kind cluster in CI) and a Redis password
  - Node 26 (Active LTS) for the dashboard in CI and in its image; CI actions moved off the deprecated Node 20 runtime
  - Live updates and API responses carry a version, and pages with live updates never replace a command, OTA update or rollout with an older one
  - Heartbeats, telemetry and OTA installs write only their own columns of a vehicle (no lost updates); silent OTA updates time out without counting as failures; queued commands are flushed through the outbox and by a sweep

</details>

- [ ] **Next**
  - Device authentication for vehicles (mTLS / device credentials)
  - Grafana provisioning for the Kubernetes manifests (currently Docker Compose only) and alert rules (outbox backlog, dead letters)
  - Browser end-to-end tests for the dashboard (Playwright)

---

## 🛠️ Tech Stack

- **Backend**: Java 21, Spring Boot 4.1.3, Spring Modulith 2.1.3
- **Frontend**: React 18, TypeScript 5, Vite 5, STOMP over WebSocket (`@stomp/stompjs`), Vitest, ESLint 9, CSS Modules with design tokens, Lucide icons, IBM Plex
- **Security**: Spring Security, JJWT 0.13.0
- **Persistence**: Spring Data JPA, PostgreSQL 16, Flyway
- **Rate limiting & live-update fan-out**: Redis 7 (Spring Data Redis, pub/sub)
- **Scheduling across replicas**: ShedLock 7.12 (locks in Postgres)
- **Messaging**: Apache Kafka 3.7 (KRaft mode)
- **Fault Tolerance**: Resilience4j 2.2.0
- **Observability**: Micrometer, Spring Boot Actuator, Prometheus, Grafana
- **Testing**: JUnit 5, Mockito, AssertJ, Spring Modulith test, Testcontainers (Postgres, Redis), embedded Kafka
- **Containerization & Orchestration**: Docker, Docker Compose, Kubernetes (Kustomize)
- **CI**: GitHub Actions (`.github/workflows/ci.yml`)

---

## 📁 Project Layout

```
pulse/
├── pom.xml                 # Parent POM (dependency management)
├── pulse-monolith/         # The application (all domain modules) + Dockerfile
├── pulse-dashboard/        # React dashboard + nginx image
├── k8s/                    # Kustomize manifests
├── observability/grafana/  # Grafana provisioning and the "Pulse Overview" dashboard
├── docs/superpowers/       # Design docs and implementation plans for each change
├── docs/media/             # README screenshot and GIF (npm run media in pulse-dashboard)
├── pulse-platform-spec.md  # Original technical specification
├── docker-compose.yml      # Full local stack
└── prometheus.yml
```

---

## ⚙️ Getting Started

### Prerequisites

- Java 21+
- Node.js 26 (Active LTS; what CI and the dashboard image use)
- Docker & Docker Compose

### Option A: everything in Docker

```bash
docker compose up --build
```

| Service | URL |
|---|---|
| Dashboard | http://localhost:3001 |
| API | http://localhost:8080/api/v1 |
| Prometheus | http://localhost:9090 |
| Grafana (dashboard "Pulse Overview") | http://localhost:3000 |

#### Try the demo

Docker Compose turns on demo data (`DEMO_ENABLED=true`): on first start the app seeds 30 vehicles across three made-up models plus two unclaimed Pulse Lumen vehicles, software versions `v1.0.0`, `v1.1.0` and `v1.2.0`, and a finished rollout of `v1.1.0` to the Pulse Vela model. The simulator brings the vehicles online within about 15 seconds (its heartbeat interval).

| Login | Password | Sees |
|---|---|---|
| `admin@pulse.demo` | `demo-admin` | the whole fleet and the OTA pages (fleet admin) |
| `owner@pulse.demo` | `demo-owner` | their 3 vehicles (owner) |

To try claiming a vehicle, sign in as `owner@pulse.demo`, open **My vehicles** → **Claim vehicle** and enter the VIN and code: `PLSLDEMO000000001` with `7K2Q-M9XD`, or `PLSLDEMO000000002` with `4RHN-8V3T`. Over the API, `POST /api/v1/vehicles/claim` with `{"vin": "PLSLDEMO000000001", "claimCode": "7K2Q-M9XD"}` does the same.

If your demo volume was seeded before these vehicles existed, run `docker compose down -v` to reseed.

As the admin, open **OTA Updates**, create a rollout of `v1.2.0` to `Pulse Aurora` and start it to watch it progress live; or open a vehicle and send it a remote command. These passwords are public, which is why demo data is off unless `DEMO_ENABLED` (or the `local` profile) turns it on.

### Option B: app from your IDE / Maven, infrastructure in Docker

```bash
docker compose up -d postgres redis kafka
./mvnw -pl pulse-monolith spring-boot:run -Dspring-boot.run.profiles=local
```

The `local` profile provides a development JWT secret and enables the vehicle simulator and the demo data. Outside that profile, `JWT_SECRET` (at least 32 bytes) is required.

Dashboard in dev mode (proxies `/api` and `/ws-pulse` to `localhost:8080`):

```bash
cd pulse-dashboard
npm install
npm run dev
```

### Making your own account a fleet admin

Self-registration always creates an `OWNER`, and admin roles cannot be granted through the API. The demo admin covers the OTA pages; to promote an account you registered yourself, use the dev database:

```bash
docker exec pulse-postgres psql -U pulse -d pulse_db -c \
  "INSERT INTO user_roles (user_id, role_id) SELECT id, 'FLEET_ADMIN' FROM users WHERE email = 'you@example.com';"
```

Sign out and back in (or reload) to pick up the role.

When the app runs from your IDE (Option B), start Prometheus and Grafana too (`docker compose up -d prometheus grafana`) and change the target in `prometheus.yml` to `host.docker.internal:8080`.

### README media

`docs/media/overview.png` and `docs/media/rollout-live.gif` are captured from a running demo stack, so they can be refreshed after a UI change. It needs `ffmpeg` on the PATH and starts a rollout, so use a fresh stack (`down -v` deletes the local stack's data). The script waits for the app to start and the fleet to come online, and only replaces the files when the rollout completed:

```bash
docker compose down -v && docker compose up --build -d
cd pulse-dashboard
npx playwright install chromium   # once
npm run media
```

### Tests

```bash
./mvnw verify
```

Runs unit tests, the Spring Modulith boundary verification and the integration tests (real Postgres and Redis via Testcontainers, embedded Kafka, real STOMP clients; Docker required). Dashboard unit tests: `cd pulse-dashboard && npm test`.

### Kubernetes

The manifests use locally built images (`pulse-app:0.0.1-SNAPSHOT`, `pulse-dashboard:0.0.1-SNAPSHOT`) and an [ingress-nginx](https://kubernetes.github.io/ingress-nginx/) controller serving `pulse.local`. Build the images, make them available to your cluster, then apply:

```bash
docker build -f pulse-monolith/Dockerfile -t pulse-app:0.0.1-SNAPSHOT .
docker build -t pulse-dashboard:0.0.1-SNAPSHOT pulse-dashboard
# kind: kind load docker-image pulse-app:0.0.1-SNAPSHOT pulse-dashboard:0.0.1-SNAPSHOT
# minikube: minikube image load pulse-app:0.0.1-SNAPSHOT && minikube image load pulse-dashboard:0.0.1-SNAPSHOT

cp k8s/config/secrets.env.example k8s/config/secrets.env   # then set real values
kubectl apply -k k8s
```

Inside the `pulse` namespace every pod denies incoming traffic except from the components that need it (see [design decision 8](#8-in-kubernetes-each-component-accepts-only-the-traffic-it-needs)). These rules only take effect where the cluster's network plugin enforces NetworkPolicies: kind and k3s do by default, managed clouds usually need it switched on (GKE network policy, network policy support in EKS's VPC CNI), and Docker Desktop's default (kubeadm) Kubernetes doesn't. The policies expect the ingress controller in the `ingress-nginx` namespace; if it runs with `hostNetwork`, its traffic comes from node addresses instead and these rules won't match it. Prometheus and Grafana aren't exposed; open them with `kubectl -n pulse port-forward svc/grafana 3000` (or `svc/prometheus 9090`).

Redis needs `REDIS_PASSWORD` in `k8s/config/secrets.env`. A `secrets.env` created before this setting existed doesn't have it, so add it, or Redis won't start.

The same goes for `GRAFANA_ADMIN_USER` and `GRAFANA_ADMIN_PASSWORD` (Grafana's admin account), or Grafana won't start.

Postgres keeps its data in `pgdata/` on its volume and Kafka its logs in `data/`, since a fresh volume's root often holds `lost+found`. A deployment from before this change has its files at the volume root; Postgres and Kafka then refuse to start rather than come up empty. Take a backup, then move the files before applying the new manifests (each command stops the workload; applying starts it again):

```bash
bash k8s/move-volume-data.sh postgres
bash k8s/move-volume-data.sh kafka
kubectl apply -k k8s
```

