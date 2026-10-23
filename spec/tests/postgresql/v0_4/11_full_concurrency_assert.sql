\set ON_ERROR_STOP on
DO $$
DECLARE bal bigint;ver bigint;lot_qty bigint;spent bigint;outbox_count bigint;
BEGIN
 SELECT balance,version INTO STRICT bal,ver FROM loyalty.account
  WHERE id='b4000000-0000-0000-0000-000000000031';
 SELECT remaining_quantity INTO STRICT lot_qty FROM loyalty.points_lot
  WHERE id='b4000000-0000-0000-0000-000000000051';
 SELECT count(*) INTO spent FROM loyalty.ledger_entry WHERE account_id=
  'b4000000-0000-0000-0000-000000000031' AND entry_type='POINTS_SPEND';
 SELECT count(*) INTO outbox_count FROM infrastructure.outbox_event WHERE aggregate_id=
  'b4000000-0000-0000-0000-000000000042';
 IF bal<>20 OR ver<>2 OR lot_qty<>20 OR spent<>1 OR outbox_count<>1 THEN
   RAISE EXCEPTION 'Full concurrent transaction wrong: balance %,version %,lot %,spend rows %,outbox %',
   bal,ver,lot_qty,spent,outbox_count;
 END IF;
 RAISE NOTICE 'PASS ADV-07 full concurrency: one spend ledger + one Outbox, balance 20';
END $$;
