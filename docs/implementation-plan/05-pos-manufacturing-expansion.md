# 05. POS And Manufacturing Expansion

## Goal

Expose the POS and manufacturing capabilities that are already anticipated by
the schema without turning POS into the center of the core domain model.

## Scope

This phase covers POS terminals, shifts, receipts, refunds, BOMs, work orders,
production runs, material consumption, production output, and inventory
movements created by manufacturing operations.

## Entry Gate

- [x] The accepted [security sequencing decision](../knowledge/SECURITY_SEQUENCING.md) is implemented through 05.0 before POS and manufacturing expansion begins, under the maintainer-approved deferred-deployment exception in [`AUTHENTICATION_BASELINE.md`](../knowledge/AUTHENTICATION_BASELINE.md)
- [x] Phase 04 project structure gate is recorded complete; 04.6 is accepted and complete, while unrelated Phase 04 closure criteria remain separately tracked
- [x] Backend package layout is confirmed by the accepted [project structure decision](../knowledge/PROJECT_STRUCTURE_DECISION.md) before POS and manufacturing handlers, services, and repositories are added
- [x] API asset layout is confirmed by the accepted [project structure decision](../knowledge/PROJECT_STRUCTURE_DECISION.md) before new POS and manufacturing OpenAPI and Bruno files are added

### Accepted Layout Guidance

The accepted [project structure decision](../knowledge/PROJECT_STRUCTURE_DECISION.md) retains the current layer-based backend layout and `api_collections` asset roots through Phase 05. Catalog, location, and order remain in their existing layers; inventory remains with order-process behavior.

When concrete POS or manufacturing behavior is added, it follows the existing Kotlin handler/repository/service layers. Proposed `service/pos` and `service/manufacturing` Java proxy groups are created only when concrete proxy services require confirmed codegen contracts. New OpenAPI YAML/JSON pairs and Bruno requests remain in their current roots and update their loader, verifier, test, documentation, and CI consumers in the same feature slice.

## Current Completed Work

### POS Data Foundation

- [x] `pos_terminal` table exists
- [x] `pos_shift` table exists
- [x] `receipt` table exists
- [x] seed data includes POS terminal
- [x] seed data includes POS shift
- [x] seed data includes receipt
- [x] simulated seed data includes additional POS shifts and receipts

### Manufacturing Data Foundation

- [x] `bill_of_material` table exists
- [x] `bom_line` table exists
- [x] `work_order` table exists
- [x] `production_run` table exists
- [x] seed data includes a BOM for the signature latte product
- [x] seed data includes BOM lines for raw materials and packaging
- [x] seed data includes completed and planned work orders
- [x] seed data includes production run records
- [x] seed data includes manufacturing-related inventory movements
- [x] simulated seed data includes 14 days of production and sales activity

## Design Coverage and Sequencing

Every task 05.0–05.6 has a dedicated ADS; see the [coverage review](ADS_COVERAGE_REVIEW.md) for links and requirement gaps. ADS presence does not mean approval or implementation. Continue 05.3 → 05.4 → 05.5 → 05.6 in order unless independently authorized. The manufacturing designs must agree on legacy policy, recipe/unit stability, graph/stock lock order, and policy-aware run posting before implementation.

The added manufacturing prerequisites and acceptance criteria below describe the aligned proposal, not new policy approval. If atomic complete-and-post or exclusive MTO allocation is chosen instead, revise both the plan and dependent ADSs before enabling behavior.

## Ordered Tasks

### 05.0 Authentication And Authorization Baseline

Estimate: Defined by the approved authentication implementation ADS

Tasks:

- [x] Create and approve the authentication implementation ADS from the [security sequencing decision](../knowledge/SECURITY_SEQUENCING.md)
- [x] Implement the approved authentication and deny-by-default authorization baseline for the current protected surface
- [x] Validate credential rejection, authorized access, denied capability/resource scope, operational-route restriction, and public probe behavior
- [x] Preserve existing lifecycle, idempotency, response, and request-ID contracts under authorization

Done when:

- [x] The accepted security decision is implemented and validated by the approved authentication ADS
- [x] Current business operations cannot be reached without authorized credentials and scope
- [x] POS and manufacturing expansion can build on the authenticated baseline without widening access implicitly

