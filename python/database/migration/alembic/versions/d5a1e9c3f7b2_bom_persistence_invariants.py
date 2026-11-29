"""Add bill-of-material persistence invariants, actor fields, and a command ledger.

Approved design decisions implemented here:
- D3: unique (product_id, bom_version), positive bom_version, and at most one
  ACTIVE bill_of_material per product.
- D4: a new manufacturing_command_ledger. pos_command_ledger is not reused. The
  unique key is (organization_id, actor_subject, operation_id, target_id,
  idempotency_key). request_fingerprint is stored for application-side replay
  comparison and is deliberately not part of the unique key, so a changed
  payload on a reused key conflicts instead of inserting a second row.
- D6: positive quantity_per_unit, scrap_percentage bounded to 0 through 100, and
  positive sequence. NUMERIC(5,2) alone allows 999.99, so the bound is a check.
- D7: bom_line.bom_id changes from ON DELETE CASCADE to ON DELETE RESTRICT.
- Lifecycle storage: nullable created_by and updated_by on bill_of_material, and
  an append-only bill_of_material_event table.

Proposed items (Level 1, documented here):
- Constraint, index, and trigger names follow the existing POS naming style.
- Target identity per command: create uses product_id; add line, update,
  activate, and deprecate use bom_id; update line and remove line use
  bom_line_id.

Behavior: this revision enables no BOM behavior. Preflight runs under table locks
before any DDL, fails closed, and never deletes or rewrites legacy rows. Downgrade
refuses rather than deleting history. Legacy rows keep NULL actor fields. The
database cannot distinguish legacy rows from API-written rows, so requiring a
non-null actor on API writes is enforced by the write path, not by this revision.
Acyclicity of the BOM graph is an application-level check and is not claimed here.
"""
import os
import sys
from collections.abc import Sequence

import sqlalchemy as sa
from sqlalchemy.dialects import postgresql

from alembic import op

sys.path.insert(0, os.getenv('ROOT_DIR'))
from python.database.migration.alembic.resources import (  # noqa: E402
    create_table_if_not_exists,
)

# revision identifiers, used by Alembic.
revision: str = "d5a1e9c3f7b2"
down_revision: str | Sequence[str] | None = "c7a8e2f4d6b1"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None

BOM_STATUS = postgresql.ENUM(
    "DRAFT", "ACTIVE", "DEPRECATED", name="bom_status", create_type=False
)

# Each entry is (description, statement). Every statement returns a single boolean
# and never selects row values, so the preflight message stays generic.
BOM_PREFLIGHT_CHECKS: tuple[tuple[str, str], ...] = (
    (
        "a duplicate product and version",
        """
        SELECT EXISTS (
            SELECT 1
            FROM bill_of_material
            GROUP BY product_id, bom_version
            HAVING COUNT(*) > 1
        )
        """,
    ),
    (
        "more than one ACTIVE definition for a product",
        """
        SELECT EXISTS (
            SELECT 1
            FROM bill_of_material
            WHERE status = 'ACTIVE'
            GROUP BY product_id
            HAVING COUNT(*) > 1
        )
        """,
    ),
    (
        "a non-positive bom_version",
        "SELECT EXISTS (SELECT 1 FROM bill_of_material WHERE bom_version <= 0)",
    ),
    (
        "a duplicate component within one BOM",
        """
        SELECT EXISTS (
            SELECT 1
            FROM bom_line
            GROUP BY bom_id, component_product_id
            HAVING COUNT(*) > 1
        )
        """,
    ),
    (
        "a duplicate sequence within one BOM",
        """
        SELECT EXISTS (
            SELECT 1
            FROM bom_line
            GROUP BY bom_id, sequence
            HAVING COUNT(*) > 1
        )
        """,
    ),
    (
        "a non-positive quantity_per_unit",
        "SELECT EXISTS (SELECT 1 FROM bom_line WHERE quantity_per_unit <= 0)",
    ),
    (
        "a scrap_percentage outside 0 through 100",
        """
        SELECT EXISTS (
            SELECT 1
            FROM bom_line
            WHERE scrap_percentage < 0 OR scrap_percentage > 100
        )
        """,
    ),
    (
        "a non-positive sequence",
        "SELECT EXISTS (SELECT 1 FROM bom_line WHERE sequence <= 0)",
    ),
)


