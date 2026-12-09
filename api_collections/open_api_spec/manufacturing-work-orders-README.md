# Literp Manufacturing Work Order API - OpenAPI Specification

This directory contains the published contract for work-order and production-run
operations (Task 05.5).

## Files

- **manufacturing-work-orders.yaml** - OpenAPI 3.0.3 specification in YAML format
- **manufacturing-work-orders.json** - The canonically equal JSON representation
- **manufacturing-work-orders-README.md** - Contract and status notes

The YAML and JSON documents describe the same ten operations. The JSON asset
is kept synchronized with the YAML source and the application version (`0.0.1`).

## API status: all ten operations implemented (Task 05.5 Chunks 3 to 7); Chunk 8 acceptance is documented in the plan

Four reads are implemented in Task 05.5 Chunk 3: `listWorkOrders`, `getWorkOrder`,
`listProductionRuns`, and `getProductionRun`. Each returns `200` with scoped data only
after the checks listed below, and performs no write. `planWorkOrder` is implemented in
Task 05.5 Chunk 4: it returns `201` with one new `PLANNED` work order (see
[Plan command](#plan-command-chunk-4)). `startWorkOrder` and `cancelWorkOrder` are
implemented in Task 05.5 Chunk 5: they return `200` (see
[Start and cancel commands](#start-and-cancel-commands-chunk-5)). `startProductionRun` is
implemented in Task 05.5 Chunk 6: it returns `201` with one new `IN_PROGRESS` run (see
[Run start](#run-start-chunk-6)). `completeProductionRun` and `completeWorkOrder` are implemented in
Task 05.5 Chunk 7: each returns `200` after the checks below (see
[Run completion and work-order closure](#run-completion-and-work-order-closure-chunk-7)). All six
writes are implemented, and none returns `501`.

The request order is fixed:

1. bearer authentication (`401 UNAUTHENTICATED` when absent or invalid);
2. the exact capability for the operation (`403 FORBIDDEN`);
3. principal eligibility (`403 FORBIDDEN`). Start and complete run require a human
   principal with `operator=true`; service principals and non-operator humans are
   refused;
4. location-grant presence (`403 FORBIDDEN` when the principal has no location
   grants);
5. for `planWorkOrder`, `startWorkOrder`, `cancelWorkOrder`, `startProductionRun`,
   `completeProductionRun`, and `completeWorkOrder`, the create, transition, or replay behavior
   in their sections; for the four reads, the SQL-scoped result described below.

Refusals and errors do not echo any path identifier, request body value, or principal value
into their response.

### Read scope

Reads apply the work-order location predicate in repository SQL, not only in the
gate. The gate refuses an empty grant set, and refuses a `locationId` filter outside
the grant set with `403`. A missing or out-of-scope work order, or a run whose
`(workOrderId, runId)` pair does not match, returns `404 RESOURCE_NOT_FOUND` with the
same body in both cases. Legacy rows (`api_contract_version IS NULL`) are readable
when in scope and report `recordOrigin` `LEGACY`. API rows report `API`.

### Plan command (Chunk 4)

`planWorkOrder` creates one `PLANNED` work order. After the gate checks above, and
before any SQL, it:

- requires a bounded `Idempotency-Key` (1 to 128 characters) and a body `locationId`
  in the grant set (`403` outside the grant, `400` when missing);
- rejects unknown fields, including a client-supplied `productId` or `status`; a
  `plannedQuantity` that is not a JSON string, is not a decimal with at most three
  fractional digits and nine whole digits, or is not strictly positive; a timestamp
  without an explicit offset; a `plannedEnd` that is not strictly after `plannedStart`;
  and `notes` longer than 2000 characters (`400 VALIDATION_ERROR`).

It then runs one transaction. It takes the bill-of-material graph advisory lock, locks
the bill of material (`404` when missing), and claims the command key in
`manufacturing_command_ledger` for the trusted organization, subject, issuer,
operation `planWorkOrder`, and target `work_order_collection`:

- the same key with the same payload replays the saved `201` body and writes nothing;
- the same key with a different payload returns `409 CONFLICT`;
- otherwise the bill of material must be `ACTIVE` with at least one line (`409`), the
  finished product must be an active `STOCK` product (`404` when missing, `409` when
  not eligible), and the location must be an active `PRODUCTION` location (`404` when
  missing, `409` when not eligible).

The order number comes from `work_order_number_seq`. The execution snapshot pins the
bill-of-material ID and version, the finished product ID and base UOM, and each
component line (line ID, component product ID, SKU, base UOM, quantity per unit, scrap
percentage, and sequence). It does not pin the `base_unit` text. The order, its
`PLANNED` event, and the saved response are written in the same transaction. Any
failure rolls back all of it, including the ledger claim, so a refused key can be
retried. Deprecating the bill of material later does not change the snapshot. A new
`PLANNED` order has no completed output, so its yield is `null` and its `planVariance`
is `-plannedQuantity`.

### Start and cancel commands (Chunk 5)

`startWorkOrder` and `cancelWorkOrder` change one parent work order. Each writes one
event and one command-ledger row in the same transaction. After the gate checks above,
and before any SQL, both require a bounded `Idempotency-Key` (1 to 128 characters).
`startWorkOrder` accepts only an absent body or an empty object. `cancelWorkOrder`
requires a `reason` that is nonblank after trimming and at most 500 characters, and
rejects any other field (`400 VALIDATION_ERROR`).

The order row is locked first, scoped to the trusted location grant in SQL. A missing
order and an order outside the grant both return `404 RESOURCE_NOT_FOUND` with the same
body. An empty grant returns `403`. The command key is then claimed in
`manufacturing_command_ledger` for the trusted organization, subject, issuer, operation
(`startWorkOrder` or `cancelWorkOrder`), and target (the work-order ID). The fingerprint
covers the operation name and, for cancel, the trimmed reason only. Then the graph
advisory lock is taken. For a start of a `PLANNED` order, the pinned bill of material,
finished product, and location are then locked and rechecked.

- The same key with the same fingerprint replays the saved `200` body and writes nothing.
  The response carries the current request ID.
- The same key with a different reason returns `409 CONFLICT`.
- A legacy order (`api_contract_version IS NULL`) is read-only. Start and cancel return
  `409` for a new key, including a repeat that would otherwise be a no-op, and write
  nothing.

Start:

- `PLANNED` order: the pinned bill of material must still be `ACTIVE` or `DEPRECATED`
  (`409` otherwise). Its ID, version, and product, and each component line (line ID,
  component product, quantity per unit, scrap percentage, and sequence), must match the
  execution snapshot. Any mismatch returns `409` and is treated as a corrupt definition.
  The finished product must be an active `STOCK` product, and the location an active
  `PRODUCTION` location (`409` when not eligible). The order becomes `IN_PROGRESS`, its
  actual start is set once, and a `STARTED` event records the starter. The snapshot is
  not rewritten.
- `IN_PROGRESS` order with a new key: the current state is returned with `200`, with no
  event and no recheck of mutable references.
- `CANCELLED` or `COMPLETED` order: `409`.

Cancel:

- `PLANNED` or `IN_PROGRESS` order with no production run: the order becomes `CANCELLED`
  with zero actual quantity, an actual end, the cancellation timestamp, the cancelling
  actor, and the stored reason. An actual start is kept: a `PLANNED` order has none, and an
  `IN_PROGRESS` order keeps its start. A `CANCELLED` event records the prior status.
  Cancellation does not recheck the bill of material, product, or location, so a later
  deactivation cannot strand planned work.
- An order with any production run: `409`. Cancellation after a run is not supported.
- A `CANCELLED` order with the same reason, under a new key: `200` with the current state
  and no event. A different reason: `409`.
- A `COMPLETED` order: `409`.

Neither command writes stock, reservation, payment, or movement rows, and neither creates
a production result. The `200` body is the work order, in the same shape as the read.

### Run start (Chunk 6)

`startProductionRun` opens the one execution run of an `IN_PROGRESS` work order. It writes
one production-run row, one `STARTED` run event, and one command-ledger row in the same
transaction, and returns `201` with `{ "data": <run> }`. After the gate checks above, and
before any SQL, it requires a bounded `Idempotency-Key` (1 to 128 characters) and accepts
only an absent body or an empty object (`400 VALIDATION_ERROR` otherwise). The principal
must be a human with `operator=true`; a service principal, with or without the flag, and a
non-operator human are refused with `403`.

The order row is locked first, scoped to the trusted location grant in SQL. A missing order
and an order outside the grant both return `404 RESOURCE_NOT_FOUND`, and an empty grant
returns `403`. The command key is then claimed for operation `startProductionRun` and the
work-order ID. Then the graph advisory lock is taken. For a new key only, the finished
product and the location are locked and rechecked. Run start reads no bill-of-material
definition and changes no work-order column.

- The same key with the same request replays the saved `201` run and writes nothing.
- A legacy order returns `409`. A `PLANNED`, `COMPLETED`, or `CANCELLED` order returns `409`.
- A second open run returns `409 CONFLICT`. An explicit count under the order lock refuses
  it, and the partial unique index `uq_production_run_one_open_per_work_order` is the
  backstop. Its violation maps to the same `409`, not to the planning number collision.
- An unusable pinned snapshot returns `409`.
- An inactive or wrong-type product or location returns `409`. Reads of the same order stay
  allowed.

The run starts `IN_PROGRESS` with zero output and zero scrap, `runDate` set to the UTC date
at start, and `operatorId` null. The starter is recorded from the trusted principal
(`startedBySubject` and `startedByIssuer`). No body field supplies an actor, and no legacy
label is used for attribution. The work order is not changed.

Run completion, run abort, and work-order completion are not part of this chunk. Completion
remains `501`. The run-recovery procedure that ADS W-2 requires before this chunk is accepted
is approved as follows:

- An abandoned run stays `IN_PROGRESS`. While it is open, it blocks new runs and cancellation.
- It is closed only through `completeProductionRun` (Chunk 7), recording the output and scrap
  quantities an authorized operator actually observed.
- No output is fabricated, and no run-abort, correction, or reopen endpoint exists.

### Placeholder scope limit

The two write placeholders check grant presence only. They do not query the database,
do not parse the request body, and do not verify that a specific work order or run is
within the caller's locations. Those predicates arrive with the implementing chunk:

- the work-order location predicate for `completeWorkOrder` and the `(workOrderId, runId)`
  pair predicate for `completeProductionRun` (Chunk 7).

Because a placeholder reveals no resource data, a `501` for a work-order identifier
in another location does not disclose existence or state.

## Run completion and work-order closure (Chunk 7)

`completeProductionRun` records the observed output and scrap of one `IN_PROGRESS` run and closes it.
Its body has exactly `outputQuantity` and `scrapQuantity`, each a JSON string that matches the published
decimal pattern: no leading zeros, at most nine whole digits, and at most three fractional digits. A JSON
number, a missing or extra field, and a zero attempted total return `400 VALIDATION_ERROR` before any write.
The parent work order must be `IN_PROGRESS`. A legacy record, or a total above `999999999.999`, returns `409`.
The same key with the same request replays the saved `200` body. A different result on a completed run
returns `409`. An identical result under a new key returns the run with no event. The completer is recorded
separately from the starter. A work-order and run pair that do not match returns `404`, and this holds for a
replay as well. A work order outside the caller's locations also returns `404`.

`completeWorkOrder` closes an `IN_PROGRESS` work order that has at least one `COMPLETED` run and no open run.
Its actual quantity is the sum of the completed good output, and its actual end is the completion time. The
body must be absent or an empty object. A `COMPLETED` order repeats with its current state and writes no event.
A `PLANNED` or `CANCELLED` order, a legacy order, an order with no completed run, and an order with an open run
return `409`. Cancellation is refused once a run exists (`409`), so a cancelled order never has a run. An
abandoned open run blocks closure and cancellation until `completeProductionRun` closes it.

Lock order (recorded in the code comments of each function): the scoped work-order row, then the command claim,
then, for runs, the run row. Neither command takes the graph lock or a BOM, product, or location row, because
completion reads none of them. An inactive product or location therefore does not block closure. New starts
stay blocked by inactive references.

Sales-order lock slot (ADS W-10): `planWorkOrder` currently takes the graph lock, the bill-of-material row, the
command claim, the finished-product row, and the location row, in that order, and then inserts the work order.
A future Task 05.6 / made-to-order sales-order lock is reserved to go after the graph lock and before the
work-order insert in `planWorkOrder`. Nothing implements it in Task 05.5: no sales-order row is read or locked,
and no sales-order link exists.

Each command writes one event (`COMPLETED`) and one command-ledger row in the same transaction. No stock,
reservation, payment, or material-consumption row is written.

## Operations

All paths are relative to `/api/v1`.

| Method | Path | operationId | Capability | Principal eligibility | Scope |
|---|---|---|---|---|---|
| GET | `/manufacturing/work-orders` | `listWorkOrders` | `manufacturing.work-order.read` | authenticated | authorized location set |
| POST | `/manufacturing/work-orders` | `planWorkOrder` | `manufacturing.work-order.plan` | authenticated | authorized location |
| GET | `/manufacturing/work-orders/{workOrderId}` | `getWorkOrder` | `manufacturing.work-order.read` | authenticated | work-order location |
| POST | `/manufacturing/work-orders/{workOrderId}/start` | `startWorkOrder` | `manufacturing.work-order.start` | authenticated | work-order location |
| POST | `/manufacturing/work-orders/{workOrderId}/complete` | `completeWorkOrder` | `manufacturing.work-order.complete` | authenticated | work-order location |
| POST | `/manufacturing/work-orders/{workOrderId}/cancel` | `cancelWorkOrder` | `manufacturing.work-order.cancel` | authenticated | work-order location |
| GET | `/manufacturing/work-orders/{workOrderId}/runs` | `listProductionRuns` | `manufacturing.production-run.read` | authenticated | work-order location |
| GET | `/manufacturing/work-orders/{workOrderId}/runs/{runId}` | `getProductionRun` | `manufacturing.production-run.read` | authenticated | production-run location (through its parent) |
| POST | `/manufacturing/work-orders/{workOrderId}/runs` | `startProductionRun` | `manufacturing.production-run.start` | human operator | work-order location |
| POST | `/manufacturing/work-orders/{workOrderId}/runs/{runId}/complete` | `completeProductionRun` | `manufacturing.production-run.complete` | human operator | production-run location (through its parent) |

Four capabilities are introduced: `manufacturing.work-order.read`,
`manufacturing.work-order.plan`, `manufacturing.work-order.start`,
`manufacturing.work-order.complete`, `manufacturing.work-order.cancel`,
`manufacturing.production-run.read`, `manufacturing.production-run.start`, and
`manufacturing.production-run.complete`. The human-operator eligibility is a new
principal eligibility: `principalKind` must be `HUMAN` and `operator` must be
`true`. It does not change any existing eligibility.

## Contract rules

- Every write requires a bounded `Idempotency-Key` (1 to 128 characters). This is
  six writes: `planWorkOrder`, `startWorkOrder`, `completeWorkOrder`,
  `cancelWorkOrder`, `startProductionRun`, and `completeProductionRun`.
- `planWorkOrder` takes `bomId`, `locationId`, `plannedQuantity`, `plannedStart`,
  and `plannedEnd`, with optional `notes` (at most 2000 characters). The finished
  product is derived from the bill of material and is not accepted.
- Quantities are JSON strings holding exact decimals, with at most three
  fractional digits, through `999999999.999`. A planned quantity must be strictly
  positive. Output and scrap quantities must be nonnegative with a strictly
  positive sum. The pattern in the schema enforces the scale; the planning command
  enforces positivity and the range before any SQL. The completion command enforces the
  output and scrap rules before any SQL write.
- Wire form of quantities (accepted by the maintainer, 2026-12-09): quantities are sent
  as JSON strings in the `DecimalQuantity` pattern and are returned as JSON numbers. Values
  have at most 12 significant digits (9 whole, 3 fractional), so they round-trip through a
  double. The scale and trailing zeros of a number in a response are not part of the contract.
- Timestamps are RFC 3339 with an explicit offset and are normalized to UTC.
  `plannedEnd` must be strictly after `plannedStart`; equal times are refused.
- `cancelWorkOrder` requires a nonblank `reason` of at most 500 characters.
- `startWorkOrder`, `completeWorkOrder`, and `startProductionRun` take an optional
  body. An empty object is canonical, and no property is accepted.
- `completeProductionRun` takes `outputQuantity` and `scrapQuantity` only.
- List endpoints take `page` (default `0`, minimum `0`) and `size` (default `20`,
  range `1` to `100`). Work orders sort by `workOrderNumber`, `plannedStart`, or
  `status` (default `workOrderNumber,asc`). Runs sort by `runDate` or `status`
  (default `runDate,asc`). The identifier breaks ties. Out-of-range or unsupported
  values return `400 VALIDATION_ERROR` before any SQL.

## Response and error contract

Reads return `{ "data": ... }` for one item and `{ "data": [...], "pagination": {...} }`
for a list. Quantities and yield are JSON numbers, as in the BOM read API. They are
computed in exact `BigDecimal` with explicit scale and rounded HALF_UP. Timestamps are
UTC RFC 3339 with a `Z` suffix. Yield is weighted from totals over completed runs,
not averaged from run percentages.

The plan command returns `201`, and the start and cancel commands return `200`, each with
`{ "data": <work order> }`. The run-start command returns `201` with `{ "data": <run> }`.
Their refusals use the standard error envelope with `VALIDATION_ERROR`, `FORBIDDEN`,
`RESOURCE_NOT_FOUND`, or `CONFLICT`. The completion commands return `200` with `{ "data": <run> }`
and `{ "data": <work order> }` respectively.

Every response preserves `X-Request-ID`. Authentication failures use the existing
bearer challenge and error-envelope conventions.

## Bruno collection

The requests are under `../Literp` with sequence numbers 58 through 67:

- `WorkOrder-List.bru`
- `WorkOrder-Plan.bru`
- `WorkOrder-Get.bru`
- `WorkOrder-Start.bru`
- `WorkOrder-Complete.bru`
- `WorkOrder-Cancel.bru`
- `ProductionRun-List.bru`
- `ProductionRun-Get.bru`
- `ProductionRun-Start.bru`
- `ProductionRun-Complete.bru`

All requests use `auth: inherit`, contain no credential literal, and document
their HTTP method, path, `operationId`, and status (`Implemented read` for the four
reads; `Implemented command` for `planWorkOrder`, `startWorkOrder`, `cancelWorkOrder`, and
`startProductionRun`, `completeWorkOrder`, and `completeProductionRun`). They use only the
`{{workOrderId}}`, `{{runId}}`, `{{bomId}}`, and `{{locationId}}` placeholders.
Idempotency-Key values are literal sample strings.

## Validation

From the repository root:

```bash
./gradlew test --tests com.literp.contract.ManufacturingWorkOrderContractTest
./gradlew test --tests com.literp.contract.OpenApiOperationIdRegistrationTest
./gradlew test --tests com.literp.security.SecurityPolicyTest
./gradlew test --tests com.literp.verticle.ManufacturingWorkOrderHttpIntegrationTest
./gradlew test --tests com.literp.repository.ManufacturingWorkOrderRepositoryTest
python scripts/verify_openapi_assets.py
```

The verifier checks that every OpenAPI YAML/JSON pair exists, matches the Gradle
application version, and is canonically equal. The contract test checks the ten
Bruno requests and the JSON twin's routes. The four reads document `200`, `400`,
`401`, and `403` (plus `404` where a resource can be missing), and no `501`.
`planWorkOrder` documents `201`, `400`, `401`, `403`, `404`, and `409`, and no `501`.
`startWorkOrder` and `cancelWorkOrder` document `200`, `400`, `401`, `403`, `404`, and
`409`, and no `501`. `startProductionRun` documents `201`, `400`, `401`, `403`, `404`, and
`409`, and no `501`. `completeProductionRun` and `completeWorkOrder` document `200`, `400`, `401`,
`403`, `404`, and `409`, and no `501`. The HTTP test covers anonymous, wrong-capability, no-grant, operator-eligibility,
and missing-key cases for all ten operations through the production router. Those cases do
not use the database.

The read-behavior, plan, start, cancel, run-start, and completion HTTP tests and
`ManufacturingWorkOrderRepositoryTest` need the confirmed disposable
`literp_task055_<UTC14>` database in both `LITERP_TEST_PG_DATABASE` and `LITERP_PG_DATABASE`.
Without it they skip with a reason. A skip is not acceptance. The repository tests
include two-connection races for run start, run completion, and work-order closure. Each race
asserts the invariant that holds in every interleaving. A barrier releases both calls together
but does not force an interleaving.
