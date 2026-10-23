# 01 — V4 physical schema and V2/V3 integration

## Seven tables (and no eighth)

| Table | Identity/uniqueness | Key dependencies | Core role |
|---|---|---|---|
| `loyalty.program_version` | PK UUID; UNIQUE org+id, org+version_number | V2 organization | Immutable published loyalty rules (POINTS or STAMPS) |
| `loyalty.account` | PK UUID; UNIQUE org+membership+asset_type | V2 tenant-scoped Membership | Signed balance, sequence version; one POINTS and/or STAMPS account |
| `loyalty.operation` | PK UUID; partial UNIQUE idempotency scope/key and completed CANCEL | V2 Membership, optional V2 Location/Staff; program; original operation | Business command record and immutable completed response |
| `loyalty.points_lot` | PK UUID; org/account scoped | Account, origin Operation | FEFO lots, expiry and remaining_quantity projection |
| `loyalty.stamp_cycle` | PK UUID; UNIQUE org/account/ordinal | Account, Program Version | Snapshot threshold and stamp progress/status |
| `loyalty.reward` | PK UUID; UNIQUE org+stamp_cycle | Cycle, issue/redeem Operations | One reward per cycle, AVAILABLE/REDEEMED/REVOKED |
| `loyalty.ledger_entry` | PK UUID; UNIQUE org/account/sequence | Operation, Account, optional Lot/Cycle/Reward; causal self FKs | Append-only journal and trigger input |

## Exactly five additions to baseline

```sql
ALTER TABLE loyalty.program_version ADD CONSTRAINT fk_loyalty_program_organization
  FOREIGN KEY (organization_id) REFERENCES organizations.organization(id);

ALTER TABLE loyalty.account ADD CONSTRAINT fk_loyalty_account_membership
  FOREIGN KEY (organization_id,membership_id)
  REFERENCES customers.membership(organization_id,id);

ALTER TABLE loyalty.operation ADD CONSTRAINT fk_loyalty_operation_membership
  FOREIGN KEY (organization_id,membership_id)
  REFERENCES customers.membership(organization_id,id);

ALTER TABLE loyalty.operation ADD CONSTRAINT fk_loyalty_operation_location
  FOREIGN KEY (organization_id,location_id)
  REFERENCES organizations.location(organization_id,id);

ALTER TABLE loyalty.operation ADD CONSTRAINT fk_loyalty_operation_actor
  FOREIGN KEY (actor_user_id) REFERENCES identity.staff_user(id);
```

`location_id IS NULL` and `actor_user_id IS NULL` are valid for system-scheduled operations; PostgreSQL composite FK `MATCH SIMPLE` allows NULL location. Cross-tenant non-null location is rejected. Membership is non-null for account and operation.

## Inherited FK closure

- Lot, Stamp Cycle and Reward link to org/member/account through inherited composite FKs.
- Ledger entries must link to an Operation and Account with the **same organization and Membership**; lot/cycle/reward references additionally bind to org/account.
- Causal ledger references are constrained to same org/account.
- Program Version organization FK plus Operation/Cycle `(organization_id,program_version_id)` prevents foreign tenant rule usage.

## Confirmed omission from V4

`infrastructure.outbox_event` is created by V3 and must not appear as a `CREATE TABLE` in V4. The old ERD-02 candidate included a much simpler Outbox definition; **never apply that definition or overwrite V3**. No direct FK to Outbox is introduced. Event publication goes through PR-003 OutboxWriter in future application commands.

## Baseline preservation and known limits

- All original seven CREATE TABLEs, indexes, triggers and functions retain their baseline SQL semantics. Only old Infrastructure CREATE SCHEMA/table/index is omitted and five explicit inter-domain FKs added. Historical comments in old candidate are contextual, not requirements to recreate V1.
- The baseline does not use database constraints to link an account's `asset_type` to every Lot/Cycle/Reward's semantics; it also cannot enforce that operator/membership/location are operational at transaction time. These are documented future service/privilege checks, not permission to ignore them when the engine is implemented.
- FK/index checks in V4 are **schema tests**, not end-to-end tests of any future purchase or cancellation API.