**Deferred deployment acceptance:** The maintainer-approved exception permits
05.1 development while Bruno, genuine-provider, deployment, and timed JWKS
rotation evidence remain pending. It does not authorize untrusted deployment.

### 05.1 POS Operations Contract

Estimate: 2-3 engineer-days

Tasks:

- [x] Create POS Operations OpenAPI spec
- [x] Define terminal operations
- [x] Define shift operations
- [x] Define receipt lookup operations
- [x] Add Bruno request skeletons for POS operations

Done when:

- [x] POS Operations API has an agreed OpenAPI contract
- [x] Bruno has placeholder requests for every planned POS endpoint
- [x] POS scope is clearly separated from core sales order behavior

**Acceptance note:** Task 05.1 is locally accepted as an authenticated
`501 NOT_IMPLEMENTED` contract-publication slice. The OpenAPI pair verifier,
registration and POS contract tests, and filesystem-backed Bruno parity checks
provide local evidence. Native Bruno import/smoke validation remains unavailable
because the installed desktop application cannot start its Linux sandbox helper.
Genuine-provider, deployment, timed-JWKS, audit-ownership, and external
authenticated acceptance remain deferred under the authentication baseline.
At the time, this 05.1 contract acceptance did not start or authorize behavior
work. Task 05.2 was authorized separately; Task 05.3 remains out of scope.

### 05.2 POS Terminal And Shift API

Estimate: 4-7 engineer-days

Tasks:

- [x] Add terminal list/create/get/update/deactivate endpoints
- [x] Add shift open/close endpoints
- [x] Add current-shift lookup by terminal
- [x] Add cashier/operator attribution to POS order workflows
- [x] Add cash reconciliation rules for closing shifts

Done when:

- [x] A POS operator can open and close a shift
- [x] Active terminal and shift state can be queried
- [x] POS order workflows can be attributed to an operator or shift

**Local acceptance evidence:**

- `rtk proxy ./gradlew test --tests com.literp.verticle.AuthenticationHttpIntegrationTest`:
  9 tests passed, 0 skipped; includes terminal creation, shift open, attributed
  order/cash capture, reconciliation, persistence/actor checks, and fulfillment
  after close.
- `rtk proxy ./gradlew test`: 92 tests passed, 0 skipped, failures, or errors;
  run against the confirmed disposable `literp_test` database.
- `rtk proxy ./gradlew build`: passed; CI build/test/migration/OpenAPI jobs were
  inspected and already cover these checks.
- `rtk python scripts/verify_migrations.py`: passed at Alembic head
  `b2d6f8a1c4e3`.
- `rtk python scripts/verify_openapi_assets.py`: all four YAML/JSON pairs
  synchronized; POS contract/Bruno and operation-registration tests passed.
- The approved non-production Bruno runtime smoke remains pending: no
  `LITERP_ACCESS_TOKEN` or `bru` CLI is available in this environment.
  Filesystem contract parity and authenticated HTTP integration coverage passed.
  No provider, deployment, timed-JWKS, audit-ownership, or external acceptance
  is claimed.

At the 05.2 acceptance boundary, receipt lookups were placeholders. Task 05.3
has since implemented scoped reads, receipt issuance and local audited refunds
with refund-shift cash reconciliation. No POS operation remains a 501. The test counts above are historical
05.2 acceptance evidence, not current-suite results.

### 05.3 Receipt And Refund API

Estimate: 4-7 engineer-days

Tasks:

- [x] Add receipt generation from fulfilled POS order
- [x] Add receipt lookup by receipt number
- [x] Add receipt lookup by sales order
- [x] Add refund endpoint and receipt adjustment behavior
- [x] Add POS integration tests
- [x] Complete Bruno requests for POS operations (asset parity verified; external authenticated Bruno smoke remains separate)

Done when:

- [x] Fulfilled POS orders can produce receipts
- [x] Receipts can be retrieved by receipt number and sales order
- [x] Refund behavior is explicit, auditable, and tested

