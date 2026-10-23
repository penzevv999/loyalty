\set ON_ERROR_STOP on
-- Advanced test-only implementation examples for v0.3 schema.
-- IMPORTANT: These helpers do not exist in the production DDL.
-- They demonstrate expected transaction behaviors and verify DB constraints.

CREATE TEMP TABLE test_debt_cases (
  label text PRIMARY KEY,
  organization_id uuid NOT NULL,
  membership_id uuid NOT NULL,
  account_id uuid NOT NULL,
  xlot uuid NOT NULL,
  ylot uuid NOT NULL,
  spend_operation_id uuid NOT NULL,
  spend_entry_id uuid NOT NULL,
  offset_entry_id uuid NOT NULL
) ON COMMIT PRESERVE ROWS;

CREATE OR REPLACE FUNCTION pg_temp.seed_account(
  p_org uuid, p_member uuid, p_account uuid, p_version uuid,
  p_type text DEFAULT 'POINTS', p_threshold integer DEFAULT 5
) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
  INSERT INTO loyalty.program_version(id,organization_id,version_number,program_type,rules)
  VALUES (p_version,p_org,1,p_type,jsonb_build_object('threshold',p_threshold));
  INSERT INTO loyalty.account(id,organization_id,membership_id,asset_type)
  VALUES (p_account,p_org,p_member,p_type);
END $$;

CREATE OR REPLACE FUNCTION pg_temp.new_operation(
  p_org uuid, p_member uuid, p_kind text, p_origin uuid DEFAULT NULL
) RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid := gen_random_uuid();
BEGIN
  INSERT INTO loyalty.operation(id,organization_id,membership_id,kind,status,original_operation_id,committed_at)
  VALUES(v_id,p_org,p_member,p_kind,'COMPLETED',p_origin,transaction_timestamp());
  RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.new_lot(
  p_org uuid,p_member uuid,p_account uuid,p_origin uuid,p_amount bigint,p_expiry timestamptz
) RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid := gen_random_uuid();
BEGIN
  INSERT INTO loyalty.points_lot(id,organization_id,account_id,membership_id,origin_operation_id,
    original_quantity,remaining_quantity,expires_at)
  VALUES(v_id,p_org,p_account,p_member,p_origin,p_amount,0,p_expiry);
  RETURN v_id;
END $$;

-- Insert ledger, letting the actual v0.3 trigger project account and lot state.
CREATE OR REPLACE FUNCTION pg_temp.post_entry(
  p_account uuid,p_operation uuid,p_type text,p_account_delta bigint,
  p_lot uuid DEFAULT NULL,p_lot_delta bigint DEFAULT NULL,
  p_reverses uuid DEFAULT NULL,p_related uuid DEFAULT NULL,p_nominal bigint DEFAULT 0,
  p_cycle uuid DEFAULT NULL,p_reward uuid DEFAULT NULL
) RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE
  v_id uuid := gen_random_uuid();
  v_org uuid; v_member uuid; v_seq bigint;
BEGIN
  SELECT organization_id,membership_id,version INTO STRICT v_org,v_member,v_seq
    FROM loyalty.account WHERE id=p_account FOR UPDATE;
  INSERT INTO loyalty.ledger_entry(
    id,organization_id,membership_id,operation_id,account_id,entry_type,nominal_quantity,
    account_delta,lot_delta,points_lot_id,stamp_cycle_id,reward_id,
    reverses_entry_id,related_entry_id,account_sequence
  ) VALUES(v_id,v_org,v_member,p_operation,p_account,p_type,p_nominal,p_account_delta,
    p_lot_delta,p_lot,p_cycle,p_reward,p_reverses,p_related,v_seq+1);
  RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.setup_debt_case(p_label text,p_y_expiry timestamptz)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE
  v_org uuid := gen_random_uuid(); v_member uuid := gen_random_uuid();
  v_account uuid := gen_random_uuid(); v_ver uuid := gen_random_uuid();
  v_earn uuid; v_spend uuid; v_cancel uuid; v_y_earn uuid;
  v_xlot uuid; v_ylot uuid; v_e_earn uuid; v_e_spend uuid;
  v_e_reverse uuid; v_e_offset uuid;
