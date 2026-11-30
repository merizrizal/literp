# Literp Manufacturing BOM API - OpenAPI Specification

This directory contains the published contract for bill-of-material (BOM)
definition and lifecycle operations.

## Files

- **manufacturing-bom.yaml** - OpenAPI 3.0.3 specification in YAML format
- **manufacturing-bom.json** - The canonically equal JSON representation
- **manufacturing-bom-README.md** - Contract and status notes

The YAML and JSON documents describe the same nine operations. The JSON asset
is kept synchronized with the YAML source and the application version (`0.0.1`).

## API status

`listBillsOfMaterial` and `getBillOfMaterial` are **implemented read-only
operations**. They return `200` on success, `404 RESOURCE_NOT_FOUND` for a
missing bill of material, and `400` for invalid filters or identifiers, all
after bearer authentication and the exact `manufacturing.bom.read` capability
check. `createBillOfMaterial` and `updateBillOfMaterial` are **implemented
draft writes**: create returns `201` (or the stored response for a same-key,
same-payload retry) and update returns `200`, after bearer authentication, the
human-principal and exact `manufacturing.bom.write` checks, and the draft and
product rules. `addBillOfMaterialLine`, `updateBillOfMaterialLine`, and
`removeBillOfMaterialLine` are **implemented draft line writes**: add returns
`201` (or the stored response for a same-key, same-payload retry), update
returns `200`, and remove returns `204`, after the same checks and the draft
and no-work-order rules. The two remaining mutation operations
(`activateBillOfMaterial` and `deprecateBillOfMaterial`) are **authenticated
placeholders**. Each returns `501 NOT_IMPLEMENTED` only after bearer
authentication and its capability and principal checks pass. No activation or
deprecation behavior and no success data is claimed for those two operations.
Later slices implement them behind the same routes.

## Operations

All paths are relative to `/api/v1`.

| Method | Path | operationId | Capability | Principal eligibility | Scope |
|---|---|---|---|---|---|
| GET | `/manufacturing/boms` | `listBillsOfMaterial` | `manufacturing.bom.read` | authenticated | organization-wide |
| POST | `/manufacturing/boms` | `createBillOfMaterial` | `manufacturing.bom.write` | human | organization-wide |
| GET | `/manufacturing/boms/{bomId}` | `getBillOfMaterial` | `manufacturing.bom.read` | authenticated | organization-wide |
| PUT | `/manufacturing/boms/{bomId}` | `updateBillOfMaterial` | `manufacturing.bom.write` | human | organization-wide |
| POST | `/manufacturing/boms/{bomId}/activate` | `activateBillOfMaterial` | `manufacturing.bom.write` | human | organization-wide |
| POST | `/manufacturing/boms/{bomId}/deprecate` | `deprecateBillOfMaterial` | `manufacturing.bom.write` | human | organization-wide |
| POST | `/manufacturing/boms/{bomId}/lines` | `addBillOfMaterialLine` | `manufacturing.bom.write` | human | organization-wide |
| PUT | `/manufacturing/boms/{bomId}/lines/{bomLineId}` | `updateBillOfMaterialLine` | `manufacturing.bom.write` | human | organization-wide |
| DELETE | `/manufacturing/boms/{bomId}/lines/{bomLineId}` | `removeBillOfMaterialLine` | `manufacturing.bom.write` | human | organization-wide |

Two capabilities are introduced: `manufacturing.bom.read` and
`manufacturing.bom.write`. A BOM is an organization-wide product definition, so
no location-scope handler is applied. Writes are human-only; reads are allowed
for human and service principals that hold the exact read capability.

## Intended behavior (not implemented in this slice)

These statements describe the approved target contract and are not yet
enforced by a handler:

- Create and add-line require a bounded `Idempotency-Key`. Activation and
  deprecation accept an optional key. Update and remove-line take none.
- `bomVersion` is a client-supplied positive integer, unique per product.
  Header edits are allowed only while a definition is `DRAFT`.
- `DEPRECATED` is terminal. There is no BOM delete and no reactivation.
- `componentSku` is derived by the server. Clients cannot submit it.
- `quantityPerUnit` is positive with at most three decimals; `scrapPercentage`
  is 0 through 100 with at most two decimals; `sequence` is positive.
- Product-type and base-UOM editing is not exposed through this API.

## Response and error contract

Successful resource responses use `{ "data": ... }`; list responses use
`{ "data": [...], "pagination": ... }`. Each of the two remaining mutation
operations (`activateBillOfMaterial` and `deprecateBillOfMaterial`) documents
`501 NOT_IMPLEMENTED` in the standard error envelope, for example:

```json
{
  "error": "Manufacturing BOM operation is not implemented",
  "errorCode": "NOT_IMPLEMENTED",
  "status": 501,
  "errorId": "550e8400-e29b-41d4-a716-446655440000"
}
```

Every response preserves `X-Request-ID`. Authentication failures use the
existing bearer challenge and error-envelope conventions.

## Bruno collection

The requests are under `../Literp` with sequence numbers 49 through 57:

- `Bom-Manufacturing-List.bru`
- `Bom-Get.bru`
- `Bom-Create.bru`
- `Bom-Update.bru`
- `Bom-Activate.bru`
- `Bom-Deprecate.bru`
- `Bom-Add-Line.bru`
- `Bom-Update-Line.bru`
- `Bom-Remove-Line.bru`

All requests use `auth: inherit`, contain no credential literal, and document
their HTTP method, path, and `operationId`. They use only the `{{bomId}}`,
`{{bomLineId}}`, and `{{productId}}` placeholders. Idempotency-Key values are
literal sample strings.

## Validation

From the repository root:

```bash
./gradlew test --tests com.literp.contract.ManufacturingBomContractTest
./gradlew test --tests com.literp.contract.OpenApiOperationIdRegistrationTest
./gradlew test --tests com.literp.verticle.AuthenticationHttpIntegrationTest
python scripts/verify_openapi_assets.py
```

The verifier checks that every OpenAPI YAML/JSON pair exists, matches the Gradle
application version, and is canonically equal. The contract test checks the nine
Bruno requests, the JSON twin's routes, and the `501` placeholder documentation.
The authenticated HTTP test covers anonymous, POS-only, read-only, human-write,
and service-principal cases through the production router.
