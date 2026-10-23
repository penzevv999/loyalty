\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='10s';
SELECT id FROM loyalty.account WHERE id='00000000-0000-0000-0000-000000000031' FOR UPDATE;
\echo LOCK_ACQUIRED
SELECT pg_sleep(2);
DO $$
DECLARE cur_balance bigint; cur_version bigint;
BEGIN
 SELECT balance,version INTO cur_balance,cur_version FROM loyalty.account
  WHERE id='00000000-0000-0000-0000-000000000031';
 IF cur_balance < 80 THEN RAISE EXCEPTION 'Insufficient points for first spending'; END IF;
 INSERT INTO loyalty.operation (id,organization_id,membership_id,program_version_id,kind,status,gross_kopeks,cash_kopeks,committed_at) VALUES
 ('00000000-0000-0000-0000-000000000042','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000011','00000000-0000-0000-0000-000000000021','PURCHASE','COMPLETED',8000,0,now());
 INSERT INTO loyalty.ledger_entry (id,organization_id,membership_id,operation_id,account_id,entry_type,nominal_quantity,account_delta,lot_delta,points_lot_id,account_sequence) VALUES
 ('00000000-0000-0000-0000-000000000062','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000011','00000000-0000-0000-0000-000000000042','00000000-0000-0000-0000-000000000031','POINTS_SPEND',80,-80,-80,'00000000-0000-0000-0000-000000000051',cur_version+1);
END $$;
COMMIT;
\echo WORKER_1_SPEND_80_COMMITTED