BEGIN
  PERFORM pg_temp.seed_account(v_org,v_member,v_account,v_ver);
  v_earn := pg_temp.new_operation(v_org,v_member,'PURCHASE');
  v_xlot := pg_temp.new_lot(v_org,v_member,v_account,v_earn,100,now()+interval '30 days');
  v_e_earn := pg_temp.post_entry(v_account,v_earn,'POINTS_EARN',100,v_xlot,100,NULL,NULL,100);
  v_spend := pg_temp.new_operation(v_org,v_member,'PURCHASE');
  v_e_spend := pg_temp.post_entry(v_account,v_spend,'POINTS_SPEND',-80,v_xlot,-80,NULL,NULL,80);
  v_cancel := pg_temp.new_operation(v_org,v_member,'CANCEL',v_earn);
  v_e_reverse := pg_temp.post_entry(v_account,v_cancel,'POINTS_EARN_REVERSE',-100,v_xlot,-20,v_e_earn,NULL,100);
  UPDATE loyalty.points_lot SET state='REVOKED' WHERE id=v_xlot;
  IF (SELECT balance FROM loyalty.account WHERE id=v_account) <> -80 THEN
    RAISE EXCEPTION 'Expected debt -80 immediately after reversing earn';
  END IF;
  v_y_earn := pg_temp.new_operation(v_org,v_member,'PURCHASE');
  v_ylot := pg_temp.new_lot(v_org,v_member,v_account,v_y_earn,100,p_y_expiry);
  -- Y +100 covers debt 80; only 20 is spendable and stored in Y lot.
  PERFORM pg_temp.post_entry(v_account,v_y_earn,'POINTS_EARN',100,v_ylot,20,NULL,v_e_reverse,100);
  v_e_offset := pg_temp.post_entry(v_account,v_y_earn,'POINTS_DEBT_OFFSET',0,NULL,NULL,NULL,v_e_reverse,80);
  IF (SELECT balance FROM loyalty.account WHERE id=v_account) <> 20 OR
     (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=v_ylot) <> 20 THEN
    RAISE EXCEPTION 'Y debt settlement failed';
  END IF;
  INSERT INTO test_debt_cases
  VALUES(p_label,v_org,v_member,v_account,v_xlot,v_ylot,v_spend,v_e_spend,v_e_offset);
END $$;

\echo [ADV 1] FEFO across two lots, ledger rows, outbox in same transaction...
BEGIN;
DO $$
DECLARE
 v_org uuid := gen_random_uuid(); v_mem uuid := gen_random_uuid();
 v_acc uuid := gen_random_uuid(); v_ver uuid := gen_random_uuid();
 v_op uuid; v_spend uuid; v_early uuid; v_late uuid;
 v_lot record; v_needed bigint := 80; v_take bigint;
