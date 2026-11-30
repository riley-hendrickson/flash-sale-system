# Flash Sale System

[![CI](https://github.com/riley-hendrickson/flash-sale-system/actions/workflows/ci.yaml/badge.svg)](https://github.com/riley-hendrickson/flash-sale-system/actions/workflows/ci.yaml)

A microservices backend for flash sales: limited stock, a burst of buyers, and a hard requirement that the system never sells more units than it has. Built with Spring Boot, Kafka, PostgreSQL, Redis and Keycloak, and runnable locally with a single `docker compose up`.

The stack ships fully observable out of the box: Prometheus metrics, structured logs in Loki, distributed traces in Tempo, and a Grafana dashboard with SLO alerts, all provisioned from files in this repo with no manual setup.

## Architecture

```mermaid
flowchart LR
    client([Client])
    kc[Keycloak<br/>:8084]
    order[order-service<br/>:8081]
    inv[inventory-service<br/>:8080]
    pay[payment-service<br/>:8082]
    notif[notification-service<br/>:8083]
    kafka[(Kafka<br/>order-events)]
    pg[(PostgreSQL)]
    redis[(Redis)]
    cfg[config-server<br/>:8888]
    cfgrepo[(flash-sale-system-config<br/>git repo)]

    client -- "1. get JWT" --> kc
    client -- "2. POST /orders + JWT" --> order
    order -- "reserve / return stock" --> inv
    order -- "charge" --> pay
    order -- "publish result" --> kafka
    kafka --> notif
    inv --> pg
    inv -. "cache reads" .-> redis
    cfgrepo --> cfg
    cfg -. "config at startup" .-> order & inv & pay & notif
```

| Service | Port | Responsibility | Backed by |
|---|---|---|---|
| `order-service` | 8081 | Entry point. Orchestrates reserve → pay → publish, and compensates on failure. JWT-protected. | Kafka (producer), Keycloak |
| `inventory-service` | 8080 | Product catalog and atomic stock reservation/return. | PostgreSQL (Flyway), Redis |
| `payment-service` | 8082 | Simulated payment processor with configurable failure rates. | — |
| `notification-service` | 8083 | Consumes order events asynchronously. | Kafka (consumer) |
| `config-server` | 8888 | Spring Cloud Config server backed by [flash-sale-system-config](https://github.com/riley-hendrickson/flash-sale-system-config). | Git |

### Telemetry

```mermaid
flowchart LR
    svcs[Spring services<br/>actuator :8085]
    docker[[Docker<br/>container stdout]]
    prom[(Prometheus<br/>:9090)]
    alloy[Alloy<br/>:12345]
    loki[(Loki<br/>:3100)]
    tempo[(Tempo<br/>:3200)]
    grafana[Grafana<br/>:3000]

    prom -- "scrape /actuator/prometheus" --> svcs
    svcs -- "ECS JSON logs" --> docker
    alloy -- "tail via Docker socket" --> docker
    alloy -- "push" --> loki
    svcs -- "OTLP traces" --> tempo
    grafana --> prom & loki & tempo
    prom -. "exemplar → trace" .-> tempo
    loki -. "traceId → trace" .-> tempo
    tempo -. "trace → logs" .-> loki
```

| Component | Port | Role |
|---|---|---|
| Grafana | 3000 | Dashboard, data source correlations, SLO alert rules |
| Prometheus | 9090 | Scrapes every service's management port every 15s; exemplar storage enabled |
| Loki | 3100 | Log store |
| Alloy | 12345 | Discovers containers through the Docker socket and ships their logs to Loki |
| Tempo | 3200 | Trace store; receives OTLP on 4317 (gRPC) and 4318 (HTTP) |

Every Spring service serves its actuator endpoints on a separate **management port, 8085**, inside the Compose network. They are published to the host as follows:

| Service | Actuator on host |
|---|---|
| `inventory-service` | http://localhost:9080/actuator |
| `order-service` | http://localhost:9081/actuator |
| `payment-service` | http://localhost:9082/actuator |
| `notification-service` | http://localhost:9083/actuator |
| `config-server` | http://localhost:9888/actuator |

## How an order flows

1. The client authenticates with Keycloak and calls `POST /orders` with a bearer token.
2. `order-service` asks `inventory-service` to **reserve** the requested quantity.
3. If the reservation succeeds, it asks `payment-service` to **charge** the order.
4. If payment fails for any reason, it **returns the reserved stock** to inventory (a compensating action).
5. Whatever the outcome, it **publishes an `OrderEvent`** to the `order-events` Kafka topic, which `notification-service` consumes.
6. The client gets a specific result code and HTTP status, e.g. `201 SUCCESS`, `409 INSUFFICIENT_STOCK`, `409 PAYMENT_FAILED`, `503 PAYMENT_SERVICE_UNAVAILABLE`.

Every step of this is visible afterwards as a single trace in Tempo spanning all four services (including the hop through Kafka), and as log lines in Loki carrying the same `orderId` and `traceId`.

## Design decisions

**No overselling, without locks.** Stock is reserved with a single conditional update:

```sql
UPDATE Product p SET p.quantity = p.quantity - :requested
WHERE p.id = :id AND p.quantity >= :requested
```

The check and the decrement happen in one atomic statement, so there is no read-then-write race window and no need for pessimistic locks or optimistic-lock retries. If zero rows are updated, the service distinguishes "not enough stock" from "no such product". `InventoryConcurrencyIT` proves this against real PostgreSQL: 50 threads released simultaneously race for 20 units, and exactly 20 succeed, 30 get `INSUFFICIENT_STOCK`, and the final quantity is 0.

**Compensation instead of distributed transactions.** Reserve and pay span two services, so there is no shared transaction. Instead, `order-service` undoes the reservation if payment fails, which is a lightweight, orchestrated saga.

**Resilient service-to-service calls.** Every outbound call from `order-service` is wrapped in Resilience4j `@Retry` and `@CircuitBreaker`. Failed calls are retried; a persistently failing dependency trips the breaker so orders fail fast with a `503` instead of piling up behind timeouts. Fallbacks map each failure mode to a specific result code rather than a generic 500.

**Asynchronous notifications.** Publishing to Kafka keeps notification work off the order's critical path. The order service doesn't know or care who consumes events.

**Read caching.** Product reads are cached in Redis with Spring's `@Cacheable`, keeping browse traffic off the database during a sale.

**Security at the edge.** `order-service` is an OAuth2 resource server that validates Keycloak-issued JWTs. Placing an order requires authentication; browsing does not.

**Centralized, refreshable config.** Service settings such as the discount rate and simulated payment failure rates live in a separate git-backed config repo served by Spring Cloud Config, so they can change without rebuilding images. `payment-service` holds its failure rates in a `@RefreshScope` bean, so a change pushed to the config repo takes effect when its `/actuator/refresh` endpoint is called, without a restart or redeploy.

**Observable by default.** Metrics, logs and traces are wired in through Spring Boot's built-in Micrometer and OpenTelemetry support rather than hand-rolled instrumentation, and every piece of the observability stack (data sources, dashboard, alert rules) is provisioned from version-controlled files. See [Observability](#observability).

## Observability

### Metrics

Each service uses Spring Boot Actuator with the Micrometer Prometheus registry, and Prometheus scrapes `/actuator/prometheus` on each service's management port.

- **HTTP timings, both directions.** Histograms are enabled for `http.server.requests` and `http.client.requests`, so p50/p95/p99 latency can be computed in PromQL. The `RestClient`s in `order-service` are built from Spring's auto-configured `RestClient.Builder`, which is what makes outgoing calls to inventory and payment show up as `http_client_requests_*` with a `client_name` tag.
- **Business outcomes.** `OrderMetrics` registers an `orders.processed` counter for every `OrderResults` value up front (so each series exists at zero before the first order) and increments it per order, tagged with `outcome`.
- **Resilience.** Resilience4j's Spring Boot 4 starter exports circuit-breaker state, rejected-call counts and retry results.
- **Common tags.** Every metric carries an `application` tag set from `spring.application.name`.

The scrape endpoint needs no credentials: in `order-service`, a dedicated filter chain (`ActuatorSecurityConfig`, ordered ahead of the main chain) matches only the health and Prometheus endpoints and permits them outright.

### Dashboard

Grafana provisions the **Flash-Sale_System** dashboard into a **Flash Sale** folder on startup. It is read-only in the UI because [`flash-sale-overview.json`](observability/grafana/provisioning/dashboards/flash-sale-overview.json) is the source of truth.

| Row | Panels |
|---|---|
| At a glance | Order rate, order error ratio, p99 order latency, services up |
| Order Traffic | Orders by outcome, latency percentiles (with exemplars that link to traces), requests by status, error ratio over time |
| Downstream | Outgoing-call p99 by downstream service, outgoing calls by service and outcome, payment-service observed failure ratio |
| Resilience | Circuit-breaker state, calls rejected by an open breaker, retries by result |

### Logs

Services log to the console as **ECS-format JSON** (`logging.structured.format.console: ecs`, set in the config repo). Alloy discovers running containers through the Docker socket, labels each stream with its Compose `service_name`, parses the JSON to promote `log.level` to a `level` label, and pushes the result to Loki.

Order logs use SLF4J's fluent API to attach structured fields (`productId`, `quantity`, `outcome`) instead of formatting them into the message, and `orderId` is put on the logging context (MDC) for the life of each request. `notification-service` sets it again inside its Kafka listener, because that code runs on a consumer thread, not the request thread that published the event. Because tracing is enabled, each line also carries `traceId` and `spanId`.

### Tracing

`order-service`, `inventory-service`, `payment-service` and `notification-service` use Spring Boot's OpenTelemetry starter and export spans over OTLP/HTTP to Tempo (`http://tempo:4318/v1/traces`), configured in the config repo. Sampling is set to `1.0`, which records every request. That suits a demo, but a production system would sample less.

Trace context propagates across REST calls automatically and across Kafka because observation is enabled on both the `KafkaTemplate` (producer) and the listener container (consumer), so one order produces one trace from the HTTP request through to the notification. `order-service` also tags its request span with `order.id`, so a trace can be found by business ID.

### Correlating signals

The Grafana data sources are linked, so you can move between metrics, traces and logs for the same request:

- **Metrics → traces:** exemplars on the latency panel link a slow data point to the trace that produced it.
- **Logs → traces:** Loki extracts `traceId` from each JSON log line as a link to the trace in Tempo.
- **Traces → logs:** from a span in Tempo, jump to the Loki lines containing that trace ID.

### SLOs and alerts

Two alert rules for `POST /orders` are provisioned in a `flash-sale-slo` group, evaluated every 30s:

| Alert | Fires when | For |
|---|---|---|
| Error Ratio | 5xx responses exceed **5%** of requests | 2 min |
| p99 Latency | p99 latency exceeds **1s** | 2 min |

Only server errors count against the error-ratio SLO. Expected business outcomes such as `409 INSUFFICIENT_STOCK` or `409 PAYMENT_FAILED` mean the system is working correctly, so they don't burn the error budget, while `5xx` results such as `503 PAYMENT_SERVICE_UNAVAILABLE` do.

No contact point is configured (the rules route to an `empty` receiver), so alerts appear in Grafana under **Alerting → Alert rules** rather than being sent anywhere.

## Tech stack

- **Java 21**, **Spring Boot 4.1** (Web, Data JPA, Kafka, Security / OAuth2 Resource Server, Cache, Actuator)
- **Spring Cloud Config** for centralized configuration
- **Resilience4j** for retries and circuit breakers
- **PostgreSQL 14** with **Flyway** migrations
- **Redis 7** for caching
- **Apache Kafka 4** in KRaft mode (no ZooKeeper)
- **Keycloak 26** for identity and JWT issuance
- **Micrometer** and **OpenTelemetry** for metrics and tracing instrumentation
- **Prometheus**, **Grafana**, **Loki**, **Grafana Alloy** and **Tempo** for metrics, dashboards and alerting, logs, log shipping, and traces
- **Docker Compose** for local orchestration
- **JUnit 5, Mockito, Testcontainers, EmbeddedKafka** for testing
- **GitHub Actions** for CI

## Getting started

### Prerequisites

- Docker with Docker Compose
- Java 21 is only needed to run tests outside Docker

### Run the stack

```bash
git clone https://github.com/riley-hendrickson/flash-sale-system.git
cd flash-sale-system
docker compose up --build
```

This starts 14 containers: the five Spring services, their infrastructure (PostgreSQL, Redis, Kafka, Keycloak) and the observability stack (Prometheus, Grafana, Loki, Alloy, Tempo). To keep the terminal readable, only the application services' output is attached, and they log at `WARN` except for the project's own `flashsalesystem` packages at `INFO`. The other containers are still running; check them with `docker compose ps`.

On first startup Keycloak imports the `flash-sale-realm` from [`keycloak/`](keycloak/), so there is no manual identity setup. The realm includes:

| | |
|---|---|
| Realm | `flash-sale-realm` |
| Client | `flash-sale-client` (public) |
| Demo user | `test` / `test` |
| Keycloak admin console | http://localhost:8084 (`admin` / `admin`) |
| Grafana | http://localhost:3000 (`admin` / `admin`) |

These credentials are for local development only.

### Try it out

The examples below use bash. On Windows, run them in Git Bash or WSL.

Browse products (no auth required). Product 1 is seeded with only **3 units** to make stock contention easy to see; products 2–6 have 10 each.

```bash
curl http://localhost:8080/inventory
```

Get an access token for the demo user:

```bash
TOKEN=$(curl -s -X POST http://localhost:8084/realms/flash-sale-realm/protocol/openid-connect/token \
  -d grant_type=password -d client_id=flash-sale-client -d username=test -d password=test \
  | sed -E 's/.*"access_token":"([^"]+)".*/\1/')
```

Place an order:

```bash
curl -i -X POST http://localhost:8081/orders \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"productId": 1, "quantity": 1, "orderId": "order-001", "amountDue": 99.99}'
```

Then watch the event arrive on the other side of Kafka (the output is ECS JSON):

```bash
docker logs -f notification-service
```

> **Expect failures, on purpose.** `payment-service` randomly fails a share of payments, at rates set in the config repo (`app.payment-failure-rate`, `app.processor-failure-rate`). You will see `PAYMENT_FAILED` responses, and after several processor errors the circuit breaker opens and orders return `503 PAYMENT_SERVICE_UNAVAILABLE` until it half-opens again. In each case the reserved stock is returned to inventory.

### Generate some traffic

A single order won't move the dashboard much. This places 50 orders across random products, which is enough to sell out stock, trip some payment failures and populate every panel:

```bash
for i in $(seq 1 50); do
  curl -s -o /dev/null -w "%{http_code}\n" -X POST http://localhost:8081/orders \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/json" \
    -d "{\"productId\": $((RANDOM % 6 + 1)), \"quantity\": 1, \"orderId\": \"load-$i\", \"amountDue\": 99.99}"
done
```

Access tokens expire after 5 minutes; if you start getting `401`s, fetch a new `TOKEN`.

### Explore in Grafana

Open http://localhost:3000 and go to **Dashboards → Flash Sale → Flash-Sale_System**. Then, in **Explore**:

Follow a single order through every service's logs (Loki):

```logql
{service_name=~".+"} | json | orderId="order-001"
```

Find its trace by order ID (Tempo, TraceQL):

```traceql
{ span.order.id = "order-001" }
```

From the trace you can jump to the matching logs, and from any log line you can jump back to the trace.

## API reference

| Method | Path | Service | Auth | Description |
|---|---|---|---|---|
| `POST` | `/orders` | order | JWT | Place an order. Body: `{productId, quantity, orderId, amountDue}` |
| `GET` | `/inventory` | inventory | — | List all products |
| `GET` | `/inventory/{productId}` | inventory | — | Get one product |
| `POST` | `/inventory/{productId}/reserve` | inventory | — | Reserve stock. Body: `{quantityRequested}` |
| `POST` | `/inventory/{productId}/return` | inventory | — | Return stock. Body: `{quantityReturned}` |
| `POST` | `/payments` | payment | — | Process a payment. Body: `{orderId, amountDue}` |

The reserve, return and payment endpoints are internal and are called by `order-service`; they are exposed on the host for local debugging.

Each service also exposes actuator endpoints on its management port (see [Telemetry](#telemetry) for host ports): `health` and `prometheus` on all five, plus `refresh` on `order-service` and `payment-service`.

## Testing

Each service is an independent Maven project. Run all of its tests (unit and integration) with:

```bash
cd inventory-service
./mvnw verify
```

`inventory-service` integration tests (`*IT.java`) start a real PostgreSQL container through Testcontainers, so Docker must be running. Kafka tests use an in-JVM embedded broker and need nothing extra.

| Area | Tests | What they cover |
|---|---|---|
| Concurrency | `InventoryConcurrencyIT` | 50 concurrent buyers for 20 units against real PostgreSQL: no overselling |
| Persistence | `ProductRepositoryIT` | Conditional reserve/return queries at the stock boundary and for missing products, against PostgreSQL |
| Resilience | `PaymentServiceClientCircuitBreakerTest`, `PaymentServiceClientRetryTest`, `InventoryServiceClientResilienceTest` | Breaker opens after repeated failures and rejects calls while open; retries run the configured number of attempts before falling back; an unreachable service maps to `SERVICE_UNAVAILABLE` |
| Messaging | `OrderServiceKafkaTest`, `OrderEventListenerTest` | Order events are published, serialized and deserialized correctly across services |
| Orchestration | `OrderServiceTest` | Every reserve/pay outcome, including stock compensation when payment fails |
| HTTP contracts | `*ControllerTest`, `*ServiceClientTest` | Status codes and error mapping on both sides of each REST call |

**CI** runs `./mvnw verify` for all five services in parallel as a GitHub Actions matrix on every push and pull request to `main`, and uploads test reports when a build fails.

## Project structure

```
flash-sale-system/
├── .github/workflows/ci.yaml   # CI: matrix build and test per service
├── config-server/              # Spring Cloud Config server
├── inventory-service/          # Catalog and stock reservation (PostgreSQL, Redis)
├── order-service/              # Order orchestration, JWT-secured entry point
├── payment-service/            # Simulated payment processor
├── notification-service/       # Kafka consumer for order events
├── keycloak/                   # Realm export, imported on first startup
├── observability/
│   ├── alloy/                  # Log discovery and shipping to Loki
│   ├── grafana/provisioning/
│   │   ├── alerting/           # SLO alert rules
│   │   ├── dashboards/         # Dashboard provider and dashboard JSON
│   │   └── datasources/        # Prometheus, Loki, Tempo and their correlations
│   ├── prometheus/             # Scrape config
│   └── tempo/                  # Trace storage and OTLP receivers
└── docker-compose.yaml         # Full local stack
```
