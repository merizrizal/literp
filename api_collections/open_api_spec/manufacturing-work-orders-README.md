# Literp Manufacturing Work Order API - OpenAPI Specification

This directory contains the published contract for work-order and production-run
operations (Task 05.5).

## Files

- **manufacturing-work-orders.yaml** - OpenAPI 3.0.3 specification in YAML format
- **manufacturing-work-orders.json** - The canonically equal JSON representation
- **manufacturing-work-orders-README.md** - Contract and status notes

The YAML and JSON documents describe the same ten operations. The JSON asset
is kept synchronized with the YAML source and the application version (`0.0.1`).

## API status: Chunk 4 plan command, Chunk 3 reads, and five placeholders

Four reads are implemented in Task 05.5 Chunk 3: `listWorkOrders`, `getWorkOrder`,
`listProductionRuns`, and `getProductionRun`. Each returns `200` with scoped data only
after the checks listed below, and performs no write. `planWorkOrder` is implemented in
Task 05.5 Chunk 4: it returns `201` with one new `PLANNED` work order (see
[Plan command](#plan-command-chunk-4)). The five other write operations are still
**placeholders**: each returns `501 NOT_IMPLEMENTED` only after those checks, persists
nothing, reserves no `Idempotency-Key`, writes no event or ledger row, and returns no
success response.

The request order is fixed:

1. bearer authentication (`401 UNAUTHENTICATED` when absent or invalid);
2. the exact capability for the operation (`403 FORBIDDEN`);
3. principal eligibility (`403 FORBIDDEN`). Start and complete run require a human
   principal with `operator=true`; service principals and non-operator humans are
   refused;
4. location-grant presence (`403 FORBIDDEN` when the principal has no location
   grants);
5. for the five write placeholders, `501 NOT_IMPLEMENTED` with the standard error
   envelope; for `planWorkOrder`, the create-or-replay behavior in the plan section;
   for the four reads, the SQL-scoped result described below.

The placeholder does not echo any path identifier, request body value, or
principal value into its response.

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

### Placeholder scope limit

The five write placeholders check grant presence only. They do not query the database,
do not parse the request body, and do not verify that a specific work order or run is
within the caller's locations. Those predicates arrive with the implementing chunks:

- the work-order location predicate for lifecycle writes (Chunk 5 onward);
- the `(workOrderId, runId)` pair predicate for run writes (Chunk 6 onward).

Because a placeholder reveals no resource data, a `501` for a work-order identifier
in another location does not disclose existence or state.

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

## Contract rules recorded for the implementing chunks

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
  enforces positivity and the range before any SQL. The output and scrap rules are
  enforced when those operations are implemented.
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

The plan command returns `201` with `{ "data": <work order> }`. Its refusals use the
standard error envelope with `VALIDATION_ERROR`, `FORBIDDEN`, `RESOURCE_NOT_FOUND`, or
`CONFLICT`. Write placeholder responses use the same envelope:

```json
{
  "error": "Manufacturing work-order operation is not implemented",
  "errorCode": "NOT_IMPLEMENTED",
  "status": 501,
  "errorId": "550e8400-e29b-41d4-a716-446655440000"
}
```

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
reads; `Implemented command` for `planWorkOrder`; `501` placeholder for the five other
writes). They use only the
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
The other five writes document `400`, `401`, `403`, and `501`, and no `2xx`. The HTTP
test covers anonymous, wrong-capability, no-grant, operator-eligibility, and missing-key
cases for all ten operations through the production router. Those cases do not use the
database.

The read-behavior and plan HTTP tests and `ManufacturingWorkOrderRepositoryTest` need the
confirmed disposable `literp_task055_<UTC14>` database in both `LITERP_TEST_PG_DATABASE`
and `LITERP_PG_DATABASE`. Without it they skip with a reason. A skip is not acceptance.