BEGIN
 PERFORM pg_temp.seed_account(v_org,v_mem,v_acc,v_ver);
 -- Insert late-expiring lot first to detect accidental FIFO instead of FEFO.
 v_op := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 v_late := pg_temp.new_lot(v_org,v_mem,v_acc,v_op,50,now()+interval '20 days');
 PERFORM pg_temp.post_entry(v_acc,v_op,'POINTS_EARN',50,v_late,50,NULL,NULL,50);
 v_op := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 v_early := pg_temp.new_lot(v_org,v_mem,v_acc,v_op,60,now()+interval '10 days');
 PERFORM pg_temp.post_entry(v_acc,v_op,'POINTS_EARN',60,v_early,60,NULL,NULL,60);
 v_spend := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 -- Test-only FEFO algorithm; no native trigger performs this selection.
 FOR v_lot IN SELECT id,remaining_quantity FROM loyalty.points_lot
   WHERE account_id=v_acc AND state='ACTIVE' AND expires_at>transaction_timestamp()
     AND remaining_quantity>0
   ORDER BY expires_at,id FOR UPDATE
 LOOP
   EXIT WHEN v_needed=0;
   v_take := LEAST(v_needed,v_lot.remaining_quantity);
   PERFORM pg_temp.post_entry(v_acc,v_spend,'POINTS_SPEND',-v_take,v_lot.id,-v_take,NULL,NULL,v_take);
   v_needed := v_needed-v_take;
 END LOOP;
 IF v_needed<>0 THEN RAISE EXCEPTION 'FEFO algorithm failed to cover 80'; END IF;
 INSERT INTO infrastructure.outbox_event(organization_id,aggregate_type,aggregate_id,event_type,payload)
 VALUES(v_org,'LoyaltyOperation',v_spend,'LoyaltyPurchaseCompleted','{}'::jsonb);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>30 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=v_early)<>0 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=v_late)<>30 OR
    (SELECT count(*) FROM loyalty.ledger_entry WHERE operation_id=v_spend)<>2 OR
    (SELECT count(*) FROM infrastructure.outbox_event WHERE aggregate_id=v_spend)<>1 THEN
   RAISE EXCEPTION 'FEFO projection/ledger/outbox mismatch';
 END IF;
 RAISE NOTICE 'PASS ADV-01 FEFO: first 60 (earliest), then 20; balance 30';
END $$;
ROLLBACK;

\echo [ADV 2] Expiry after transaction boundary: stale lot must expire before spending...
-- Phase 1 commits earned points with an expiry a moment in the future.
DO $$
DECLARE
 v_org uuid := 'a2000000-0000-0000-0000-000000000001';
 v_mem uuid := 'a2000000-0000-0000-0000-000000000002';
 v_acc uuid := 'a2000000-0000-0000-0000-000000000003';
 v_ver uuid := 'a2000000-0000-0000-0000-000000000004';
 v_op uuid; v_lot uuid;
BEGIN
 PERFORM pg_temp.seed_account(v_org,v_mem,v_acc,v_ver);
 v_op := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 v_lot := pg_temp.new_lot(v_org,v_mem,v_acc,v_op,40,clock_timestamp()+interval '2 seconds');
 PERFORM pg_temp.post_entry(v_acc,v_op,'POINTS_EARN',40,v_lot,40,NULL,NULL,40);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>40 THEN RAISE EXCEPTION 'Expiry setup failed'; END IF;
END $$;
SELECT pg_sleep(2.5);
-- Phase 2: expiry worker delayed; redeem command synchronizes expired lot.
DO $$
DECLARE
 v_org uuid := 'a2000000-0000-0000-0000-000000000001';
 v_mem uuid := 'a2000000-0000-0000-0000-000000000002';
 v_acc uuid := 'a2000000-0000-0000-0000-000000000003';
 v_old uuid; v_fresh uuid; v_expire uuid; v_earn uuid; v_spend uuid;
 v_expected_failure boolean := false;