def _assert_legacy_bom_rows_satisfy_invariants() -> None:
    bind = op.get_context().bind
    # Lock before checking so no writer can insert a violating row between the
    # check and the constraint that would reject it.
    bind.execute(
        sa.text("LOCK TABLE bill_of_material, bom_line IN ACCESS EXCLUSIVE MODE")
    )
    for description, statement in BOM_PREFLIGHT_CHECKS:
        if bind.execute(sa.text(statement)).scalar():
            raise RuntimeError(
                "Cannot upgrade bill-of-material persistence: legacy rows contain "
                f"{description}; remediate them explicitly before upgrading"
            )


def _assert_downgrade_preserves_bom_history() -> None:
    bind = op.get_context().bind
    bind.execute(
        sa.text(
            "LOCK TABLE bill_of_material, bom_line, manufacturing_command_ledger, "
            "bill_of_material_event IN ACCESS EXCLUSIVE MODE"
        )
    )
    if bind.execute(
        sa.text("SELECT EXISTS (SELECT 1 FROM manufacturing_command_ledger)")
    ).scalar():
        raise RuntimeError(
            "Cannot downgrade bill-of-material storage while command ledger rows exist"
        )
    if bind.execute(
        sa.text("SELECT EXISTS (SELECT 1 FROM bill_of_material_event)")
    ).scalar():
        raise RuntimeError(
            "Cannot downgrade bill-of-material storage while lifecycle event rows exist"
        )
    if bind.execute(
        sa.text(
            """
            SELECT EXISTS (
                SELECT 1
                FROM bill_of_material
                WHERE created_by IS NOT NULL OR updated_by IS NOT NULL
            )
            """
        )
    ).scalar():
        raise RuntimeError(
            "Cannot downgrade bill-of-material storage while actor fields are populated"
        )


