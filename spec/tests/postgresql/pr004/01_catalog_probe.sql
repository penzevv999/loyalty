-- Optional *read-only* psql inspection after Flyway V4 on isolated PostgreSQL17.
-- PRIMARY acceptance remains Java Testcontainers integration tests.
BEGIN;
DO $pr004$
DECLARE
  actual_count int;
  missing_count int;
BEGIN
  SELECT count(*) INTO actual_count
  FROM pg_catalog.pg_class c
  JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
  WHERE n.nspname='loyalty' AND c.relkind='r';
  IF actual_count <> 7 THEN
    RAISE EXCEPTION 'expected 7 loyalty tables, found %', actual_count;
  END IF;

  SELECT count(*) INTO missing_count
  FROM (VALUES
    ('program_version'),('account'),('operation'),('points_lot'),
    ('stamp_cycle'),('reward'),('ledger_entry')
  ) v(tbl)
  WHERE to_regclass('loyalty.' || v.tbl) IS NULL;
  IF missing_count <> 0 THEN
    RAISE EXCEPTION 'missing % loyalty tables', missing_count;
  END IF;

  IF to_regclass('infrastructure.outbox_event') IS NULL THEN
    RAISE EXCEPTION 'V3 outbox missing';
  END IF;

  SELECT count(*) INTO actual_count
  FROM pg_catalog.pg_constraint co
  WHERE co.connamespace = 'loyalty'::regnamespace
    AND co.contype = 'f'
    AND co.conname IN (
      'fk_loyalty_program_organization','fk_loyalty_account_membership',
      'fk_loyalty_operation_membership','fk_loyalty_operation_location',
      'fk_loyalty_operation_actor'
    );
  IF actual_count <> 5 THEN
    RAISE EXCEPTION 'expected 5 V2 integration FKs, found %', actual_count;
  END IF;

  SELECT count(*) INTO actual_count
  FROM pg_catalog.pg_trigger t
  JOIN pg_catalog.pg_class c ON c.oid=t.tgrelid
  JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
  WHERE n.nspname='loyalty' AND NOT t.tgisinternal
    AND t.tgname IN (
      'trg_program_version_immutable','trg_ledger_immutable',
      'trg_operation_guard','trg_points_lot_identity',
      'trg_stamp_cycle_identity','trg_reward_identity',
      'trg_apply_ledger_entry'
    );
  IF actual_count <> 7 THEN
    RAISE EXCEPTION 'expected 7 named baseline triggers, found %', actual_count;
  END IF;
END;
$pr004$;
ROLLBACK;
