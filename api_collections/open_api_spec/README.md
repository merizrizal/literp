# Literp OpenAPI Specifications

This directory contains comprehensive OpenAPI 3.0 specifications for the **Literp** lightweight ERP system. Each specification provides CRUD operations for different modules of the system.

## Available APIs

### 1. Product Catalog API
**Location:** `product-catalog.yaml` / `product-catalog.json`

Manage products, variants, and units of measure—the foundation of the inventory system.

**Resources:**
- Unit of Measure - Standardize measurement units (EA, KG, LTR, etc.)
- Product - Core product catalog with STOCK/SERVICE types
- Product Variant - Manage product variants (sizes, colors, etc.)

**Documentation:** See [product-catalog-README.md](product-catalog-README.md) for detailed information.

**Features:**
- Immutable SKU enforcement
- Extensible metadata via JSONB
- Soft-delete via active flag
- Multi-location support

---

### 2. Inventory Location API
**Location:** `locations.yaml` / `locations.json`

Manage physical warehouse, store, and production locations across your multi-location inventory system.

**Resources:**
- Location - Warehouses, retail stores, production facilities

**Documentation:** See [locations-README.md](locations-README.md) for detailed information.

**Features:**
- Three location types: WAREHOUSE, STORE, PRODUCTION
- Flexible address storage via JSONB
- Code-based lookup endpoint
- Referential integrity support

---

### 3. Order Process API
**Location:** `order-process.yaml` / `order-process.json`

Manage POS order lifecycle from draft to confirmation, payment capture, fulfillment, and cancellation.

**Resources:**
- Order Process - Sales order flow, line management, reservation lifecycle, payment capture, and fulfillment commands

**Documentation:** See [order-process-README.md](order-process-README.md) for detailed information.

**Features:**
- Draft -> confirm -> fulfill state flow
- Reservation creation on confirmation
- Payment capture command
- Inventory movement write on fulfillment
- Cancellation guardrails

---

### 4. POS Operations API
**Location:** `pos-operations.yaml` / `pos-operations.json`

Publish the authenticated contract for POS terminals, shifts, and receipt
lookup. The eight terminal and shift operations are implemented. The two receipt
lookup operations remain safe authenticated placeholders that return
`501 NOT_IMPLEMENTED`; receipt generation and refunds are not exposed.

**Documentation:** See [pos-operations-README.md](pos-operations-README.md) for contract and publication details.

**Features:**
- Location-scoped terminal and receipt contract
- Human-principal eligibility for shift opening and closing
- Bounded balances, currency, pagination, and idempotency inputs
- Receipt generation and refunds intentionally not exposed

---

### 5. Manufacturing BOM API
**Location:** `manufacturing-bom.yaml` / `manufacturing-bom.json`

Publish the authenticated contract for bill-of-material definition and lifecycle
operations. All nine operations are implemented: the list and detail reads
(`200`, `404` for a missing BOM, `400` for invalid input), create and draft
update (`201` and `200`), the three draft line operations (add `201`, update
`200`, remove `204`), and the two repeat-safe lifecycle writes (activate and
deprecate, each `200`). No BOM operation returns `501`.

**Documentation:** See [manufacturing-bom-README.md](manufacturing-bom-README.md) for contract and status details.

**Features:**
- Organization-wide scope with no location filter
- Human-only writes; reads require the exact `manufacturing.bom.read` capability
- Client-supplied positive versions and DRAFT-only header edits (intended)
- Server-owned component SKU snapshots; no client actor or status fields

---

## Quick Start

### View the Specs
Each API has both YAML and JSON versions for flexibility:

```bash
# YAML format (human-readable)
cat product-catalog.yaml
cat locations.yaml
cat order-process.yaml
cat pos-operations.yaml

# JSON format (tool-compatible)
cat product-catalog.json
cat locations.json
cat order-process.json
cat pos-operations.json
```

### Using with Swagger UI
```bash
docker run -p 8000:8080 \
  -e SWAGGER_JSON=/spec/product-catalog.yaml \
  -v $(pwd):/spec \
  swaggerapi/swagger-ui
```

Then visit: http://localhost:8000

### Using with Postman
1. Open Postman
2. Click `Import` → Select `File`
3. Choose any `.json` file from this directory
4. Collections and environment will be available for testing

### Using with ReDoc (Beautiful Documentation)
```bash
docker run -p 8000:80 \
  -e SPEC_URL=/spec/product-catalog.yaml \
  -v $(pwd):/spec \
  redoc
```

Then visit: http://localhost:8000

### Generate Client/Server Code
Use OpenAPI Generator to create code in your preferred language:

```bash
# Generate TypeScript client
openapi-generator-cli generate \
  -i product-catalog.yaml \
  -g typescript-axios \
  -o src/generated/typescript-client

# Generate TypeScript client from order process spec
openapi-generator-cli generate \
  -i order-process.yaml \
  -g typescript-axios \
  -o src/generated/order-process-client

# Generate Java Spring Boot server
openapi-generator-cli generate \
  -i product-catalog.yaml \
  -g java-spring \
  -o src/generated/server
```