def upgrade() -> None:
    """Add BOM invariants, actor fields, the command ledger, and event storage."""
    _assert_legacy_bom_rows_satisfy_invariants()

    op.add_column(
        "bill_of_material", sa.Column("created_by", sa.String(255), nullable=True)
    )
    op.add_column(
        "bill_of_material", sa.Column("updated_by", sa.String(255), nullable=True)
    )

    op.create_unique_constraint(
        "uq_bill_of_material_product_version",
        "bill_of_material",
        ["product_id", "bom_version"],
    )
    op.execute(
        "CREATE UNIQUE INDEX uq_bill_of_material_one_active_per_product "
        "ON bill_of_material (product_id) WHERE status = 'ACTIVE'"
    )
    op.create_check_constraint(
        "ck_bill_of_material_version_positive",
        "bill_of_material",
        "bom_version > 0",
    )

    op.create_unique_constraint(
        "uq_bom_line_component",
        "bom_line",
        ["bom_id", "component_product_id"],
    )
    op.create_unique_constraint(
        "uq_bom_line_sequence",
        "bom_line",
        ["bom_id", "sequence"],
    )
    op.create_check_constraint(
        "ck_bom_line_quantity_positive",
        "bom_line",
        "quantity_per_unit > 0",
    )
    op.create_check_constraint(
        "ck_bom_line_scrap_bounds",
        "bom_line",
        "scrap_percentage >= 0 AND scrap_percentage <= 100",
    )
    op.create_check_constraint(
        "ck_bom_line_sequence_positive",
        "bom_line",
        "sequence > 0",
    )

    op.drop_constraint("bom_line_bom_id_fkey", "bom_line", type_="foreignkey")
    op.create_foreign_key(
        "bom_line_bom_id_fkey",
        "bom_line",
        "bill_of_material",
        ["bom_id"],
        ["bom_id"],
        ondelete="RESTRICT",
    )

    create_table_if_not_exists(
        "manufacturing_command_ledger",
        sa.Column("command_id", sa.String(36), primary_key=True, nullable=False),
        sa.Column("organization_id", sa.String(255), nullable=False),
        sa.Column("actor_subject", sa.String(255), nullable=False),
        sa.Column("operation_id", sa.String(100), nullable=False),
        sa.Column("target_id", sa.String(255), nullable=False),
        sa.Column("idempotency_key", sa.String(255), nullable=False),
        sa.Column("request_fingerprint", sa.String(128), nullable=False),
        sa.Column("response_status", sa.Integer, nullable=True),
        sa.Column("response_payload", sa.JSON, nullable=True),
        sa.Column("created_at", sa.DateTime, server_default=sa.func.now(), nullable=False),
        sa.Column("updated_at", sa.DateTime, server_default=sa.func.now(), nullable=False),
        sa.UniqueConstraint(
            "organization_id",
            "actor_subject",
            "operation_id",
            "target_id",
            "idempotency_key",
            name="uq_manufacturing_command_ledger_scope_key",
        ),
        sa.Index(
            "idx_manufacturing_command_ledger_operation_target_created",
            "operation_id",
            "target_id",
            "created_at",
        ),
    )

    op.create_table(
        "bill_of_material_event",
        sa.Column("event_id", sa.String(36), nullable=False),
        sa.Column("bom_id", sa.String(36), nullable=False),
        sa.Column("event_type", sa.String(50), nullable=False),
        sa.Column("from_status", BOM_STATUS, nullable=True),
        sa.Column("to_status", BOM_STATUS, nullable=False),
        sa.Column("actor_subject", sa.String(255), nullable=False),
        sa.Column("idempotency_key", sa.String(255), nullable=True),
        sa.Column("created_at", sa.DateTime, server_default=sa.func.now(), nullable=False),
        sa.PrimaryKeyConstraint("event_id", name="pk_bill_of_material_event"),
        sa.ForeignKeyConstraint(
            ["bom_id"],
            ["bill_of_material.bom_id"],
            name="fk_bill_of_material_event_bom",
            ondelete="RESTRICT",
        ),
    )
    op.create_index(
        "idx_bill_of_material_event_bom_created",
        "bill_of_material_event",
        ["bom_id", "created_at"],
    )
    op.execute(
        """
        CREATE FUNCTION reject_bill_of_material_event_mutation()
        RETURNS trigger
        LANGUAGE plpgsql
        AS $$
        BEGIN
            RAISE EXCEPTION 'bill-of-material lifecycle events are append-only'
                USING ERRCODE = '55000';
            RETURN NULL;
        END;
        $$
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_bill_of_material_event_immutable
        BEFORE UPDATE OR DELETE ON bill_of_material_event
        FOR EACH ROW EXECUTE FUNCTION reject_bill_of_material_event_mutation()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_bill_of_material_event_no_truncate
        BEFORE TRUNCATE ON bill_of_material_event
        FOR EACH STATEMENT EXECUTE FUNCTION reject_bill_of_material_event_mutation()
        """
    )


def downgrade() -> None:
    """Remove BOM invariants and empty added storage; never delete history."""
    _assert_downgrade_preserves_bom_history()

    op.drop_table("bill_of_material_event")
    op.execute("DROP FUNCTION reject_bill_of_material_event_mutation()")
    op.drop_table("manufacturing_command_ledger")

    op.drop_constraint("bom_line_bom_id_fkey", "bom_line", type_="foreignkey")
    op.create_foreign_key(
        "bom_line_bom_id_fkey",
        "bom_line",
        "bill_of_material",
        ["bom_id"],
        ["bom_id"],
        ondelete="CASCADE",
    )
    op.drop_constraint("ck_bom_line_sequence_positive", "bom_line", type_="check")
    op.drop_constraint("ck_bom_line_scrap_bounds", "bom_line", type_="check")
    op.drop_constraint("ck_bom_line_quantity_positive", "bom_line", type_="check")
    op.drop_constraint("uq_bom_line_sequence", "bom_line", type_="unique")
    op.drop_constraint("uq_bom_line_component", "bom_line", type_="unique")

    op.drop_constraint(
        "ck_bill_of_material_version_positive", "bill_of_material", type_="check"
    )
    op.execute("DROP INDEX uq_bill_of_material_one_active_per_product")
    op.drop_constraint(
        "uq_bill_of_material_product_version", "bill_of_material", type_="unique"
    )
    op.drop_column("bill_of_material", "updated_by")
    op.drop_column("bill_of_material", "created_by")
