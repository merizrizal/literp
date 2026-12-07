"""Add manufacturing execution persistence, legacy preflight, and command issuer scope.

Approved design decisions implemented here:
- Work-order checks: positive planned quantity, nonnegative actual quantity, and
  planned and actual time ordering.
- Production-run checks: nonnegative output and scrap, a positive total for
  API-marked completed runs, and a partial unique index that allows at most one
  IN_PROGRESS run per work order.
- Nullable trusted provenance (subject and issuer) and run timestamps. Legacy rows
  keep NULL in every new column, including api_contract_version. No actor,
  timestamp, or api_contract_version is invented for historical rows.
- work_order_number_seq for future WO-<n> numbers. No existing number is changed.
- Append-only work_order_event and production_run_event tables that follow the
  bill_of_material_event trigger pattern.
- manufacturing_command_ledger gains a nullable issuer. Its unique key becomes
  issuer-inclusive with NULLS NOT DISTINCT, so existing NULL-issuer rows still
  deduplicate.

Behavior: this revision enables no API behavior. Every preflight runs under
ACCESS EXCLUSIVE locks before any DDL and fails closed, reporting counts and IDs.
No row is rewritten, adopted, or deleted. Downgrade refuses rather than deleting
history.
"""
import os
import sys
from collections.abc import Sequence

import sqlalchemy as sa
from sqlalchemy.dialects import postgresql

from alembic import op

sys.path.insert(0, os.getenv('ROOT_DIR'))
from python.database.migration.alembic.resources import (  # noqa: E402
    create_sequence_if_not_exists,
    delete_sequence_if_exists,
)

# revision identifiers, used by Alembic.
revision: str = "b50ae0f83a60"
down_revision: str | Sequence[str] | None = "d5a1e9c3f7b2"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None

WORK_ORDER_STATUS = postgresql.ENUM(
    "PLANNED", "IN_PROGRESS", "COMPLETED", "CANCELLED",
    name="work_order_status", create_type=False,
)
RUN_STATUS = postgresql.ENUM(
    "IN_PROGRESS", "COMPLETED", name="run_status", create_type=False,
)

WORK_ORDER_PROVENANCE_PREDICATE = (
    "planned_by_subject IS NOT NULL OR planned_by_issuer IS NOT NULL "
    "OR started_by_subject IS NOT NULL OR started_by_issuer IS NOT NULL "
    "OR completed_by_subject IS NOT NULL OR completed_by_issuer IS NOT NULL "
    "OR cancelled_by_subject IS NOT NULL OR cancelled_by_issuer IS NOT NULL "
    "OR cancellation_reason IS NOT NULL OR cancelled_at IS NOT NULL "
    "OR execution_snapshot IS NOT NULL"
)
PRODUCTION_RUN_PROVENANCE_PREDICATE = (
    "started_at IS NOT NULL OR completed_at IS NOT NULL "
    "OR started_by_subject IS NOT NULL OR started_by_issuer IS NOT NULL "
    "OR completed_by_subject IS NOT NULL OR completed_by_issuer IS NOT NULL"
)


def _assert_no_offending_rows(description: str, table: str, id_column: str, violation: str) -> None:
    """Fail closed with a count and the first offending IDs; never modify rows."""
    bind = op.get_context().bind
    count = bind.execute(sa.text(f"SELECT COUNT(*) FROM {table} WHERE {violation}")).scalar()
    if count:
        offending = [
            row[0]
            for row in bind.execute(
                sa.text(
                    f"SELECT {id_column} FROM {table} WHERE {violation} "
                    f"ORDER BY {id_column} LIMIT 20"
                )
            )
        ]
        raise RuntimeError(
            f"Cannot upgrade manufacturing execution storage: {count} {table} row(s) have "
            f"{description}. First offending IDs: {', '.join(offending)}. No rows were "
            "changed; remediate explicitly before upgrading."
        )