**Current implementation boundary:** [05.3 ADS](ads/phase-05-task-3.md) receipt issuance, append-only refunds and refund-aware reconciliation are implemented through the production proxy/router. Local acceptance covers owner/capability/location guards, after-close issuance/replay, exact settlement, fractional/split payment snapshots, payment/receipt caps, CASH availability, same/later-shift refunds, unchanged original closed snapshots, concurrent duplicates/refund-versus-close, rollback and preserved fulfillment movements. All 43 operations are implemented. See [review repair status](REVIEW_REPAIR_STATUS.md) for current full-suite and verifier evidence. No external-provider settlement, fiscal compliance, inventory return, deployment or external Bruno acceptance is claimed; stop before 05.4.

### 05.4 BOM API

Estimate: 3-5 engineer-days

Tasks:

- [x] Create BOM OpenAPI spec
- [x] Add BOM create/update/activate/deprecate endpoints
- [x] Add BOM line management endpoints
- [x] Add Bruno requests for BOM operations (native Bruno smoke pending; `bru` and `LITERP_ACCESS_TOKEN` unavailable locally)
- [x] Add BOM integration tests
- [x] Approve a serializable graph-mutation/lock protocol and stable base-UOM interpretation shared with catalog and execution before relying on immutable recipes (the lock is implemented for the BOM, catalog, UoM and work-order plan/start/cancel/run-start writers; the plan-versus-BOM-deprecation race is covered by `ManufacturingWorkOrderRepositoryTest.planRacingABomDeprecationPinsTheActiveSnapshotOrIsRefusedWithoutWriting`; approved by the maintainer on 2026-12-09 for Task 05.4 and 05.5 scope; Task 05.6 extends the lock order with the sales-order slot)

Done when:

- [x] Users can define and activate a bill of materials
- [x] BOM lines can be managed without direct database edits
- [x] BOM lifecycle behavior is tested and documented

**Local acceptance evidence (Chunk 7; documentation and tests only):**