BEGIN
 SELECT id INTO STRICT v_old FROM loyalty.points_lot WHERE account_id=v_acc;
 IF (SELECT expires_at FROM loyalty.points_lot WHERE id=v_old) >= transaction_timestamp() THEN
   RAISE EXCEPTION 'Expiry clock assumption failed; rerun test';
 END IF;
 v_expire := pg_temp.new_operation(v_org,v_mem,'EXPIRE');
 PERFORM pg_temp.post_entry(v_acc,v_expire,'POINTS_EXPIRE',-40,v_old,-40,NULL,NULL,40);
 UPDATE loyalty.points_lot SET state='EXPIRED' WHERE id=v_old;
 v_earn := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 v_fresh := pg_temp.new_lot(v_org,v_mem,v_acc,v_earn,30,now()+interval '30 days');
 PERFORM pg_temp.post_entry(v_acc,v_earn,'POINTS_EARN',30,v_fresh,30,NULL,NULL,30);
 v_spend := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 PERFORM pg_temp.post_entry(v_acc,v_spend,'POINTS_SPEND',-25,v_fresh,-25,NULL,NULL,25);
 INSERT INTO infrastructure.outbox_event(organization_id,aggregate_type,aggregate_id,event_type,payload)
 VALUES (v_org,'LoyaltyOperation',v_spend,'LoyaltyPurchaseCompleted','{}'::jsonb);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>5 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=v_old)<>0 OR
    (SELECT state FROM loyalty.points_lot WHERE id=v_old)<>'EXPIRED' OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=v_fresh)<>5 THEN
   RAISE EXCEPTION 'Lazy expiry before redemption failed';
 END IF;
 -- A positive restoration into an expired lot must be rejected by SQL trigger.
 BEGIN
   PERFORM pg_temp.post_entry(v_acc,v_spend,'POINTS_RESTORE',10,v_old,10,NULL,NULL,10);
 EXCEPTION WHEN SQLSTATE '23514' THEN
   v_expected_failure := true;
 END;
 IF NOT v_expected_failure THEN RAISE EXCEPTION 'Expired lot accepted +10 restoration!'; END IF;
 RAISE NOTICE 'PASS ADV-02 expiry sync: expired 40, earned 30, spent 25, balance 5';
END $$;

\echo [ADV 3] Earn X -> Spend X -> Cancel X -> Y offsets debt -> Y expires -> Cancel spend...
DO $$ BEGIN PERFORM pg_temp.setup_debt_case('expired',clock_timestamp()+interval '2 seconds'); END $$;
SELECT pg_sleep(2.5);
DO $$
DECLARE r test_debt_cases%ROWTYPE; v_op uuid;
BEGIN
 SELECT * INTO STRICT r FROM test_debt_cases WHERE label='expired';
 IF (SELECT expires_at FROM loyalty.points_lot WHERE id=r.ylot)>=transaction_timestamp() THEN
   RAISE EXCEPTION 'Y expected expired; rerun test';
 END IF;
 v_op := pg_temp.new_operation(r.organization_id,r.membership_id,'EXPIRE');
 PERFORM pg_temp.post_entry(r.account_id,v_op,'POINTS_EXPIRE',-20,r.ylot,-20,NULL,NULL,20);
 UPDATE loyalty.points_lot SET state='EXPIRED' WHERE id=r.ylot;
 v_op := pg_temp.new_operation(r.organization_id,r.membership_id,'CANCEL',r.spend_operation_id);
 PERFORM pg_temp.post_entry(r.account_id,v_op,'POINTS_DEBT_RELEASE_EXPIRED',0,NULL,NULL,
   r.spend_entry_id,r.offset_entry_id,80);
 IF (SELECT balance FROM loyalty.account WHERE id=r.account_id)<>0 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=r.ylot)<>0 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=r.xlot)<>0 THEN
   RAISE EXCEPTION 'Expired Y has resurrected phantom points';
 END IF;
 RAISE NOTICE 'PASS ADV-03 late cancellation after Y expiry: balance zero, no phantom lot';
END $$;

\echo [ADV 4] Same cancellation, but Y is still valid: restore only into Y, not revoked X...
BEGIN;
DO $$
DECLARE r test_debt_cases%ROWTYPE; v_op uuid;
BEGIN
 PERFORM pg_temp.setup_debt_case('valid',clock_timestamp()+interval '10 days');
 SELECT * INTO STRICT r FROM test_debt_cases WHERE label='valid';
 v_op := pg_temp.new_operation(r.organization_id,r.membership_id,'CANCEL',r.spend_operation_id);
 PERFORM pg_temp.post_entry(r.account_id,v_op,'POINTS_DEBT_RELEASE',80,r.ylot,80,
   r.spend_entry_id,r.offset_entry_id,80);
 IF (SELECT balance FROM loyalty.account WHERE id=r.account_id)<>100 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=r.ylot)<>100 OR
    (SELECT state FROM loyalty.points_lot WHERE id=r.xlot)<>'REVOKED' OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=r.xlot)<>0 THEN
   RAISE EXCEPTION 'Debt release nonexpired Y incorrect';
 END IF;
 RAISE NOTICE 'PASS ADV-04 release valid Y, not revoked X; available 100';