def _assert_legacy_execution_rows_satisfy_invariants() -> None:
    bind = op.get_context().bind
    # Lock before checking so no writer can insert a violating row between the
    # preflight and the constraint that would reject it.
    bind.execute(
        sa.text(
            "LOCK TABLE work_order, production_run, manufacturing_command_ledger "
            "IN ACCESS EXCLUSIVE MODE"
        )
    )
    _assert_no_offending_rows(
        "a planned_quantity that is not positive", "work_order", "work_order_id",
        "planned_quantity <= 0",
    )
    _assert_no_offending_rows(
        "a negative actual_quantity", "work_order", "work_order_id",
        "actual_quantity < 0",
    )
    _assert_no_offending_rows(
        "a planned_start that is not before planned_end", "work_order", "work_order_id",
        "planned_start >= planned_end",
    )
    _assert_no_offending_rows(
        "an actual_start after actual_end", "work_order", "work_order_id",
        "actual_start > actual_end",
    )
    _assert_no_offending_rows(
        "a negative output_quantity", "production_run", "run_id",
        "output_quantity < 0",
    )
    _assert_no_offending_rows(
        "a negative scrap_quantity", "production_run", "run_id",
        "scrap_quantity < 0",
    )
    _assert_no_offending_rows(
        "more than one IN_PROGRESS production run", "work_order", "work_order_id",
        "work_order_id IN (SELECT work_order_id FROM production_run "
        "WHERE status = 'IN_PROGRESS' GROUP BY work_order_id HAVING COUNT(*) > 1)",
    )
    _assert_no_offending_rows(
        "a work_order_number in the WO-<n> format that the new sequence would collide with",
        "work_order", "work_order_id",
        "work_order_number ~ '^WO-[0-9]+$'",
    )
    _assert_no_offending_rows(
        "a duplicate command-ledger scope key",
        "manufacturing_command_ledger", "command_id",
        "(organization_id, actor_subject, operation_id, target_id, idempotency_key) IN ("
        "SELECT organization_id, actor_subject, operation_id, target_id, idempotency_key "
        "FROM manufacturing_command_ledger "
        "GROUP BY organization_id, actor_subject, operation_id, target_id, idempotency_key "
        "HAVING COUNT(*) > 1)",
    )


def _assert_downgrade_preserves_execution_history() -> None:
    bind = op.get_context().bind
    bind.execute(
        sa.text(
            "LOCK TABLE work_order, production_run, manufacturing_command_ledger, "
            "work_order_event, production_run_event IN ACCESS EXCLUSIVE MODE"
        )
    )
    refusals = (
        (
            "work-order rows marked with api_contract_version",
            "SELECT EXISTS (SELECT 1 FROM work_order WHERE api_contract_version IS NOT NULL)",
        ),
        (
            "production-run rows marked with api_contract_version",
            "SELECT EXISTS (SELECT 1 FROM production_run WHERE api_contract_version IS NOT NULL)",
        ),
        (
            "work-order execution events",
            "SELECT EXISTS (SELECT 1 FROM work_order_event)",
        ),
        (
            "production-run execution events",
            "SELECT EXISTS (SELECT 1 FROM production_run_event)",
        ),
        (
            "work-order numbers in the WO-<n> format",
            "SELECT EXISTS (SELECT 1 FROM work_order WHERE work_order_number ~ '^WO-[0-9]+$')",
        ),
        (
            "an advanced work_order_number_seq",
            "SELECT EXISTS (SELECT 1 FROM work_order_number_seq WHERE is_called)",
        ),
        (
            "command-ledger rows with an issuer",
            "SELECT EXISTS (SELECT 1 FROM manufacturing_command_ledger WHERE issuer IS NOT NULL)",
        ),
        (
            "populated work-order provenance",
            f"SELECT EXISTS (SELECT 1 FROM work_order WHERE {WORK_ORDER_PROVENANCE_PREDICATE})",
        ),
        (
            "populated production-run provenance",
            f"SELECT EXISTS (SELECT 1 FROM production_run WHERE {PRODUCTION_RUN_PROVENANCE_PREDICATE})",
        ),
    )
    for description, statement in refusals:
        if bind.execute(sa.text(statement)).scalar():
            raise RuntimeError(
                f"Cannot downgrade manufacturing execution storage while {description} exist; "
                "no rows were removed"
            )