- Candidate: branch `phase-05-task-4` at base HEAD `348cf1252ed23656747e0bf934f10f41aa01e3d0` (Chunk 6). The Chunk 7 delta is committed in `77c06cc` and merged in `03ed750`. The plan and ADS hashes matched the approved pre-edit state.
- New tests: two. Post-review addition: `ManufacturingBomHttpIntegrationTest.bomReferencedProductMutationReturnsConflictOverHttp`, guarded by the existing `disposableChunk6Database()`, which proves over HTTP (with `master-data.write`) that `PUT /api/v1/products/{id}` changing `productType` and `DELETE /api/v1/products/{id}` on a BOM-referenced product both return 409 with the standard error envelope and leave `product_type` and `active` unchanged. Acceptance test: `ManufacturingBomHttpIntegrationTest.integratedBomLifecycleAcceptance`. It covers draft creation, serial line reordering, activation, supersession of the prior version, immutability of deprecated and active definitions, cycle rejection, and deprecation. It is guarded by `literp_chunk7_<UTC14>` and uses fresh products only.
- Guard widening (test-only, approved under G7-B `i`): `literp_chunk[3-6]` became `literp_chunk[3-7]` on six guard lines, and `literp_chunk6_` became `literp_chunk[67]_` on two guard lines, across `ManufacturingBomRepositoryTest.kt` and `ManufacturingBomHttpIntegrationTest.kt`. A new strict guard, `disposableChunk7Database()`, was added for the integrated test.
- Disposable database: `literp_chunk7_20261207025639`, created, migrated (`scripts/verify_migrations.py` exit 0, head `d5a1e9c3f7b2`), used, and dropped after verification. `literp_test` was not written.
- Test results on that database (`LITERP_PG_DATABASE` and `LITERP_TEST_PG_DATABASE` both set): the original run (`./gradlew test --rerun` and `./gradlew cleanTest build`) succeeded with 211 tests, 0 failures, 0 errors, and 0 skipped. After the independent review (no blocking findings), one HTTP test was added and the suite was rerun on a second disposable database, `literp_chunk7_20261207034415`, created, migrated (`scripts/verify_migrations.py` exit 0, head `d5a1e9c3f7b2`), and dropped; `literp_test` was not written. Post-review rerun (`./gradlew --no-daemon cleanTest test`): 212 tests, 0 failures, 0 errors, 0 skipped; the new test passed and was not skipped. The per-class list below covers only the BOM, contract, and security related classes; it is not a full breakdown of the total, and 11 other classes (90 tests, including `PosOperationsRepositoryTest` 12) are not listed. Listed classes (post-review rerun): `ManufacturingBomRepositoryTest` 68; `ManufacturingBomHttpIntegrationTest` 24 (two new in total); `ManufacturingBomContractTest` 3; `OpenApiOperationIdRegistrationTest` 1; `SecurityPolicyTest` 8; `AuthenticationHttpIntegrationTest` 12; `BrunoCollectionContractTest` 2; `PosOperationsContractTest` 4. The total rose from 210 to 211 by the first new test and to 212 by the post-review test.
- Skips: 0. Under G7-B `i`, no DB-backed BOM test skips with `SKIP (guard)`.
- Seed regression: the seed BOM stayed ACTIVE with four lines and sixteen referencing work orders (measured on the chunk 7 database) before and after the acceptance flow. The test asserts unchanged values; it does not hard-code the count.
- OpenAPI: 52 `operationId` entries across the five bundles, matching the 52 `businessOperationIds` in `SecurityPolicy.kt`. The pair verifier exits 0. A structural JSON check found 9 BOM operations, none documenting `501`, and activate and deprecate document `200` and `400`.
- Bruno: nine `Bom-*.bru` requests; the activate and deprecate status lines read "Implemented lifecycle write"; no `501` wording. Native Bruno smoke: PENDING (`bru` not installed; `LITERP_ACCESS_TOKEN` unset).
- CI gap (C-Q), G7-E `record`: the `Test Baseline` job sets both database variables to `literp_test`, so the DB-backed BOM tests skip in CI. No CI change was made. BOM database evidence is local-only. The `./gradlew build` run without database variables was NOT_RUN locally because its defaults point to `literp_test`, which must not be written.
- Residual risk, G7-F `accept`: `unit_of_measure.base_unit` is written by `UnitOfMeasureRepository.updateUnitOfMeasure`. A base-unit change is refused with `409` while a BOM or work order references a product whose base UOM is that unit (guard at `UnitOfMeasureRepository.kt` 114-133, committed in `35bf94f`; covered by `MasterDataRepositoryTest` `baseUnitChangeIsRefusedWhileUomIsReferencedByBomOrWorkOrder` and the `PUT /uom/{id}` 409 case in `MasterDataHttpIntegrationTest`; both passed in the Chunk 8 focused run). No BOM or work-order code reads it at HEAD. The user accepted this risk with: "I accept the unit_of_measure.base_unit risk for Task 05.4 acceptance only." It is a precondition for Task 05.5 and 05.6 acceptance.
- Protocol gap (line 184, now checked): the Task 05.5 work-order-planning writer takes the graph lock and its race with BOM deprecation is covered by `ManufacturingWorkOrderRepositoryTest.planRacingABomDeprecationPinsTheActiveSnapshotOrIsRefusedWithoutWriting` (added in Chunk 8). The maintainer approved the graph-mutation/lock protocol (ADS line 208) on 2026-12-09 for Task 05.4 and 05.5 scope; Task 05.6 extends the lock order with the sales-order slot.
- Migration downgrade safety: `scripts/test_migration_downgrade_safety.py` NOT_RUN. It creates its own `literp_downgrade_test_*` databases, which the disposable-database rule for this chunk does not allow. CI runs it (line 166).
- Formatter: none configured (NOT_RUN).
- Security review: the new test and documentation lines contain no credential literals or token values. Capability checks use the fixture's exact capabilities.
- Documentation debt not changed: `manufacturing-bom.yaml` `components/responses/NotImplemented` (lines 666–676) has no `$ref` and still says "not implemented yet". `AuthenticationHttpIntegrationTest.everyRegisteredBusinessOperationRejectsAnonymousRequests` does not include BOM routes. Each of the nine BOM operations has its own anonymous `401` assertion in `ManufacturingBomHttpIntegrationTest`.
- Not claimed: external provider acceptance, deployment acceptance, native Bruno smoke, Task 05.5 or 05.6 behavior, CI execution of the DB-backed BOM tests. Independent review has run with `NO_BLOCKING_FINDINGS` (not approval to merge); its repair for N1 and N2 was applied, and N3–N7 remain open.

