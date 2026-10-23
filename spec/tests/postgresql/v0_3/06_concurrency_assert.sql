\set ON_ERROR_STOP on
DO $$
DECLARE a bigint; v bigint; l bigint; spends bigint;
BEGIN
 SELECT balance,version INTO a,v FROM loyalty.account
  WHERE id='00000000-0000-0000-0000-000000000031';
 SELECT remaining_quantity INTO l FROM loyalty.points_lot
  WHERE id='00000000-0000-0000-0000-000000000051';
 SELECT count(*) INTO spends FROM loyalty.ledger_entry
  WHERE account_id='00000000-0000-0000-0000-000000000031' AND entry_type='POINTS_SPEND';
 IF (a,v,l,spends) IS DISTINCT FROM (20::bigint,2::bigint,20::bigint,1::bigint) THEN
   RAISE EXCEPTION 'CONCURRENCY_FAILED: account %, version %, lot %, spend entries %',a,v,l,spends;
 END IF;
END $$;
\echo PASS_CONCURRENT_SPEND_ONE_WINNER
