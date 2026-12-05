# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Overview

Event-driven e-commerce platform: 19 Spring Boot 3.5 / Java 21 microservices talking over Apache Kafka (KRaft), Kafka Streams for real-time analytics, PostgreSQL (one database per service), Redis (product cache), and a React 18 + TypeScript + ECharts frontend. Maven multi-module reactor rooted at [pom.xml](pom.xml). Detailed docs (in Vietnamese): [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [docs/API.md](docs/API.md), [docs/TESTING.md](docs/TESTING.md).

Code comments, log messages, and user-facing error strings are written in **Vietnamese** — keep new ones consistent.

## Commands

```bash
# First time: generate .env with random secrets (compose refuses to start without them; safe to re-run)
powershell -ExecutionPolicy Bypass -File scripts/init-env.ps1      # or: bash scripts/init-env.sh
# Full stack (frontend :3000, gateway :8080, Kafka UI :8090, Postgres host port 5433,
#             Grafana :3001 admin/GRAFANA_PASSWORD from .env, Prometheus 127.0.0.1:9090, Alertmanager 127.0.0.1:9093,
#             Mailpit (alert e-mails) 127.0.0.1:8025)
docker compose up -d --build
docker compose down            # add -v to wipe data

# Backend build + all tests (*PostgresTest classes need Docker and auto-skip without it)
mvn clean install
mvn test

# Single module / single test
mvn -pl services/order-service test
mvn -pl services/order-service test -Dtest=OrderSagaIntegrationTest
mvn -pl services/order-service test -Dtest=OrderSagaIntegrationTest#happyPath*
# If libs changed, add -am so libs/common and libs/service-support are rebuilt:
mvn -pl services/order-service -am test -Dtest=OrderSagaIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false

# Run one service locally against Docker infra
docker compose up -d postgres redis kafka kafka-ui
mvn -pl services/order-service spring-boot:run
# Defaults expect Postgres on 5432; Docker publishes 5433, so override DB_URL, e.g. (PowerShell):
#   $env:DB_URL="jdbc:postgresql://localhost:5433/order_db"
# and load secrets from .env (DB_PASSWORD=POSTGRES_PASSWORD, REDIS_PASSWORD; JWT_SECRET for auth/gateway) – see README
# Kafka from host is localhost:9094 (the default in application.yml)

# Frontend (Node 20+); Vite dev server on :5173 proxies /api → VITE_GATEWAY_URL (default localhost:8080)
cd frontend && npm install && npm run dev
npm run typecheck              # tsc --noEmit; there is no lint or test script
npm run build

# Load tests (k6 via compose profile)
docker compose --profile loadtest run --rm k6 run /scripts/simulate-traffic.js
docker compose --profile loadtest run --rm k6 run -e BUYERS=200 /scripts/flash-sale.js
```

Seeded logins: `admin@shop.local / Admin@123`, `customer@shop.local / Customer@123`, `support@shop.local / Support@123` (others in README).

## Architecture

### Communication rules
- **No synchronous calls between services.** REST is only client → API Gateway → service. All service-to-service interaction goes through Kafka.
- Services needing another domain's data keep a **local read-model fed by `product-events`** (Order: `ProductSnapshot`, Cart: `CatalogItem`, Inventory: `Inventory`). Never read another service's database.
- Topic names live in `libs/common/.../event/Topics.java`; event type names in `EventTypes.java`; payload records in `event/payload/*Events.java`. Every message is an `EventEnvelope` (eventId, eventType, version, occurredAt, source, aggregateId, payload, correlationId). **Kafka key = aggregateId** so all events for one order/product stay ordered on one partition.
- Evolve payload records **backward-compatibly**: append new components at the end, keep a secondary constructor with the old arity (see `OrderEvents.OrderCreated`, `UserEvents.UserRegistered`), and tolerate the field being null in old messages.
- correlationId flows automatically: gateway `CorrelationIdFilter` → `X-Correlation-Id` → service `CorrelationFilter` (thread + MDC) → `OutboxService` stores it → `OutboxRelay` sends Kafka header `correlationId` → `CorrelationRecordInterceptor` restores it in consumers, so follow-up events inherit it. Never set it by hand; `EventEnvelope.create` reads `Correlation.current()`. Logs print it via `logging.pattern.correlation` (default set by `CorrelationLoggingEnvironmentPostProcessor`).
- Topics (and their `-dlt` twins) are created by `KafkaSupportAutoConfiguration` from `Topics.ALL`; broker auto-create is disabled. A new topic must be added to `Topics.ALL`.

### Shared libraries
- `libs/common` — event envelope/payloads/topics, `JwtService`, `Roles`, `AuthHeaders`, `AuthenticatedUser`.
- `libs/service-support` — Spring Boot **auto-configuration** (registered in `META-INF/spring/...AutoConfiguration.imports`) that every service gets just by depending on it:
  - `OutboxService.publish(topic, eventType, aggregateId, payload)` — `Propagation.MANDATORY`; must be called inside the business transaction. `OutboxRelay` polls `outbox_events` and publishes in order. **Services never send to `KafkaTemplate` directly.**
  - `IdempotencyGuard.firstTime(env, consumerName)` — `MANDATORY` transaction; inserts into `processed_events` with `ON CONFLICT DO NOTHING`.
  - `EventReader.read(json)` / `.payload(env, Type.class)` — throws `MalformedEventException`, which the `DefaultErrorHandler` sends straight to DLT (no retry). Other exceptions retry with exponential backoff (500ms ×2, 3 attempts) then go to `<topic>-dlt`.
  - `SupportSchemaInitializer` creates the `outbox_events` / `processed_events` tables (SQL must work on both PostgreSQL and H2).
  - Web: `CurrentUserArgumentResolver` lets controllers take `AuthenticatedUser` (required → 401) or `Optional<AuthenticatedUser>`; `Access.requireAnyRole(...)`; `ApiException` + `GlobalExceptionHandler` produce RFC 7807 problem+json; `PageResponse` for paged lists.
  - Tunables under `shop.kafka.*` / `shop.outbox.*` (`ShopProperties`).

### Consumer pattern (follow this when adding listeners)
`messaging/*Listeners.java` holds thin `@KafkaListener(id = "<service>.<topic>", topics = Topics.X)` methods — the `id` is the consumer group id. They delegate to a `@Transactional` handler that switches on `env.eventType()`, wraps side-effecting branches in `guard.firstTime(env, CONSUMER)`, and emits follow-up events via `OutboxService` in the same transaction. Listener concurrency is 3 (= partition count).

### Security
API Gateway (`services/api-gateway`) validates the JWT (header, or `?access_token=` on `GET …/stream` only), rejects revoked sessions (see 2.4), **strips any client-supplied `X-User-*` / `X-Session-Id` headers**, then sets `X-User-Id / X-User-Email / X-User-Roles / X-Session-Id` for downstream services. Public routes and role-gated prefixes are defined in `AccessPolicy.java`; route → service mapping is in `ApiGatewayApplication.routes()`. Services re-check fine-grained permissions themselves (defense in depth). `JWT_SECRET` is shared by auth-service and the gateway.

### Order saga (orchestrated by order-service)
`POST /api/orders` saves a `PENDING` order (total includes a shipping fee: free from 500k, else 30k) + `OrderCreated` outbox row and returns 202. Two things then happen in parallel and may arrive in any order:
- Inventory reserves atomically (`UPDATE ... WHERE available >= qty`, rows locked in productId order) → `InventoryReserved`/`InventoryRejected`.
- fraud-service scores the order → `RiskAssessed` on `fraud-alert-events`. HIGH risk (`requiresReview`) → order `UNDER_REVIEW` (stock stays reserved) until staff decide → `RiskReviewed` (approve continues, reject cancels).

- promotion-service prices **every** order (flash-sale prices + optional `voucherCode`, reserving quota/usage with conditional UPDATEs in `PromotionLedger`) → `PromotionApplied` (Order stores discounts and lowers `totalAmount`) or `PromotionRejected` (order cancelled with the reason — never charged a different price than quoted).

The order moves to `AWAITING_PAYMENT` (emitting `PaymentRequested` with the discounted amount) only when `inventoryReserved`, `riskCleared` **and** `promotionCleared` are all set on the `Order` (`promotionCleared` null = pre-2.1 order, treated as cleared). Payment replies `PaymentCompleted`/`PaymentFailed` → `CONFIRMED` or `CANCELLED`. After `OrderConfirmed`, shipping-service creates a shipment; its `ShipmentStatusChanged(HANDED_OVER/IN_TRANSIT)` / `ShipmentDelivered` drive the order to `SHIPPING` / `DELIVERED` — staff can no longer set those via `PUT /api/orders/{id}/status` (cancel only). `OrderCancelled` triggers compensation in inventory, payment, fraud, shipping, loyalty and review. `OrderTimeoutJob` cancels orders stuck beyond `ORDER_TIMEOUT` (PENDING/AWAITING_PAYMENT) or `ORDER_REVIEW_TIMEOUT` (UNDER_REVIEW). `FRAUD_CHECK_ENABLED=false` / `PROMOTION_CHECK_ENABLED=false` skip the risk / promotion gate. State machine: `order-service/.../domain/OrderStatus.java`. See `OrderSagaHandler`.

### Ecommerce 2.0 services
- **fraud-service** (8092): `RiskRules` is a pure, explainable rule set (thresholds in `shop.fraud.*`). A review requires score ≥ `review-score` **and** ≥ `min-signals-for-review` signals, so no single rule can block an order. Review API `/api/fraud/**` (ADMIN/ANALYST).
- **shipping-service** (8094): `Shipment` state machine `CREATED → PACKED → HANDED_OVER → IN_TRANSIT → DELIVERED` (+`CANCELLED`). Legacy `OrderStatusChanged(SHIPPING/DELIVERED)` is synced into shipments **without** publishing events (prevents loops on replay).
- **loyalty-service** (8093): ledger `PointTransaction` with a unique `(userId, type, referenceId)`; balance/tier derive from it. Earn on `OrderConfirmed` (×tier multiplier), first-order/referral/review bonuses, `REVERSAL` on cancel or hidden review. Referral codes arrive via `UserRegistered.referralCode`.
- **review-service** (8095): `Purchase` read-model from order-events gates reviews (delivered buyers only, one per product); Q&A and moderation under `/api/reviews/admin/**`.
- product-service publishes `ProductViewed` / `SearchPerformed` to `user-activity-events` (best-effort: `ProductController.track` swallows failures).
- New services consume topics from the beginning, so anything with side effects on old events is guarded by event age (`shop.fraud.max-event-age`, `shop.loyalty.notify-max-age`, `shop.promotion.max-event-age`).

### Ecommerce 2.1 (promotion, security, ops)
- **promotion-service** (8096): `PricingEngine` is pure pricing logic shared by checkout `POST /api/promotions/quote` and saga pricing; `redemptions` records what each order holds so `OrderCancelled` returns flash-sale quota and voucher uses. Loyalty redemption: loyalty-service deducts points (`REDEMPTION`, row locked) and emits `PointsRedeemed` with voucher specs → promotion issues a personal voucher (idempotent by `redemptionId`). Seeds `WELCOME10`/`FREESHIP`/`GIAM50K` + a flash sale when empty (`PROMOTION_SEED`).
- **Audit**: staff/security actions call `AuditTrail.record(actor, action, resourceType, id, detail)` (service-support; `MANDATORY` tx, same transaction as the action) or `recordFailure(...)` (`REQUIRES_NEW`, for failures like bad logins) → `audit-events` → **audit-service** (8097, ADMIN-only `/api/audit`, alerts admins on account lock / one IP failing on many accounts). Add an audit call when adding a staff mutation.
- **Gateway**: `RateLimitFilter` (order -90, after JWT -100; fixed 1-min windows in Redis, fail-open; buckets in `RateLimitPolicy`, limits `RATE_LIMIT_*`). `ClientIp` trusts `X-Real-IP` only from internal addresses and the gateway overwrites `X-Client-Ip` for downstream.
- **auth-service**: N consecutive bad passwords → temporary lock (423), `shop.auth.max-failed-logins` / `lock-duration`.
- **Metrics**: `MetricsEnvironmentPostProcessor` tags every metric with `application` and enables latency histograms; custom meters `shop.outbox.pending`, `shop.kafka.dlt`, `shop.gateway.rate.limited`, `shop.auth.logins`, `shop.promotion.*`. Alert rules in `infra/prometheus/alerts.yml`, Grafana dashboard provisioned from `infra/grafana/`.
### Ecommerce 2.2 (alerting, support)
- **Alert routing**: Prometheus → Alertmanager ([infra/alertmanager/alertmanager.yml](infra/alertmanager/alertmanager.yml), groups/dedups/inhibits) → webhook `POST /internal/alerts` on notification-service (Bearer `ALERT_WEBHOOK_TOKEN` from .env, mounted into Alertmanager as a compose secret; not routed by the gateway). `AlertRelayService` creates an in-app ADMIN notification (directly, not via Kafka) and fans out to `AlertChannels` (Slack/Discord/Telegram/email, each enabled only when its `ALERT_*`/`SMTP_*` env is set; email defaults to Mailpit). Channel failures are recorded, never rethrown. Business alerts reach Alertmanager via the `shop_analytics_alerts_total` counter (incremented only for *recent* alerts, since the dashboard consumer may re-read old analytics-events).
- **support-service** (8098, Java package `com.shop.helpdesk` — `com.shop.support` belongs to the service-support lib): tickets linked to the customer's own orders (validated against an `order_refs` read-model), SSE chat via `SupportHub` (push after commit, single instance), SLA by priority with one-time breach notification + `shop_support_tickets_overdue` gauge, auto-close of resolved tickets. New role `SUPPORT_AGENT` (in `Roles.ALL`, gateway `STAFF`, frontend `STAFF_ROLES`); `AccountSeeder` creates `support@shop.local` even on existing databases.
- promotion-service emits `PromotionReleased` on cancel so analytics can show *net* promotion discount.
- Gateway `UpstreamUnavailableFilter` turns connection-refused/timeouts into 503 problem+json ("đang khởi động") instead of SCG's default 500 — expected for 1–5 min after `docker compose up`.
- Spring Data does not pick up repository interfaces nested inside a class (`considerNestedRepositories=false`) — keep each repository in its own file.
- Perl/sed one-liners with `|` or `#` delimiters have repeatedly corrupted files here (those characters appear in Java/TS/YAML) — prefer the Edit tool for multi-line source edits.

### Ecommerce 2.3 (recommendation, fast dashboard)
- **recommendation-service** (8099, JdbcTemplate + `schema.sql`, no JPA): learns online from product/order/user-activity/cart/review-events (`LearningService`, idempotent, uses the event's `occurredAt` so replaying history from the beginning gives the same model). Tables: `rec_pairs` (item-item co-occurrence, `BOUGHT` from `OrderConfirmed`, `VIEWED` = same user within `co-view-window`), `rec_product_stats`, `rec_daily` (popularity), `rec_interactions` (per-user profile), `rec_placement_stats`/`rec_clicks` (CTR + conversions: an `OrderConfirmed` containing a product the user clicked from a recommendation within `attribution-window`, last-touch). Counters use `INSERT … ON CONFLICT DO NOTHING` + `UPDATE x = x + ?` (concurrency-safe on H2 and PG).
- `RecommendationService` serves placements `for-you`, `similar`, `bought-together`, `cart`, `trending`; pure scoring in `engine/Scoring` (shrunk cosine, content similarity, half-life decay, Bayesian rating factor, category diversification). Every item carries a Vietnamese `reason`. Catalog/stats/trend are cached `cache-ttl` (tests set `0s`). Gateway: the GET endpoints + `POST /clicks` are public (listed one by one so `/api/recommendations/admin/**` stays role-gated ADMIN/ANALYST/PRODUCT_MANAGER); a valid token still forwards `X-User-*` → personalization.
- **Kafka retention vs. new services**: product-events older than the broker retention (7 days) are gone, so a new service reading from the beginning would see no catalog. product-service's `CatalogRepublisher` re-publishes every product as `ProductUpdated`/`ProductDiscontinued` on startup and every `CATALOG_REPUBLISH_INTERVAL` (24h); all product-events consumers treat these as idempotent upserts (inventory also re-emits `StockUpdated`).
- Recommendation writes lock rows in one global order (`rec_daily` → `rec_product_stats` → `rec_pairs`, ascending ids) — without it, orders with the same product pair on different partitions deadlocked in PostgreSQL (H2 tests don't show this).
- **Dashboard snapshot**: `DashboardSnapshotStore` saves `DashboardState.export()` (state + last applied offset per partition + analytics-events topic id) to `dashboard_snapshot` every 15s and on shutdown; on startup it restores and `AnalyticsEventsConsumer.onPartitionsAssigned` seeks to offset+1 instead of the beginning (partitions without a snapshot, a different topic id or a bad/old-format snapshot → full replay). Bump `DashboardState.FORMAT` when changing `Persisted`. `DASHBOARD_SNAPSHOT_ENABLED=false` restores the old behaviour.

### Ecommerce 2.4 (security, reliability)
- **Sessions**: access JWT 15 min with `sid`; refresh token (hashed in `user_sessions`, rotated, reuse → session revoked after a 30s multi-tab grace) in an HttpOnly SameSite=Strict cookie. Anything that should sign people out calls `SessionService.revokeAll(...)` (after-commit write to Redis `auth:revoked-session:<sid>`, re-published every 15s by `RevocationPublisher.Resync`). Gateway `JwtAuthenticationFilter` checks Redis per request: on Redis failure customers pass, staff get 503; SSE streams are cut on expiry/revocation. This auth→gateway Redis channel is the one deliberate exception to "Kafka only".
- **AccountGuard**: every wrong password/MFA code goes through `guard.failed(...)` (one shared, SQL-atomic counter). Callers need `@Transactional(noRollbackFor = ApiException.class)`; use `AuditTrail.recordFailureInTransaction` there, never `recordFailure` (REQUIRES_NEW needs a second connection and exhausted the 5-connection pool). `incrementFailures`/`lockUntil`/`useMfaStep` clear the persistence context — reload entities afterwards.
- **MFA**: TOTP secret AES-GCM-encrypted with `MFA_KEY`; `AUTH_MFA_REQUIRED_ROLES` (default empty, because simulator bots log in as staff) yields tokens with the temporary role `MFA_SETUP`, which `AccessPolicy` limits to `/api/auth/mfa/**`.
- Emails carrying tokens are sent by auth-service over SMTP directly (`AuthMailer`), never via Kafka/outbox (tokens would be stored in clear). Links use `PUBLIC_URL`, token in the URL fragment.
- **Secrets**: no defaults; compose uses `${VAR:?}`. `JWT_SECRET` goes to auth + gateway only. Tests must set `shop.jwt.secret`. `docker-compose.yml` publishes only frontend:3000; host ports for development live in `docker-compose.dev.yml` (127.0.0.1, loaded through `COMPOSE_FILE` in .env). Frontend sits alone on network `edge` with the gateway — but Docker lets any bridge reach *published* container ports, so that isolation is only real without the dev file.
- **Backup**: `infra/backup/backup.sh` (container `backup`, must stay LF and POSIX sh — variables are global, no `local`): dump → checksum → test-restore → rotate; metrics on :9109.
- `ProcessedEventCleaner` prunes `processed_events` after `shop.outbox.processed-retention` (30d, ≥15d enforced: must exceed Kafka retention).
- Concurrency-sensitive code needs a `*PostgresTest` (Testcontainers): H2 hides deadlocks. Root pom sets `api.version=1.44`, otherwise docker-java is rejected by recent Docker and these tests silently skip. CI ([.github/workflows/ci.yml](.github/workflows/ci.yml)) fails on any skipped test.

### Multiple replicas (see docs/ARCHITECTURE.md §12)
Every service except simulator-service must stay correct with ≥ 2 replicas (`docker compose up --scale x=2`, later Kubernetes):
- `ClusterLock` (service-support, table `shop_locks`, lease-based like ShedLock): **every new `@Scheduled` job with side effects** goes through `lock.runIfFree(name, maxRun, minHold, task)` (minHold ≈ schedule period); startup seeding through `lock.runExclusively(name, maxRun, task)`. Take the lock outside any transaction (use `TransactionTemplate` inside the task).
- `OutboxRelay` publishes only on the leader holding lock `outbox-relay` (gauge `shop_outbox_relay_leader`); keep it that way — parallel relays duplicate and reorder events. It releases the lock in `SmartLifecycle.stop()` (phase `MAX_VALUE`, runs before Kafka listeners stop), not in `destroy()`: Docker SIGKILLed the JVM before bean destruction and takeover took a full lease. Compose sets `stop_grace_period: 30s` on Java services.
- `RedisClusterBroadcast` delivers received messages on one dedicated thread; Spring's default listener executor uses a new thread per message and reordered chat messages.
- In-memory push (SSE) must go through `ClusterBroadcast` (`shop.cluster.broadcast=redis` → Redis Pub/Sub; the service needs `spring-boot-starter-data-redis`, `REDIS_*` env and `management.health.redis.enabled=false`). In-memory state that must see *all* partitions (Dashboard) uses a per-instance group id `…#{@clusterInstance.id}` with no offset commits.
- Kafka Streams state dir is per hostname; Prometheus discovers replicas with `dns_sd_configs` — a new service needs an entry there **and** in the `shop:expected_service:info` list in `alerts.yml` (otherwise `ServiceDown` cannot fire). Gauges that count a shared table (outbox pending, tickets) are aggregated with `max by`, not `sum`.
- Nginx resolves the gateway at runtime (`NGINX_RESOLVER`, `GATEWAY_UPSTREAM`; `nginx.conf` is an envsubst template).

### Kubernetes (Helm chart, see docs/ARCHITECTURE.md §14)
- [deploy/helm/shop](deploy/helm/shop) deploys everything; every service is one entry under `services:` in `values.yaml` (`port`, `db`, `uses: [postgres|kafka|redis|smtp]`, `secretEnv`, `env`). A new service needs an entry there too — it drives the Deployment/Service, the gateway's `*_SERVICE_URL`, the database list and the NetworkPolicy labels (`shop.local/uses-<x>`).
- Local cluster: `bash deploy/local/k3d-up.sh` (k3d + helm; creates Secret `shop-secrets` from `.env`, imports compose-built images); `deploy/local/k3d-down.sh` deletes it. Stop the compose stack first (RAM).
- Pods must keep `enableServiceLinks: false` (otherwise K8s injects `REDIS_PORT=tcp://…`, which services read as `${REDIS_PORT}`). Probes hit `/actuator/health/liveness|readiness` on the management port (gateway 9080). Secrets come from an existing Secret, never from values.
- CI job `helm` runs `helm lint` + `kubeconform -strict`; lint alone missed a duplicated label key.

### CI/CD + GitOps (see [deploy/gitops/README.md](deploy/gitops/README.md), docs/ARCHITECTURE.md §15)
- One pipeline in `ci.yml`: tests/chart/config jobs + `images` (`docker buildx bake -f docker-bake.hcl` → `ghcr.io/<owner>/<repo>/<service>:sha-<7>`, amd64+arm64, SBOM/provenance; PRs build amd64 only, no push) → `scan` (Trivy: fixable CRITICAL fails; time-boxed exceptions in `.trivyignore.yaml`) → `deploy` (needs every job; bot commits `image.tag` into `deploy/gitops/envs/k3d/values.yaml`, skips if the env already runs a newer commit). Argo CD (`deploy/gitops/argocd-up.sh`, Application `apps/shop.yaml`, auto-sync + prune + selfHeal) rolls it out. Local `main` falls behind by those bot commits — pull first. Job `changes` skips images/scan/deploy unless the diff touches something inside an image (`services/`, `libs/`, `frontend/`, `docker/`, `pom.xml`, `docker-bake.hcl`, `.dockerignore`, `.trivyignore.yaml`) — extend that regex if images start depending on another path.
- Always pass `-f docker-bake.hcl`: without it bake also merges `docker-compose.yml`. Its service list must match `services:` in the chart (CI diffs them). Build stages use `--platform=$BUILDPLATFORM` so arm64 only emulates the thin runtime stage.
- Root `pom.xml` pins `tomcat.version` / `netty.version` / `bouncycastle.version` above Spring Boot's managed versions for CVE fixes — drop them once Boot manages newer ones. Spring Framework 6.2 CVEs fixed only in 7.x are accepted in `.trivyignore.yaml` (expires 2027-03-31 → Spring Boot 4 upgrade).
- Chart vs Argo CD: Postgres has `argocd.argoproj.io/sync-wave: "-1"`; `db-init` is an Argo `Sync` hook at wave -1 that waits for `pg_isready` (Argo would otherwise map `helm.sh/hook: pre-upgrade` to PreSync, which runs before Postgres exists on first sync). Secrets (`shop-secrets`, optional `ghcr-pull`) stay out of git; `k3d-up.sh` refuses to run once Argo CD manages the cluster.
- Service Deployments get `argocd.argoproj.io/sync-wave` batches from `rolloutBatchSize` (k3d env: 3). Keep liveness lenient (5 s × 6) and readiness fast: strict liveness made kubelet kill slow-but-alive JVMs during rollouts → cascading restarts. Every pod behind Traefik needs a `preStop` sleep (frontend lacked it → 502s). On the 10 GB single-node k3d cluster a rollout of all 19 JVMs still times out many requests (ARCHITECTURE §15) — don't claim zero downtime there. Never `k3d image import` while the full system runs: an OOM mid-import left corrupt layers that containerd reused.

### Resource tuning (see [docs/OPTIMIZATION.md](docs/OPTIMIZATION.md))
- Default `JAVA_OPTS` (Dockerfile, compose, `.env`) is tuned for a 15 GB dev machine: C1-only JIT (`TieredStopAtLevel=1`), shrinking heap, `MALLOC_ARENA_MAX=2`. Kafka heap 256m–768m with periodic G1 uncommit; Kafka UI capped at 256m. Measure before/after with a same-time control group when changing these — a freshly restarted JVM always looks smaller.
- `KafkaClientDefaultsEnvironmentPostProcessor` sets `spring.kafka.consumer.fetch-max-wait=5s` (env `KAFKA_FETCH_MAX_WAIT`): fewer idle fetches, no added latency because brokers answer as soon as data arrives.

### Analytics
`analytics-service` runs a Kafka Streams topology (`streams/AnalyticsTopology.java`: windowed revenue 1m/5m/1h, order spike & payment-failure alerts, status counts, top products, funnel, active users) writing to `analytics-events`. `AnalyticsEventsConsumer` updates in-memory `DashboardState` (restored from `dashboard_snapshot`, see 2.3) and upserts aggregate tables (`schema.sql`); `DashboardBroadcaster` pushes SSE throttled to ≤1/s. The dashboard never queries business tables. `KafkaMonitor` reports consumer lag via AdminClient.

### simulator-service
Not a domain service — an HTTP client (`ShopClient`) that drives realistic traffic through the gateway (virtual customers incl. reviews/Q&A and occasional "suspicious" big orders; staff bots for restocking, shipment processing via `/api/shipments`, and fraud review via `analyst@shop.local`). Controlled at `/admin/simulator` in the UI; disable autostart with `SIMULATOR_AUTOSTART=false`.

### Persistence & build details
- Schema is managed by **Flyway** (see docs/ARCHITECTURE.md §13): `services/<svc>/src/main/resources/db/migration/V<n>__<desc>.sql`, Hibernate only `ddl-auto: validate`. A schema change = new `V<n+1>__...sql` + entity change; never edit a released migration (checksum). SQL must run on PostgreSQL **and** H2 (tests run the migrations, then validate). Rolling updates run old + new versions on one schema: new columns nullable or with DEFAULT, rename/drop via expand–contract over releases. No CHECK constraints on enum columns (V1 drops Hibernate's old ones), so adding an enum value needs no migration.
- `V1__baseline.sql` files were generated from the entities and are idempotent (`IF NOT EXISTS`, FKs inline, Hibernate's `uk…` names for single-column uniques) because existing databases already had the tables; `FlywayDefaultsEnvironmentPostProcessor` sets `baseline-on-migrate` with **baseline version 0** — version 1 would skip V1 on a new DB where `SupportSchemaInitializer` had already created the outbox tables. Library tables (`outbox_events`, `processed_events`, `shop_locks`) stay in `SupportSchemaInitializer`.
- Tests: `shop.flyway.clean-before-migrate=true` + `spring.flyway.clean-disabled=false` (replaces `ddl-auto=create-drop`: clean + migrate per context).
- Databases are created by the idempotent [infra/postgres/init.sql](infra/postgres/init.sql) (`\gexec`), run both by initdb and by the compose `db-init` job on every `up` (so existing volumes get new DBs). A new service needs an entry there plus a `DB_URL` in docker-compose.
- All 17 DB services share one PostgreSQL: connection budget is `max_connections=200` (postgres `command` in compose) vs `DB_POOL_SIZE` (default 5, set via `SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE` in `x-service-env`) × number of services. Exceeding it shows up as `too many clients already` / "Unable to determine Dialect" at startup and 500s from the gateway.
- Every service POM sets `<finalName>app</finalName>`; the shared [docker/service.Dockerfile](docker/service.Dockerfile) builds the whole reactor once and copies `services/${SERVICE}/target/app.jar`. A new module must be added to the root `pom.xml` `<modules>` and to `docker-compose.yml`.
- Service ports: gateway 8080 (actuator on internal management port 9080), auth 8081, user 8082, product 8083, cart 8084, order 8085, inventory 8086, payment 8087, notification 8088, analytics 8089, simulator 8091, fraud 8092, loyalty 8093, shipping 8094, review 8095, promotion 8096, audit 8097, support 8098, recommendation 8099. A new service also needs a `dns_sd_configs` entry in [infra/prometheus/prometheus.yml](infra/prometheus/prometheus.yml) and a line in `shop:expected_service:info` ([alerts.yml](infra/prometheus/alerts.yml)). A new service also needs a `ServiceUrls` field, a route in `ApiGatewayApplication`, `AccessPolicy` rules (first matching `RoleRule` wins) and the URL env var on the gateway in docker-compose.

### Tests
- Integration tests use `@EmbeddedKafka(kraft = true)` + H2 in `MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE`, overriding properties in `@SpringBootTest(properties = ...)` (e.g. `shop.kafka.partitions=1`, `shop.outbox.poll-interval-ms=100`) and asserting async outcomes with Awaitility. See `OrderSagaIntegrationTest` as the template.
- Kafka Streams logic is tested with `TopologyTestDriver` (`AnalyticsTopologyTest`).
- Service-level tests without a broker (e.g. `FraudServiceTest`, `LoyaltyServiceTest`) call the `handle*Event` methods directly with `EventEnvelope.create(...)` and assert on `outbox_events` rows, using `spring.kafka.listener.auto-startup=false`, `shop.outbox.relay-enabled=false`, `shop.kafka.create-topics=false`.
- In `OrderSagaIntegrationTest`, orders need a `RiskAssessed` and a `PromotionApplied` event (`clearChecks(id)` = `lowRisk(id)` + `noPromotion(id)`) before they can reach `AWAITING_PAYMENT`.
- H2 rejects `VALUE` as a column name (hence `vouchers.discount_value`); SQL in `PromotionLedger`/`SupportSchemaInitializer` must run on both H2 and PostgreSQL.
- `FlashSaleScenario` is shared between `FlashSaleH2Test` and `FlashSalePostgresTest` (Testcontainers).
- Test IDs TC01–TC10 referenced in test Javadoc map to [docs/TESTING.md](docs/TESTING.md).

### Frontend
`frontend/src/api/client.ts` keeps the access token in memory only, refreshes it via the HttpOnly cookie (single-flight, one retry on 401) and exposes async `streamUrl()` for SSE; `hooks/useEventSource.ts` consumes SSE streams. Theming: `theme/ThemeContext.tsx` (light/dark/system, stored in localStorage `shop.theme`; `public/theme-init.js` sets `data-theme` before first paint because CSP forbids inline scripts), colour tokens on `:root` / `:root[data-theme='dark']` in `styles.css`, animated `theme/SkyBackground.tsx` (sun / stars + moon, CSS transform/opacity only, off under `prefers-reduced-motion`), `EChart` re-creates charts on theme change. Grid columns must be `minmax(0, 1fr)`, not `1fr` — horizontally scrolling strips otherwise widen the page. Sample product images are SVG illustrations in `public/products/<SKU>.svg` + `-2.svg` (served by Nginx; `SampleImageMigration` in product-service swaps old picsum URLs on startup). Pages split into `pages/shop` (customer) and `pages/admin` (staff, guarded by `components/Guards.tsx`). In Docker the app is served by Nginx ([frontend/nginx.conf](frontend/nginx.conf)) proxying `/api` to the gateway.