def upgrade() -> None:
    """Add execution checks, provenance, numbering, event storage, and issuer scope."""
    _assert_legacy_execution_rows_satisfy_invariants()

    op.add_column(
        "manufacturing_command_ledger", sa.Column("issuer", sa.String(255), nullable=True)
    )
    op.drop_constraint(
        "uq_manufacturing_command_ledger_scope_key",
        "manufacturing_command_ledger",
        type_="unique",
    )
    op.execute(
        "ALTER TABLE manufacturing_command_ledger "
        "ADD CONSTRAINT uq_manufacturing_command_ledger_issuer_scope "
        "UNIQUE NULLS NOT DISTINCT (organization_id, issuer, actor_subject, operation_id, "
        "target_id, idempotency_key)"
    )

    for column in (
        sa.Column("api_contract_version", sa.Integer, nullable=True),
        sa.Column("planned_by_subject", sa.String(255), nullable=True),
        sa.Column("planned_by_issuer", sa.String(255), nullable=True),
        sa.Column("started_by_subject", sa.String(255), nullable=True),
        sa.Column("started_by_issuer", sa.String(255), nullable=True),
        sa.Column("completed_by_subject", sa.String(255), nullable=True),
        sa.Column("completed_by_issuer", sa.String(255), nullable=True),
        sa.Column("cancelled_by_subject", sa.String(255), nullable=True),
        sa.Column("cancelled_by_issuer", sa.String(255), nullable=True),
        sa.Column("cancellation_reason", sa.String(500), nullable=True),
        sa.Column("cancelled_at", sa.DateTime, nullable=True),
        sa.Column("execution_snapshot", sa.JSON, nullable=True),
    ):
        op.add_column("work_order", column)
    op.create_check_constraint(
        "ck_work_order_planned_quantity_positive", "work_order", "planned_quantity > 0"
    )
    op.create_check_constraint(
        "ck_work_order_actual_quantity_nonnegative",
        "work_order",
        "actual_quantity IS NULL OR actual_quantity >= 0",
    )
    op.create_check_constraint(
        "ck_work_order_planned_time_order", "work_order", "planned_start < planned_end"
    )
    op.create_check_constraint(
        "ck_work_order_actual_time_order",
        "work_order",
        "actual_start IS NULL OR actual_end IS NULL OR actual_start <= actual_end",
    )

    for column in (
        sa.Column("api_contract_version", sa.Integer, nullable=True),
        sa.Column("started_at", sa.DateTime, nullable=True),
        sa.Column("completed_at", sa.DateTime, nullable=True),
        sa.Column("started_by_subject", sa.String(255), nullable=True),
        sa.Column("started_by_issuer", sa.String(255), nullable=True),
        sa.Column("completed_by_subject", sa.String(255), nullable=True),
        sa.Column("completed_by_issuer", sa.String(255), nullable=True),
    ):
        op.add_column("production_run", column)
    op.create_check_constraint(
        "ck_production_run_output_nonnegative", "production_run", "output_quantity >= 0"
    )
    op.create_check_constraint(
        "ck_production_run_scrap_nonnegative", "production_run", "scrap_quantity >= 0"
    )
    op.create_check_constraint(
        "ck_production_run_api_positive_total",
        "production_run",
        "api_contract_version IS NULL OR status <> 'COMPLETED' "
        "OR output_quantity + scrap_quantity > 0",
    )

    op.execute(
        "CREATE UNIQUE INDEX uq_production_run_one_open_per_work_order "
        "ON production_run (work_order_id) WHERE status = 'IN_PROGRESS'"
    )
    op.create_index(
        "idx_production_run_work_order_date_run",
        "production_run",
        ["work_order_id", "run_date", "run_id"],
    )

    create_sequence_if_not_exists("work_order_number_seq")

    op.create_table(
        "work_order_event",
        sa.Column("event_id", sa.String(36), nullable=False),
        sa.Column("work_order_id", sa.String(36), nullable=False),
        sa.Column("event_type", sa.String(50), nullable=False),
        sa.Column("from_status", WORK_ORDER_STATUS, nullable=True),
        sa.Column("to_status", WORK_ORDER_STATUS, nullable=False),
        sa.Column("organization_id", sa.String(255), nullable=False),
        sa.Column("actor_subject", sa.String(255), nullable=False),
        sa.Column("actor_issuer", sa.String(255), nullable=False),
        sa.Column("command_id", sa.String(36), nullable=True),
        sa.Column("cancellation_reason", sa.String(500), nullable=True),
        sa.Column("created_at", sa.DateTime, server_default=sa.func.now(), nullable=False),
        sa.PrimaryKeyConstraint("event_id", name="pk_work_order_event"),
        sa.ForeignKeyConstraint(
            ["work_order_id"],
            ["work_order.work_order_id"],
            name="fk_work_order_event_work_order",
            ondelete="RESTRICT",
        ),
        sa.ForeignKeyConstraint(
            ["command_id"],
            ["manufacturing_command_ledger.command_id"],
            name="fk_work_order_event_command",
            ondelete="RESTRICT",
        ),
    )
    op.create_index(
        "idx_work_order_event_work_order_created",
        "work_order_event",
        ["work_order_id", "created_at"],
    )
    op.execute(
        """
        CREATE FUNCTION reject_work_order_event_mutation()
        RETURNS trigger
        LANGUAGE plpgsql
        AS $$
        BEGIN
            RAISE EXCEPTION 'work-order execution events are append-only'
                USING ERRCODE = '55000';
            RETURN NULL;
        END;
        $$
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_work_order_event_immutable
        BEFORE UPDATE OR DELETE ON work_order_event
        FOR EACH ROW EXECUTE FUNCTION reject_work_order_event_mutation()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_work_order_event_no_truncate
        BEFORE TRUNCATE ON work_order_event
        FOR EACH STATEMENT EXECUTE FUNCTION reject_work_order_event_mutation()
        """
    )

    op.create_table(
        "production_run_event",
        sa.Column("event_id", sa.String(36), nullable=False),
        sa.Column("run_id", sa.String(36), nullable=False),
        sa.Column("event_type", sa.String(50), nullable=False),
        sa.Column("from_status", RUN_STATUS, nullable=True),
        sa.Column("to_status", RUN_STATUS, nullable=False),
        sa.Column("organization_id", sa.String(255), nullable=False),
        sa.Column("actor_subject", sa.String(255), nullable=False),
        sa.Column("actor_issuer", sa.String(255), nullable=False),
        sa.Column("command_id", sa.String(36), nullable=True),
        sa.Column("cancellation_reason", sa.String(500), nullable=True),
        sa.Column("created_at", sa.DateTime, server_default=sa.func.now(), nullable=False),
        sa.PrimaryKeyConstraint("event_id", name="pk_production_run_event"),
        sa.ForeignKeyConstraint(
            ["run_id"],
            ["production_run.run_id"],
            name="fk_production_run_event_run",
            ondelete="RESTRICT",
        ),
        sa.ForeignKeyConstraint(
            ["command_id"],
            ["manufacturing_command_ledger.command_id"],
            name="fk_production_run_event_command",
            ondelete="RESTRICT",
        ),
    )
    op.create_index(
        "idx_production_run_event_run_created",
        "production_run_event",
        ["run_id", "created_at"],
    )
    op.execute(
        """
        CREATE FUNCTION reject_production_run_event_mutation()
        RETURNS trigger
        LANGUAGE plpgsql
        AS $$
        BEGIN
            RAISE EXCEPTION 'production-run execution events are append-only'
                USING ERRCODE = '55000';
            RETURN NULL;
        END;
        $$
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_production_run_event_immutable
        BEFORE UPDATE OR DELETE ON production_run_event
        FOR EACH ROW EXECUTE FUNCTION reject_production_run_event_mutation()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_production_run_event_no_truncate
        BEFORE TRUNCATE ON production_run_event
        FOR EACH STATEMENT EXECUTE FUNCTION reject_production_run_event_mutation()
        """
    )


