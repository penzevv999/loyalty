\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='10s';
SELECT id FROM loyalty.account WHERE id='00000000-0000-0000-0000-000000000031' FOR UPDATE;
DO $$
DECLARE cur_balance bigint;
BEGIN
 SELECT balance INTO cur_balance FROM loyalty.account WHERE id='00000000-0000-0000-0000-000000000031';
 IF cur_balance >= 80 THEN
   RAISE EXCEPTION 'DOUBLE_SPEND: second worker can still spend 80 (balance=%)',cur_balance;
 END IF;
 RAISE NOTICE 'SECOND_SPEND_CORRECTLY_REJECTED: available balance=%',cur_balance;
END $$;
ROLLBACK;
\echo WORKER_2_NO_SPEND
