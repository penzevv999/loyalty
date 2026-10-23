\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='12s';
SELECT id FROM loyalty.account WHERE id='b4000000-0000-0000-0000-000000000031' FOR UPDATE;
\echo LOCK_ACQUIRED
SELECT pg_sleep(2);
DO $$
DECLARE cur_balance bigint; cur_version bigint; lot_balance bigint;
BEGIN
 SELECT balance,version INTO STRICT cur_balance,cur_version FROM loyalty.account
 WHERE id='b4000000-0000-0000-0000-000000000031';
 SELECT remaining_quantity INTO STRICT lot_balance FROM loyalty.points_lot
 WHERE id='b4000000-0000-0000-0000-000000000051' FOR UPDATE;
 IF cur_balance<80 OR lot_balance<80 THEN RAISE EXCEPTION 'Worker1 insufficient available points'; END IF;
 INSERT INTO loyalty.operation
 (id,organization_id,membership_id,kind,status,gross_kopeks,cash_kopeks,committed_at,idempotency_scope,idempotency_key,request_hash)
 VALUES('b4000000-0000-0000-0000-000000000042','b4000000-0000-0000-0000-000000000001',
 'b4000000-0000-0000-0000-000000000011','PURCHASE','COMPLETED',8000,0,now(),
 'barista-purchase','worker-one',decode('aabb','hex'));
 INSERT INTO loyalty.ledger_entry
 (id,organization_id,membership_id,operation_id,account_id,entry_type,nominal_quantity,
 account_delta,lot_delta,points_lot_id,account_sequence)
 VALUES('b4000000-0000-0000-0000-000000000062',
 'b4000000-0000-0000-0000-000000000001','b4000000-0000-0000-0000-000000000011',
 'b4000000-0000-0000-0000-000000000042','b4000000-0000-0000-0000-000000000031',
 'POINTS_SPEND',80,-80,-80,'b4000000-0000-0000-0000-000000000051',cur_version+1);
 INSERT INTO infrastructure.outbox_event(organization_id,aggregate_type,aggregate_id,event_type,payload)
 VALUES('b4000000-0000-0000-0000-000000000001','LoyaltyOperation',
 'b4000000-0000-0000-0000-000000000042','LoyaltyPurchaseCompleted','{}'::jsonb);
END $$;
COMMIT;
\echo WORKER_1_FULL_TX_COMMITTED
