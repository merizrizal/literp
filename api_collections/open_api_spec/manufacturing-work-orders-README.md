# Literp Manufacturing Work Order API - OpenAPI Specification

This directory contains the published contract for work-order and production-run
operations (Task 05.5).

## Files

- **manufacturing-work-orders.yaml** - OpenAPI 3.0.3 specification in YAML format
- **manufacturing-work-orders.json** - The canonically equal JSON representation
- **manufacturing-work-orders-README.md** - Contract and status notes

The YAML and JSON documents describe the same ten operations. The JSON asset
is kept synchronized with the YAML source and the application version (`0.0.1`).

## API status: Chunk 1 placeholders

All ten operations are **placeholders** in Task 05.5 Chunk 1. Each returns
`501 NOT_IMPLEMENTED` only after the checks listed below. No operation persists
data, reserves an `Idempotency-Key`, writes an event or ledger row, or returns a
success response. No documented `2xx` response exists yet.

The request order is fixed:

1. bearer authentication (`401 UNAUTHENTICATED` when absent or invalid);
2. the exact capability for the operation (`403 FORBIDDEN`);
3. principal eligibility (`403 FORBIDDEN`). Start and complete run require a human
   principal with `operator=true`; service principals and non-operator humans are
   refused;
4. location-grant presence (`403 FORBIDDEN` when the principal has no location
   grants);
5. the placeholder `501 NOT_IMPLEMENTED`, with the standard error envelope.

The placeholder does not echo any path identifier, request body value, or
principal value into its response.

### Placeholder scope limit

Chunk 1 checks grant presence only. It does not query the database, does not parse
the request body, and does not verify that a specific work order or run is within
the caller's locations. The following predicates arrive with the implementing
chunks:

- the work-order location predicate in SQL (Chunk 3 for reads, Chunk 5 onward for
  lifecycle writes);
- the `locationId` check in the planning body (Chunk 4);
- the `(workOrderId, runId)` pair predicate through the parent work order (Chunk 6
  onward).

Because the placeholder reveals no resource data, a `501` for a work-order
identifier in another location does not disclose existence or state.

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
  positive sum. The pattern in the schema enforces the scale; the handler enforces
  positivity and the sum when the operations are implemented.
- Timestamps are RFC 3339 with an explicit offset and are normalized to UTC.
  `plannedEnd` must not precede `plannedStart`.
- `cancelWorkOrder` requires a nonblank `reason` of at most 500 characters.
- `startWorkOrder`, `completeWorkOrder`, and `startProductionRun` take an optional
  body. An empty object is canonical, and no property is accepted.
- `completeProductionRun` takes `outputQuantity` and `scrapQuantity` only.
- List endpoints take `page` (default `0`, minimum `0`) and `size` (default `20`,
  range `1` to `100`). Sorting is not part of Chunk 1.

## Response and error contract

Placeholder responses use the standard error envelope:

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
their HTTP method, path, `operationId`, and placeholder status. They use only the
`{{workOrderId}}`, `{{runId}}`, `{{bomId}}`, and `{{locationId}}` placeholders.
Idempotency-Key values are literal sample strings.

## Validation

From the repository root:

```bash
./gradlew test --tests com.literp.contract.ManufacturingWorkOrderContractTest
./gradlew test --tests com.literp.contract.OpenApiOperationIdRegistrationTest
./gradlew test --tests com.literp.security.SecurityPolicyTest
./gradlew test --tests com.literp.verticle.ManufacturingWorkOrderHttpIntegrationTest
python scripts/verify_openapi_assets.py
```

The verifier checks that every OpenAPI YAML/JSON pair exists, matches the Gradle
application version, and is canonically equal. The contract test checks the ten
Bruno requests and the JSON twin's routes. It also checks that every operation
documents `400`, `401`, `403`, and `501`, and that no operation documents a `2xx`
response. The placeholder HTTP test covers anonymous, wrong-capability,
no-grant, operator-eligibility, and missing-key cases through the production
router. It does not use the database.