def downgrade() -> None:
    """Remove execution storage only when it is empty; never delete history."""
    _assert_downgrade_preserves_execution_history()

    op.drop_table("production_run_event")
    op.execute("DROP FUNCTION reject_production_run_event_mutation()")
    op.drop_table("work_order_event")
    op.execute("DROP FUNCTION reject_work_order_event_mutation()")

    op.drop_index("idx_production_run_work_order_date_run", table_name="production_run")
    op.execute("DROP INDEX uq_production_run_one_open_per_work_order")
    op.drop_constraint("ck_production_run_api_positive_total", "production_run", type_="check")
    op.drop_constraint("ck_production_run_scrap_nonnegative", "production_run", type_="check")
    op.drop_constraint("ck_production_run_output_nonnegative", "production_run", type_="check")
    for column in (
        "completed_by_issuer",
        "completed_by_subject",
        "started_by_issuer",
        "started_by_subject",
        "completed_at",
        "started_at",
        "api_contract_version",
    ):
        op.drop_column("production_run", column)

    op.drop_constraint("ck_work_order_actual_time_order", "work_order", type_="check")
    op.drop_constraint("ck_work_order_planned_time_order", "work_order", type_="check")
    op.drop_constraint("ck_work_order_actual_quantity_nonnegative", "work_order", type_="check")
    op.drop_constraint("ck_work_order_planned_quantity_positive", "work_order", type_="check")
    for column in (
        "execution_snapshot",
        "cancelled_at",
        "cancellation_reason",
        "cancelled_by_issuer",
        "cancelled_by_subject",
        "completed_by_issuer",
        "completed_by_subject",
        "started_by_issuer",
        "started_by_subject",
        "planned_by_issuer",
        "planned_by_subject",
        "api_contract_version",
    ):
        op.drop_column("work_order", column)

    delete_sequence_if_exists("work_order_number_seq")

    op.drop_constraint(
        "uq_manufacturing_command_ledger_issuer_scope",
        "manufacturing_command_ledger",
        type_="unique",
    )
    op.create_unique_constraint(
        "uq_manufacturing_command_ledger_scope_key",
        "manufacturing_command_ledger",
        ["organization_id", "actor_subject", "operation_id", "target_id", "idempotency_key"],
    )
    op.drop_column("manufacturing_command_ledger", "issuer")