### 05.5 Work Order And Production Run API

Estimate: 5-9 engineer-days

Tasks:

- [x] Create Work Order OpenAPI spec
- [x] Add work order plan/start/complete/cancel endpoints
- [x] Add production run start/complete endpoints
- [x] Track yield and scrap behavior
- [x] Preserve execution-only completion until 05.6 explicitly enables stock policy; distinguish completed results from posted inventory and retain legacy read-only rules
- [x] Add Bruno requests for work order and production run operations (native Bruno smoke pending; `bru` and `LITERP_ACCESS_TOKEN` unavailable locally)

Done when:

- [x] Users can plan, start, complete, and cancel work orders
- [x] Production runs capture operator, output, and scrap data
- [x] Work order lifecycle behavior is tested and documented

**Local acceptance evidence (Chunk 8; tests and documentation only):**

- Base: branch `phase-05-task-5`, built on HEAD `2ddd1a0543542bea78c8ee1e9a26de7bbebc92db` (Chunk 7). Chunk 8 and its review repairs are committed as `38963df`.
- New HTTP tests: `ManufacturingWorkOrderHttpIntegrationTest.twoRunsCompleteOverHttpWithOwnResultsWeightedTotalsAndNoMovementEffects` (two runs, immutable first result, weighted order summary, no stock, reservation, or payment row) and `cancelBeforeAnyRunRefusesRunStartAndOrderCompletionOverHttp`.
- New concurrency tests (gate G8-D, answered option A; the ADS section VII duplicate-plan-key and plan-versus-BOM-deprecation cases): `ManufacturingWorkOrderRepositoryTest.twoConcurrentPlansWithOneKeyAndOnePayloadCreateExactlyOneOrder`, `twoConcurrentPlansWithOneKeyAndDifferentPayloadsCommitExactlyOneOrder`, and `planRacingABomDeprecationPinsTheActiveSnapshotOrIsRefusedWithoutWriting`. All five new tests pass.
- Baseline (Chunk 8 session): on a first disposable database (dropped), the ten-class focused set passed 217 of 217 before any Chunk 8 edit.
- Independent re-run on 2026-12-09 on disposable databases `literp_task055_20261209144746` and `literp_chunk7_20261209144822` (both dropped, absence verified): the full `cleanTest build` gave 335 tests, 0 failures, 0 errors, 16 skipped (all `ManufacturingBomHttpIntegrationTest` guard skips for the `literp_chunk[3-7]` families); `ManufacturingWorkOrderRepositoryTest` passed 90 of 90; `ManufacturingWorkOrderHttpIntegrationTest` passed 26 of 26; `ManufacturingBomHttpIntegrationTest` passed 24 of 24 with 0 skipped on the chunk7 database; `scripts/verify_migrations.py` exited 0.
- Counts after the Q3/Q4 follow-up (re-run 2026-12-09 on disposable databases `literp_task055_20261209150646` and `literp_chunk7_20261209150704`, both dropped, absence verified; `literp_test` not written): full `cleanTest build` gave 336 tests, 0 failures, 0 errors, 16 skipped (all `ManufacturingBomHttpIntegrationTest` guard skips). `ManufacturingWorkOrderRepositoryTest` 90 of 90, including the extended `planRejectsInvalidInputWithoutWritingAnything`. `ManufacturingWorkOrderHttpIntegrationTest` 27 of 27, including `quantitiesAreReturnedAsJsonNumberTokensNotQuotedStrings`. `ManufacturingBomHttpIntegrationTest` 24 of 24 with 0 skipped on the chunk7 database. `scripts/verify_migrations.py` exit 0 (head `b50ae0f83a60`).
- Not claimed: native Bruno smoke was not run (gate G8-F, NOT_RUN). Plan line 184 was ticked on 2026-12-09 on the maintainer's approval for Task 05.4 and 05.5 scope, not on test evidence alone. Barriers release both calls together but do not force an interleaving, so the race tests assert the invariant for whichever order occurred. An independent read-only review of Chunks 0 to 8 ran on 2026-12-09 with result `NO_BLOCKING_FINDINGS` and six non-blocking findings, which were then repaired in a separate documentation-and-test session. The reviewer's repair session did not re-run the DB-backed tests; the independent re-run above did. Native Bruno smoke remains open.
- Residual (Q1, accepted 2026-12-09): `cancelWorkOrder` takes the graph lock after the command claim although it reads no BOM, product or location row. The maintainer accepted this as a recorded residual on 2026-12-09; Task 05.6 revisits it when the final lock order is fixed.
- Residual (Q5, deferred to Task 05.6 as a gate): column-level immutability of completed-run quantities, completed-run attribution and the execution snapshot is repository-enforced only (guarded UPDATEs, no database trigger). The maintainer deferred the trigger to Task 05.6 on 2026-12-09 and made it a gate: it must be in place before Task 05.6 enables posting, and it must permit only the Task 05.6 null-to-versioned `material_consumed` projection (ADS W-10).
- Acceptance level (Q7, 2026-12-09): native Bruno smoke and the CI gap C-Q (CI sets both database variables to `literp_test`, so the DB-backed tests skip in CI) are deferred to deployment acceptance by the maintainer. Task 05.5 is locally accepted, not externally accepted.
- Wire form (Q3, accepted 2026-12-09): requests carry quantities as JSON strings and responses carry them as JSON numbers. `ManufacturingWorkOrderHttpIntegrationTest.quantitiesAreReturnedAsJsonNumberTokensNotQuotedStrings` pins the response shape on the raw text without asserting a scale.
- Planning quantity pattern (Q4, 2026-12-09): `PLANNED_QUANTITY_PATTERN` now matches the published pattern `^(0|[1-9][0-9]{0,8})(\.[0-9]{1,3})?$`, so a leading zero is refused with `400`. `planRejectsInvalidInputWithoutWritingAnything` gained the cases `"007"` and `"01.5"`; zero is still refused by the positivity check.