## API Organization

All APIs follow a consistent design:

### Base URL
- **Development:** `http://localhost:8010/api/v1`
- **Production:** `https://api.literp.example.com/api/v1`

### Response Format
The OpenAPI contracts describe a normalized envelope:

```json
{
  "data": { ... },
  "pagination": { "page": 0, "size": 20, "total": 100, ... }
}
```

Master-data handlers now follow this shape. List endpoints return top-level
`data` and `pagination`; create/get/update endpoints return a top-level `data`
resource. Order-process list endpoints still use the older outer `data` wrapper
and should be normalized in the order/inventory phase.

### Error Format
The current handlers return error responses in this shape:

```json
{
  "error": "Human-readable message",
  "errorCode": "VALIDATION_ERROR",
  "status": 400,
  "errorId": "uuid"
}
```

### HTTP Status Codes
- **200** - OK (GET, PUT successful)
- **201** - Created (POST successful)
- **204** - No Content (DELETE successful)
- **400** - Bad Request (validation error)
- **401** - Unauthenticated (missing or invalid bearer credential)
- **403** - Forbidden (organization, capability, or resource-scope denial)
- **404** - Not Found (resource doesn't exist; scoped order denials are indistinguishable)
- **409** - Conflict (duplicate, referential conflict)
- **500** - Server Error (unexpected error)
- **501** - Not Implemented (authenticated POS receipt-lookup placeholders only)

## Design Principles

All Literp APIs adhere to these core principles:

### 1. Immutable Keys
- Codes and SKUs cannot be modified once created
- Ensures referential integrity across systems
- Historical references remain valid

### 2. Soft Deletes
- Products and product variants are deactivated via `active`
- Unit of Measure and Location delete endpoints hard-delete rows
- Hard deletes return `409` when existing rows still reference the resource
- Preserves historical audit trails
- Prevents breaking existing references

### 3. Extensibility
- JSONB fields for flexible attributes
- Schema evolution without migrations
- Future-proof data structures

### 4. Multi-Location First
- All inventory operations location-aware
- Support for warehouses, stores, production
- Seamless transfers between locations

### 5. Pagination & Filtering
- All list endpoints support pagination
- Rich filtering capabilities
- Sortable results

## Database Alignment

The specs are aligned with the database model defined in:
- `./python/database/migration/alembic/versions/314b57a8dd0f_00_initial_migration.py`

The master-data specs are synchronized with the implemented catalog and
location handlers.

## Upcoming APIs

The following APIs are planned for future implementation:

- **Work Order API** - Manage manufacturing orders
- **Production Run API** - Track production batches

## Security

All 62 business operations (62 implemented, including four Task 05.5 work-order and production-run reads, the Task 05.5 Chunk 4 `planWorkOrder` command, the Task 05.5 Chunk 5 `startWorkOrder` and `cancelWorkOrder` commands, the Task 05.5 Chunk 6 `startProductionRun` command, and the Task 05.5 Chunk 7 `completeProductionRun` and `completeWorkOrder` commands; no Task 05.5 write returns 501 NOT_IMPLEMENTED) require an OAuth 2.0 bearer access token. The
runtime verifies RS256 signatures against a locally provisioned public JWKS and
checks the exact issuer, audience, token lifetime, organization, capability,
and applicable location/resource scope. The OpenAPI bundles declare this with
the `bearerAuth` security requirement and document the shared 401/403 error
responses.

`GET /` and `GET /health/live` are explicit public probes outside these API
bundles. Metrics and readiness/database-health routes require an authorized
operator or service principal. Provider and deployment acceptance remains
pending; see [AUTHENTICATION_BASELINE.md](../../docs/knowledge/AUTHENTICATION_BASELINE.md).

CORS support and input validation remain application concerns.

## Contributing

When adding new APIs:

1. Create OAS 3.0 spec (YAML + JSON)
2. Follow naming convention: `{resource-name}.yaml/json`
3. Add comprehensive README: `{resource-name}-README.md`
4. Document with examples and error cases
5. Update this main README with new API reference

## Related Documentation

- [PROJECT_OVERVIEW.md](../../docs/knowledge/PROJECT_OVERVIEW.md) - System vision and goals
- [MODEL_DESIGN.md](../../docs/knowledge/MODEL_DESIGN.md) - Complete database schema
- [DATABASE_MIGRATION](../../python/database/migration/) - Migration files
- [PROJECT_OVERVIEW.md](../../docs/knowledge/PROJECT_OVERVIEW.md) - System architecture and product vision

## Support

For questions or issues with the OpenAPI specs:

1. Check the specific API README (e.g., `product-catalog-README.md`)
2. Review the MODEL_DESIGN.md for schema details
3. Validate specs using: `openapi-cli validate spec.yaml`

---

**Last Updated:** 2026-06-04
**OpenAPI Version:** 3.0.3
**Literp Version:** 1.0.0
