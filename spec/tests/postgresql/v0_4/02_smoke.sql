-- Execute AFTER ERD_02_Loyalty_Engine_v0_3.sql on a fresh PostgreSQL >= 15.
-- Smoke tests: FK/immutability/account projection/lot state/idempotency.
-- Not full business service or concurrency tests; rolls back fixture rows.
\set ON_ERROR_STOP on
BEGIN;

INSERT INTO loyalty.program_version
  (id,organization_id,version_number,program_type,rules)
VALUES
  ('00000000-0000-0000-0000-000000000021',
   '00000000-0000-0000-0000-000000000001',1,'POINTS','{"cashback_pct":5}'::jsonb);
INSERT INTO loyalty.account
  (id,organization_id,membership_id,asset_type)
VALUES
  ('00000000-0000-0000-0000-000000000031',
   '00000000-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000011','POINTS');
INSERT INTO loyalty.operation
  (id,organization_id,membership_id,program_version_id,kind,status,
   gross_kopeks,cash_kopeks,idempotency_scope,idempotency_key,request_hash,
   committed_at,response_snapshot)
VALUES
  ('00000000-0000-0000-0000-000000000041',
   '00000000-0000-0000-0000-000000000001',
   '00000000-0000-0000-0000-000000000011',
   '00000000-0000-0000-0000-000000000021',
   'PURCHASE','COMPLETED',10000,10000,'create-purchase','client-key-1',decode(repeat('ab',32),'hex'),
   now(),'{"operation_id":"test"}'::jsonb);
INSERT INTO loyalty.points_lot
 (id,organization_id,account_id,membership_id,origin_operation_id,
  original_quantity,remaining_quantity,expires_at)
VALUES
 ('00000000-0000-0000-0000-000000000051',
  '00000000-0000-0000-0000-000000000001',
  '00000000-0000-0000-0000-000000000031',
  '00000000-0000-0000-0000-000000000011',
  '00000000-0000-0000-0000-000000000041',100,0,now()+interval '90 days');

-- Projection of earn: both account and lot increase by 100 in the same txn.
INSERT INTO loyalty.ledger_entry
 (id,organization_id,membership_id,operation_id,account_id,
  entry_type,nominal_quantity,account_delta,lot_delta,points_lot_id,account_sequence)
VALUES
 ('00000000-0000-0000-0000-000000000061',
  '00000000-0000-0000-0000-000000000001',
  '00000000-0000-0000-0000-000000000011',
  '00000000-0000-0000-0000-000000000041',
  '00000000-0000-0000-0000-000000000031',
  'POINTS_EARN',100,100,100,
  '00000000-0000-0000-0000-000000000051',1);

DO $$
DECLARE a bigint; v bigint; l bigint;
BEGIN
 SELECT balance,version INTO a,v FROM loyalty.account
  WHERE id='00000000-0000-0000-0000-000000000031';
 SELECT remaining_quantity INTO l FROM loyalty.points_lot
  WHERE id='00000000-0000-0000-0000-000000000051';
 IF (a,v,l) IS DISTINCT FROM (100::bigint,1::bigint,100::bigint) THEN
   RAISE EXCEPTION 'projection mismatch: %, %, %', a,v,l;
 END IF;
END $$;

-- Spend 80; projection must be 20/20, account sequence strictly consecutive.
INSERT INTO loyalty.ledger_entry
 (id,organization_id,membership_id,operation_id,account_id,
  entry_type,nominal_quantity,account_delta,lot_delta,points_lot_id,account_sequence)
VALUES
 ('00000000-0000-0000-0000-000000000062',
  '00000000-0000-0000-0000-000000000001',
  '00000000-0000-0000-0000-000000000011',
  '00000000-0000-0000-0000-000000000041',
  '00000000-0000-0000-0000-000000000031',
  'POINTS_SPEND',80,-80,-80,
  '00000000-0000-0000-0000-000000000051',2);

DO $$
DECLARE a bigint; v bigint; l bigint;
BEGIN
 SELECT balance,version INTO a,v FROM loyalty.account
  WHERE id='00000000-0000-0000-0000-000000000031';
 SELECT remaining_quantity INTO l FROM loyalty.points_lot
  WHERE id='00000000-0000-0000-0000-000000000051';
 IF (a,v,l) IS DISTINCT FROM (20::bigint,2::bigint,20::bigint) THEN
   RAISE EXCEPTION 'spend mismatch: %, %, %', a,v,l;
 END IF;
END $$;

-- Expected failures must be catchable, otherwise tests fail loudly.
DO $$
BEGIN
 BEGIN
   UPDATE loyalty.ledger_entry SET account_delta=7
    WHERE id='00000000-0000-0000-0000-000000000061';
   RAISE EXCEPTION 'FAILED: ledger UPDATE unexpectedly allowed';
 EXCEPTION WHEN check_violation THEN NULL;
 END;
 BEGIN
   UPDATE loyalty.program_version SET rules='{}'::jsonb
    WHERE id='00000000-0000-0000-0000-000000000021';
   RAISE EXCEPTION 'FAILED: program_version UPDATE unexpectedly allowed';
 EXCEPTION WHEN check_violation THEN NULL;
 END;
 BEGIN
   UPDATE loyalty.points_lot SET expires_at=now()+interval '1 year'
    WHERE id='00000000-0000-0000-0000-000000000051';
   RAISE EXCEPTION 'FAILED: lot expiry mutation unexpectedly allowed';
 EXCEPTION WHEN raise_exception THEN
   IF SQLERRM = 'FAILED: lot expiry mutation unexpectedly allowed' THEN RAISE; END IF;
 END;
 BEGIN
   INSERT INTO loyalty.operation
      (id,organization_id,membership_id,kind,status,committed_at,
       idempotency_scope,idempotency_key,request_hash)
   VALUES('00000000-0000-0000-0000-000000000042',
      '00000000-0000-0000-0000-000000000001',
      '00000000-0000-0000-0000-000000000011',
      'PURCHASE','COMPLETED',now(),'create-purchase','client-key-1',decode(repeat('cd',32),'hex'));
   RAISE EXCEPTION 'FAILED: duplicate idempotency key accepted';
 EXCEPTION WHEN unique_violation THEN NULL;
 END;
 BEGIN
   INSERT INTO loyalty.ledger_entry
      (organization_id,membership_id,operation_id,account_id,entry_type,
       nominal_quantity,account_delta,account_sequence)
   VALUES ('00000000-0000-0000-0000-000000000001',
           '00000000-0000-0000-0000-000000000011',
           '00000000-0000-0000-0000-000000000041',
           '00000000-0000-0000-0000-000000000031',
           'POINTS_DEBT_CREATE',1,-1,5);
   RAISE EXCEPTION 'FAILED: sequence gap accepted';
 EXCEPTION WHEN check_violation THEN NULL;
 END;
END $$;

ROLLBACK;
\echo 'PASS: SQL smoke checks completed (fixture rolled back).'