END $$;
ROLLBACK;

\echo [ADV 5] Stamp threshold 5 -> 7, reward issuance and one-time redemption...
BEGIN;
DO $$
DECLARE
 v_org uuid := gen_random_uuid();v_mem uuid:=gen_random_uuid();v_acc uuid:=gen_random_uuid();
 v_old_ver uuid:=gen_random_uuid();v_new_ver uuid:=gen_random_uuid();
 v_old_cycle uuid:=gen_random_uuid();v_new_cycle uuid:=gen_random_uuid();
 v_reward uuid:=gen_random_uuid();v_op uuid;v_redeem uuid;
BEGIN
 PERFORM pg_temp.seed_account(v_org,v_mem,v_acc,v_old_ver,'STAMPS',5);
 INSERT INTO loyalty.stamp_cycle(id,organization_id,account_id,membership_id,program_version_id,ordinal,threshold,progress)
 VALUES (v_old_cycle,v_org,v_acc,v_mem,v_old_ver,1,5,0);
 v_op := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 PERFORM pg_temp.post_entry(v_acc,v_op,'STAMP_EARN',4,NULL,NULL,NULL,NULL,4,v_old_cycle);
 UPDATE loyalty.stamp_cycle SET progress=4 WHERE id=v_old_cycle;
 INSERT INTO loyalty.program_version(id,organization_id,version_number,program_type,rules)
 VALUES(v_new_ver,v_org,2,'STAMPS','{"threshold":7}'::jsonb);
 v_op := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 -- One of three newly bought coffees completes the old 5-stamp cycle.
 PERFORM pg_temp.post_entry(v_acc,v_op,'STAMP_EARN',1,NULL,NULL,NULL,NULL,1,v_old_cycle);
 UPDATE loyalty.stamp_cycle SET progress=5,status='COMPLETED' WHERE id=v_old_cycle;
 INSERT INTO loyalty.reward(id,organization_id,account_id,membership_id,stamp_cycle_id,issued_operation_id)
 VALUES(v_reward,v_org,v_acc,v_mem,v_old_cycle,v_op);
 PERFORM pg_temp.post_entry(v_acc,v_op,'STAMP_REWARD_CONSUME',-5,NULL,NULL,NULL,NULL,5,v_old_cycle);
 PERFORM pg_temp.post_entry(v_acc,v_op,'REWARD_ISSUE',0,NULL,NULL,NULL,NULL,1,v_old_cycle,v_reward);
 INSERT INTO loyalty.stamp_cycle(id,organization_id,account_id,membership_id,program_version_id,ordinal,threshold,progress)
 VALUES(v_new_cycle,v_org,v_acc,v_mem,v_new_ver,2,7,2);
 PERFORM pg_temp.post_entry(v_acc,v_op,'STAMP_EARN',2,NULL,NULL,NULL,NULL,2,v_new_cycle);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>2 OR
    (SELECT progress FROM loyalty.stamp_cycle WHERE id=v_old_cycle)<>5 OR
    (SELECT threshold FROM loyalty.stamp_cycle WHERE id=v_new_cycle)<>7 OR
    (SELECT progress FROM loyalty.stamp_cycle WHERE id=v_new_cycle)<>2 OR
    (SELECT count(*) FROM loyalty.reward WHERE stamp_cycle_id=v_old_cycle)<>1 THEN
   RAISE EXCEPTION 'Stamp cycle switch/issuance wrong';
 END IF;
 v_redeem := pg_temp.new_operation(v_org,v_mem,'REWARD_ONLY');
 UPDATE loyalty.reward SET status='REDEEMED',redeemed_operation_id=v_redeem
 WHERE id=v_reward AND status='AVAILABLE';
 IF NOT FOUND THEN RAISE EXCEPTION 'First reward redemption failed'; END IF;
 PERFORM pg_temp.post_entry(v_acc,v_redeem,'REWARD_REDEEM',0,NULL,NULL,NULL,NULL,1,v_old_cycle,v_reward);
 UPDATE loyalty.reward SET status='REDEEMED' WHERE id=v_reward AND status='AVAILABLE';
 IF FOUND THEN RAISE EXCEPTION 'Second reward redemption incorrectly succeeded'; END IF;
 IF (SELECT count(*) FROM loyalty.ledger_entry WHERE reward_id=v_reward AND entry_type='REWARD_REDEEM')<>1 THEN
   RAISE EXCEPTION 'Redemption ledger duplicated';
 END IF;
 RAISE NOTICE 'PASS ADV-05 old cycle 5 + new 2/7, reward redeemed once';