### 05.6 Manufacturing Inventory Movements

Estimate: 4-7 engineer-days

Tasks:

- [ ] Write material consumption inventory `OUT` movements
- [ ] Write finished-goods inventory `IN` movements
- [ ] Add made-to-stock workflow
- [ ] Add made-to-order workflow only after the basic production loop is stable
- [ ] Add manufacturing integration tests
- [ ] Approve explicit per-run posting versus atomic complete-and-post, backflush/rounding, location and shortage policies
- [ ] Implement and validate shared stock/reservation serialization and catalog unit/type guards across all relevant writers before enabling posting
- [ ] Enforce policy-aware closure and immutable posting audit/material projection without replaying historical movements
- [ ] Approve historical cutover/rollout and demand-linked versus exclusively allocated MTO scope

Done when:

- [ ] Manufacturing consumes components through the inventory movement ledger
- [ ] Manufacturing produces finished goods through the inventory movement ledger
- [ ] POS, sales, and manufacturing stock effects are visible in the same stock rollups
- [ ] Competing stock/reservation writers cannot overspend unreserved stock under the approved shared protocol
- [ ] Policy-enabled work orders close only after every completed run is posted; historical/execution-only orders are not automatically adopted
- [ ] Both MTS and the explicitly approved MTO scope have acceptance evidence; deferred MTO means this task remains incomplete

## Assumptions

- POS remains a sales channel adapter.
- Manufacturing produces inventory through the same movement ledger used by sales fulfillment.
- Work orders should not require changes to sales order semantics.
- Accounting integration is outside this phase.
- The project structure gate is resolved; retain its accepted layout through Phase 05.
- Production-only locations, calculated consumption, separate posting, and shared-stock MTO are proposed restrictions, not settled product requirements; see the [05.6 ADS](ads/phase-05-task-6.md).
- Offline synchronization, exclusive demand allocation, fiscal documents, partial fulfillment and production-to-store transfer APIs are not delivered by this phase; assign separate requirements/design ownership if needed.

## Definition of Done

- [ ] POS operators can open a shift, sell, fulfill, generate receipt, and close the shift
- [ ] Manufacturing users can define a BOM, run a work order, consume materials, and produce finished goods
- [ ] POS and manufacturing movements are auditable in the same inventory ledger
- [ ] POS and manufacturing APIs have OpenAPI specs, Bruno requests, docs, and integration tests
