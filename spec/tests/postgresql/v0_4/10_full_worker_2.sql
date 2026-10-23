\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='12s';
SELECT id FROM loyalty.account WHERE id='b4000000-0000-0000-0000-000000000031' FOR UPDATE;
DO $$
DECLARE bal bigint; qty bigint;
BEGIN
 SELECT balance INTO STRICT bal FROM loyalty.account WHERE id='b4000000-0000-0000-0000-000000000031';
 SELECT remaining_quantity INTO STRICT qty FROM loyalty.points_lot
 WHERE id='b4000000-0000-0000-0000-000000000051';
 IF bal >=80 AND qty>=80 THEN RAISE EXCEPTION 'BUG: second 80-point spend should have been refused'; END IF;
 IF bal<>20 OR qty<>20 THEN RAISE EXCEPTION 'Unexpected post-lock state: account %, lot %',bal,qty; END IF;
 RAISE NOTICE 'SECOND_FULL_SPEND_CORRECTLY_REJECTED balance=% lot=%',bal,qty;
END $$;
ROLLBACK;
\echo WORKER_2_NO_SPEND