END $$;
ROLLBACK;

\echo [ADV 6] Injected failure rolls back operation, ledger, projection and Outbox...
BEGIN;
DO $$
DECLARE
 v_org uuid:=gen_random_uuid();v_mem uuid:=gen_random_uuid();v_acc uuid:=gen_random_uuid();
 v_ver uuid:=gen_random_uuid();v_earn uuid;v_lot uuid;v_badop uuid;
 v_before_ops bigint;v_before_ledger bigint;v_before_outbox bigint;
BEGIN
 PERFORM pg_temp.seed_account(v_org,v_mem,v_acc,v_ver);
 v_earn := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
 v_lot := pg_temp.new_lot(v_org,v_mem,v_acc,v_earn,50,now()+interval '10 days');
 PERFORM pg_temp.post_entry(v_acc,v_earn,'POINTS_EARN',50,v_lot,50,NULL,NULL,50);
 SELECT count(*) INTO v_before_ops FROM loyalty.operation WHERE organization_id=v_org;
 SELECT count(*) INTO v_before_ledger FROM loyalty.ledger_entry WHERE organization_id=v_org;
 SELECT count(*) INTO v_before_outbox FROM infrastructure.outbox_event WHERE organization_id=v_org;
 BEGIN
   v_badop := pg_temp.new_operation(v_org,v_mem,'PURCHASE');
   PERFORM pg_temp.post_entry(v_acc,v_badop,'POINTS_SPEND',-30,v_lot,-30,NULL,NULL,30);
   INSERT INTO infrastructure.outbox_event(organization_id,aggregate_type,aggregate_id,event_type,payload)
   VALUES(v_org,'LoyaltyOperation',v_badop,'LoyaltyPurchaseCompleted','{}'::jsonb);
   RAISE EXCEPTION 'TEST_ONLY_ABORT';
 EXCEPTION WHEN raise_exception THEN
   IF SQLERRM<>'TEST_ONLY_ABORT' THEN RAISE; END IF;
 END;
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>50 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=v_lot)<>50 OR
    (SELECT count(*) FROM loyalty.operation WHERE organization_id=v_org)<>v_before_ops OR
    (SELECT count(*) FROM loyalty.ledger_entry WHERE organization_id=v_org)<>v_before_ledger OR
    (SELECT count(*) FROM infrastructure.outbox_event WHERE organization_id=v_org)<>v_before_outbox THEN
   RAISE EXCEPTION 'Rollback leaked effects';
 END IF;
 RAISE NOTICE 'PASS ADV-06 injected error rolls back spend + outbox';
END $$;
ROLLBACK;

\echo PASS: 6 advanced scenarios completed (test-only SQL procedures).
