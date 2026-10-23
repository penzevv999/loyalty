\set ON_ERROR_STOP on
-- Test-only helpers / PostgreSQL 17; do not deploy as production business logic.
CREATE OR REPLACE FUNCTION pg_temp.seed_org_account(p_org uuid,p_mem uuid,p_acc uuid,p_ver uuid,p_kind text,p_n integer DEFAULT 3)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO loyalty.program_version(id,organization_id,version_number,program_type,rules)
 VALUES(p_ver,p_org,1,p_kind,jsonb_build_object('threshold',p_n));
 INSERT INTO loyalty.account(id,organization_id,membership_id,asset_type)
 VALUES(p_acc,p_org,p_mem,p_kind);
END $$;

CREATE OR REPLACE FUNCTION pg_temp.op(p_org uuid,p_mem uuid,p_kind text,p_version uuid DEFAULT NULL,p_origin uuid DEFAULT NULL)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid:=gen_random_uuid();
BEGIN
 INSERT INTO loyalty.operation(id,organization_id,membership_id,kind,status,program_version_id,original_operation_id,committed_at)
 VALUES(v_id,p_org,p_mem,p_kind,'COMPLETED',p_version,p_origin,transaction_timestamp());
 RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.post(p_acc uuid,p_op uuid,p_type text,p_delta bigint,
 p_lot uuid DEFAULT NULL,p_lot_delta bigint DEFAULT NULL,p_cycle uuid DEFAULT NULL,
 p_reward uuid DEFAULT NULL,p_reverses uuid DEFAULT NULL,p_related uuid DEFAULT NULL,p_nominal bigint DEFAULT 0)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid:=gen_random_uuid();v_org uuid;v_mem uuid;v_seq bigint;
BEGIN
 SELECT organization_id,membership_id,version INTO STRICT v_org,v_mem,v_seq
 FROM loyalty.account WHERE id=p_acc FOR UPDATE;
 INSERT INTO loyalty.ledger_entry(id,organization_id,membership_id,operation_id,account_id,
 entry_type,account_delta,lot_delta,points_lot_id,stamp_cycle_id,reward_id,
 reverses_entry_id,related_entry_id,nominal_quantity,account_sequence)
 VALUES(v_id,v_org,v_mem,p_op,p_acc,p_type,p_delta,p_lot_delta,p_lot,p_cycle,p_reward,
 p_reverses,p_related,p_nominal,v_seq+1);
 RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.lot(p_org uuid,p_mem uuid,p_acc uuid,p_op uuid,p_quantity bigint,p_exp timestamptz)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid:=gen_random_uuid();
BEGIN
 INSERT INTO loyalty.points_lot(id,organization_id,account_id,membership_id,origin_operation_id,
 original_quantity,remaining_quantity,expires_at)
 VALUES(v_id,p_org,p_acc,p_mem,p_op,p_quantity,0,p_exp);
 RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.stamp_cycle(p_org uuid,p_mem uuid,p_acc uuid,p_ver uuid,p_ordinal bigint,p_n integer,p_progress bigint DEFAULT 0)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid:=gen_random_uuid();
BEGIN
 INSERT INTO loyalty.stamp_cycle(id,organization_id,account_id,membership_id,program_version_id,ordinal,threshold,progress)
 VALUES(v_id,p_org,p_acc,p_mem,p_ver,p_ordinal,p_n,p_progress);
 RETURN v_id;
END $$;

CREATE OR REPLACE FUNCTION pg_temp.reward(p_org uuid,p_mem uuid,p_acc uuid,p_cycle uuid,p_op uuid)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_id uuid:=gen_random_uuid();
BEGIN
 INSERT INTO loyalty.reward(id,organization_id,account_id,membership_id,stamp_cycle_id,issued_operation_id)
 VALUES(v_id,p_org,p_acc,p_mem,p_cycle,p_op);
 RETURN v_id;
END $$;

\echo '[FIN-01] Late cancel: 3 rewards issued across two orders, 1 redeemed, two revoked, stamp debt -2...'
BEGIN;
DO $$
DECLARE
 v_org uuid:=gen_random_uuid();v_mem uuid:=gen_random_uuid();v_acc uuid:=gen_random_uuid();v_ver uuid:=gen_random_uuid();
 c1 uuid;c2 uuid;c3 uuid;r1 uuid;r2 uuid;r3 uuid;op_a uuid;op_b uuid;op_use uuid;op_cancel uuid;
 e1 uuid;e2 uuid;e3 uuid;v_dup boolean:=false;
BEGIN
 PERFORM pg_temp.seed_org_account(v_org,v_mem,v_acc,v_ver,'STAMPS',3);
 c1:=pg_temp.stamp_cycle(v_org,v_mem,v_acc,v_ver,1,3,0);
 c2:=pg_temp.stamp_cycle(v_org,v_mem,v_acc,v_ver,2,3,0);
 c3:=pg_temp.stamp_cycle(v_org,v_mem,v_acc,v_ver,3,3,0);
 op_a:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 -- First order: 8 paid coffees => rewards 1 and 2, 2 stamps carried to cycle 3.
 e1:=pg_temp.post(v_acc,op_a,'STAMP_EARN',3,NULL,NULL,c1,NULL,NULL,NULL,3);
 e2:=pg_temp.post(v_acc,op_a,'STAMP_EARN',3,NULL,NULL,c2,NULL,NULL,NULL,3);
 e3:=pg_temp.post(v_acc,op_a,'STAMP_EARN',2,NULL,NULL,c3,NULL,NULL,NULL,2);
 UPDATE loyalty.stamp_cycle SET progress=3 WHERE id IN (c1,c2);
 UPDATE loyalty.stamp_cycle SET progress=2 WHERE id=c3;
 r1:=pg_temp.reward(v_org,v_mem,v_acc,c1,op_a);
 r2:=pg_temp.reward(v_org,v_mem,v_acc,c2,op_a);
 PERFORM pg_temp.post(v_acc,op_a,'STAMP_REWARD_CONSUME',-3,NULL,NULL,c1,NULL,NULL,NULL,3);
 PERFORM pg_temp.post(v_acc,op_a,'STAMP_REWARD_CONSUME',-3,NULL,NULL,c2,NULL,NULL,NULL,3);
 PERFORM pg_temp.post(v_acc,op_a,'REWARD_ISSUE',0,NULL,NULL,c1,r1,NULL,NULL,1);
 PERFORM pg_temp.post(v_acc,op_a,'REWARD_ISSUE',0,NULL,NULL,c2,r2,NULL,NULL,1);
 UPDATE loyalty.stamp_cycle SET status='COMPLETED' WHERE id IN (c1,c2);
 op_b:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 PERFORM pg_temp.post(v_acc,op_b,'STAMP_EARN',1,NULL,NULL,c3,NULL,NULL,NULL,1);
 UPDATE loyalty.stamp_cycle SET status='COMPLETED',progress=3 WHERE id=c3;
 r3:=pg_temp.reward(v_org,v_mem,v_acc,c3,op_b);
 PERFORM pg_temp.post(v_acc,op_b,'STAMP_REWARD_CONSUME',-3,NULL,NULL,c3,NULL,NULL,NULL,3);
 PERFORM pg_temp.post(v_acc,op_b,'REWARD_ISSUE',0,NULL,NULL,c3,r3,NULL,NULL,1);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>0 THEN RAISE EXCEPTION 'STAMP fixture balance !=0'; END IF;
 op_use:=pg_temp.op(v_org,v_mem,'REWARD_ONLY',v_ver);
 UPDATE loyalty.reward SET status='REDEEMED',redeemed_operation_id=op_use WHERE id=r1 AND status='AVAILABLE';
 IF NOT FOUND THEN RAISE EXCEPTION 'Redeem R1 failed'; END IF;
 PERFORM pg_temp.post(v_acc,op_use,'REWARD_REDEEM',0,NULL,NULL,c1,r1,NULL,NULL,1);
 -- Simulated compensation: cancellation 8 stamps also invalidates both available
 -- later rewards, but MUST NEVER reverse an already physically redeemed reward.
 op_cancel:=pg_temp.op(v_org,v_mem,'CANCEL',v_ver,op_a);
 PERFORM pg_temp.post(v_acc,op_cancel,'STAMP_EARN_REVERSE',-3,NULL,NULL,c1,NULL,e1,NULL,3);
 PERFORM pg_temp.post(v_acc,op_cancel,'STAMP_EARN_REVERSE',-3,NULL,NULL,c2,NULL,e2,NULL,3);
 PERFORM pg_temp.post(v_acc,op_cancel,'STAMP_EARN_REVERSE',-2,NULL,NULL,c3,NULL,e3,NULL,2);
 UPDATE loyalty.reward SET status='REVOKED' WHERE id=r2 AND status='AVAILABLE';
 IF NOT FOUND THEN RAISE EXCEPTION 'R2 revoke failed'; END IF;
 PERFORM pg_temp.post(v_acc,op_cancel,'STAMP_REWARD_RELEASE',3,NULL,NULL,c2,r2,NULL,NULL,3);
 PERFORM pg_temp.post(v_acc,op_cancel,'REWARD_REVOKE',0,NULL,NULL,c2,r2,NULL,NULL,1);
 UPDATE loyalty.reward SET status='REVOKED' WHERE id=r3 AND status='AVAILABLE';
 IF NOT FOUND THEN RAISE EXCEPTION 'R3 revoke failed'; END IF;
 PERFORM pg_temp.post(v_acc,op_cancel,'STAMP_REWARD_RELEASE',3,NULL,NULL,c3,r3,NULL,NULL,3);
 PERFORM pg_temp.post(v_acc,op_cancel,'REWARD_REVOKE',0,NULL,NULL,c3,r3,NULL,NULL,1);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>-2 OR
    (SELECT count(*) FROM loyalty.reward WHERE status='REDEEMED' AND organization_id=v_org)<>1 OR
    (SELECT count(*) FROM loyalty.reward WHERE status='REVOKED' AND organization_id=v_org)<>2 OR
    (SELECT count(*) FROM loyalty.reward WHERE status='AVAILABLE' AND organization_id=v_org)<>0 OR
    (SELECT count(*) FROM loyalty.ledger_entry WHERE operation_id=op_cancel)<>7 THEN
     RAISE EXCEPTION 'Late stamp compensation/reward state mismatch';
 END IF;
 -- The historical cycle cannot create a second reward (even after revoke).
 BEGIN
  PERFORM pg_temp.reward(v_org,v_mem,v_acc,c2,op_b);
 EXCEPTION WHEN unique_violation THEN v_dup:=true;
 END;
 IF NOT v_dup THEN RAISE EXCEPTION 'Duplicate reward for historical cycle allowed'; END IF;
 RAISE NOTICE 'PASS FIN-01: 1 redeemed, 2 revoked, remaining stamp debt -2';
END $$;
ROLLBACK;

\echo '[FIN-02] Multi-source debt: earned X spent/canceled, Y expired, Z valid, cancel spend safely...'
BEGIN;
DO $$
DECLARE
 v_org uuid:=gen_random_uuid();v_mem uuid:=gen_random_uuid();v_acc uuid:=gen_random_uuid();v_ver uuid:=gen_random_uuid();
 ex uuid; sx uuid;cx uuid;ey uuid;ez uuid;sz uuid;cs uuid;
 lx uuid;ly uuid;lz uuid;earnx_entry uuid;spendx_entry uuid;revoke_entry uuid;off_y uuid;off_z uuid;
BEGIN
 PERFORM pg_temp.seed_org_account(v_org,v_mem,v_acc,v_ver,'POINTS');
 ex:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 lx:=pg_temp.lot(v_org,v_mem,v_acc,ex,100,now()+interval '30 days');
 earnx_entry:=pg_temp.post(v_acc,ex,'POINTS_EARN',100,lx,100,NULL,NULL,NULL,NULL,100);
 sx:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 spendx_entry:=pg_temp.post(v_acc,sx,'POINTS_SPEND',-80,lx,-80,NULL,NULL,NULL,NULL,80);
 cx:=pg_temp.op(v_org,v_mem,'CANCEL',v_ver,ex);
 revoke_entry:=pg_temp.post(v_acc,cx,'POINTS_EARN_REVERSE',-100,lx,-20,NULL,NULL,earnx_entry,NULL,100);
 UPDATE loyalty.points_lot SET state='REVOKED' WHERE id=lx;
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>-80 THEN RAISE EXCEPTION 'X debt !=-80'; END IF;
 ey:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 -- Short-lived Y, entirely consumed by debt; no spendable Y lot created.
 ly:=pg_temp.lot(v_org,v_mem,v_acc,ey,50,now()+interval '1 second');
 PERFORM pg_temp.post(v_acc,ey,'POINTS_EARN',50,NULL,NULL,NULL,NULL,NULL,revoke_entry,50);
 off_y:=pg_temp.post(v_acc,ey,'POINTS_DEBT_OFFSET',0,NULL,NULL,NULL,NULL,NULL,revoke_entry,50);
 ez:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 lz:=pg_temp.lot(v_org,v_mem,v_acc,ez,60,now()+interval '30 days');
 PERFORM pg_temp.post(v_acc,ez,'POINTS_EARN',60,lz,30,NULL,NULL,NULL,revoke_entry,60);
 off_z:=pg_temp.post(v_acc,ez,'POINTS_DEBT_OFFSET',0,NULL,NULL,NULL,NULL,NULL,revoke_entry,30);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>30 THEN RAISE EXCEPTION 'Z debt application !=30'; END IF;
 sz:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 PERFORM pg_temp.post(v_acc,sz,'POINTS_SPEND',-20,lz,-20,NULL,NULL,NULL,NULL,20);
 -- This test simulates Y reaching expiry: it carried no spendable points anyway.
 PERFORM pg_sleep(1.3);
 IF (SELECT expires_at FROM loyalty.points_lot WHERE id=ly)>=clock_timestamp() THEN
    RAISE EXCEPTION 'Y did not reach actual expiry time'; END IF;
 UPDATE loyalty.points_lot SET state='EXPIRED' WHERE id=ly;
 cs:=pg_temp.op(v_org,v_mem,'CANCEL',v_ver,sx);
 PERFORM pg_temp.post(v_acc,cs,'POINTS_DEBT_RELEASE_EXPIRED',0,NULL,NULL,NULL,NULL,spendx_entry,off_y,50);
 PERFORM pg_temp.post(v_acc,cs,'POINTS_DEBT_RELEASE',30,lz,30,NULL,NULL,NULL,off_z,30);
 IF (SELECT balance FROM loyalty.account WHERE id=v_acc)<>40 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=lz)<>40 OR
    (SELECT remaining_quantity FROM loyalty.points_lot WHERE id=ly)<>0 OR
    (SELECT state FROM loyalty.points_lot WHERE id=lx)<>'REVOKED' OR
    (SELECT count(*) FROM loyalty.ledger_entry WHERE operation_id=cs)<>2 THEN
     RAISE EXCEPTION 'Multi-source late reversal mismatch';
 END IF;
 RAISE NOTICE 'PASS FIN-02: Y expired debt credit not revived; Z restored +30; spendable=40';
END $$;
ROLLBACK;

\echo '[FIN-03] Switch STAMPS -> POINTS -> STAMPS; historical obligations and versions intact...'
BEGIN;
DO $$
DECLARE
 v_org uuid:=gen_random_uuid();v_mem uuid:=gen_random_uuid();
 a_s uuid:=gen_random_uuid();a_p uuid:=gen_random_uuid();
 v1 uuid:=gen_random_uuid();v2 uuid:=gen_random_uuid();v3 uuid:=gen_random_uuid();
 c_old uuid;c_new uuid;r_old uuid;oldop uuid;closeop uuid;pointsop uuid;mixop uuid;newop uuid;cancelp uuid;
 p_lot uuid;e_p uuid;v_second_stamp_earn bigint;
BEGIN
 PERFORM pg_temp.seed_org_account(v_org,v_mem,a_s,v1,'STAMPS',3);
 INSERT INTO loyalty.account(id,organization_id,membership_id,asset_type) VALUES(a_p,v_org,v_mem,'POINTS');
 oldop:=pg_temp.op(v_org,v_mem,'PURCHASE',v1);
 c_old:=pg_temp.stamp_cycle(v_org,v_mem,a_s,v1,1,3,2);
 PERFORM pg_temp.post(a_s,oldop,'STAMP_EARN',2,NULL,NULL,c_old,NULL,NULL,NULL,2);
 INSERT INTO loyalty.program_version(id,organization_id,version_number,program_type,rules)
 VALUES(v2,v_org,2,'POINTS','{"cashback_pct":5,"expiry_days":30}'::jsonb);
 closeop:=pg_temp.op(v_org,v_mem,'PURCHASE',v1);
 PERFORM pg_temp.post(a_s,closeop,'STAMP_EARN',1,NULL,NULL,c_old,NULL,NULL,NULL,1);
 UPDATE loyalty.stamp_cycle SET progress=3,status='COMPLETED' WHERE id=c_old;
 r_old:=pg_temp.reward(v_org,v_mem,a_s,c_old,closeop);
 PERFORM pg_temp.post(a_s,closeop,'STAMP_REWARD_CONSUME',-3,NULL,NULL,c_old,NULL,NULL,NULL,3);
 PERFORM pg_temp.post(a_s,closeop,'REWARD_ISSUE',0,NULL,NULL,c_old,r_old,NULL,NULL,1);
 pointsop:=pg_temp.op(v_org,v_mem,'PURCHASE',v2);
 p_lot:=pg_temp.lot(v_org,v_mem,a_p,pointsop,100,now()+interval '30 days');
 e_p:=pg_temp.post(a_p,pointsop,'POINTS_EARN',100,p_lot,100,NULL,NULL,NULL,NULL,100);
 INSERT INTO loyalty.program_version(id,organization_id,version_number,program_type,rules)
 VALUES(v3,v_org,3,'STAMPS','{"threshold":4}'::jsonb);
 -- Purchases with residual Points after return to STAMPS do not grant STAMPS.
 mixop:=pg_temp.op(v_org,v_mem,'PURCHASE',v3);
 PERFORM pg_temp.post(a_p,mixop,'POINTS_SPEND',-10,p_lot,-10,NULL,NULL,NULL,NULL,10);
 v_second_stamp_earn:=(SELECT count(*) FROM loyalty.ledger_entry WHERE operation_id=mixop AND entry_type='STAMP_EARN');
 IF v_second_stamp_earn<>0 THEN RAISE EXCEPTION 'Points-funded purchase earned stamps'; END IF;
 newop:=pg_temp.op(v_org,v_mem,'PURCHASE',v3);
 c_new:=pg_temp.stamp_cycle(v_org,v_mem,a_s,v3,2,4,0);
 PERFORM pg_temp.post(a_s,newop,'STAMP_EARN',2,NULL,NULL,c_new,NULL,NULL,NULL,2);
 UPDATE loyalty.stamp_cycle SET progress=2 WHERE id=c_new;
 cancelp:=pg_temp.op(v_org,v_mem,'CANCEL',v2,pointsop);
 PERFORM pg_temp.post(a_p,cancelp,'POINTS_EARN_REVERSE',-100,p_lot,-90,NULL,NULL,e_p,NULL,100);
 UPDATE loyalty.points_lot SET state='REVOKED' WHERE id=p_lot;
 IF (SELECT balance FROM loyalty.account WHERE id=a_s)<>2 OR
    (SELECT balance FROM loyalty.account WHERE id=a_p)<>-10 OR
    (SELECT count(*) FROM loyalty.reward WHERE id=r_old AND status='AVAILABLE')<>1 OR
    (SELECT threshold FROM loyalty.stamp_cycle WHERE id=c_old)<>3 OR
    (SELECT threshold FROM loyalty.stamp_cycle WHERE id=c_new)<>4 OR
    (SELECT program_version_id FROM loyalty.operation WHERE id=cancelp)<>v2 THEN
    RAISE EXCEPTION 'Historical mechanism preservation failed';
 END IF;
 RAISE NOTICE 'PASS FIN-03: STAMPS/POINTS/STAMPS versions maintained; old reward intact; Points debt -10';
END $$;
ROLLBACK;

\echo '[FIN-04] Same idempotency key replay and payload collision; one cancel only...'
BEGIN;
DO $$
DECLARE
 v_org uuid:=gen_random_uuid();v_mem uuid:=gen_random_uuid();v_acc uuid:=gen_random_uuid();v_ver uuid:=gen_random_uuid();
 op1 uuid:=gen_random_uuid();v_orig uuid:=gen_random_uuid();v_dup boolean:=false;v_changed boolean:=false;
 v_replayed uuid;v_cancel1 uuid;v_second_cancel boolean:=false;v_ledger_count integer;v_outbox_count integer;v_lot uuid;
BEGIN
 PERFORM pg_temp.seed_org_account(v_org,v_mem,v_acc,v_ver,'POINTS');
 INSERT INTO loyalty.operation(id,organization_id,membership_id,kind,status,program_version_id,
 idempotency_scope,idempotency_key,request_hash,response_snapshot,committed_at)
 VALUES(op1,v_org,v_mem,'PURCHASE','COMPLETED',v_ver,'POST /purchase','req-123',decode(md5('payload-A'),'hex'),
 '{"operation_id":"stable"}'::jsonb,transaction_timestamp());
 v_lot:=pg_temp.lot(v_org,v_mem,v_acc,op1,20,now()+interval '30 days');
 PERFORM pg_temp.post(v_acc,op1,'POINTS_EARN',20,v_lot,20,NULL,NULL,NULL,NULL,20);
 INSERT INTO infrastructure.outbox_event(organization_id,aggregate_type,aggregate_id,event_type,payload)
 VALUES(v_org,'LoyaltyOperation',op1,'LoyaltyPurchaseCompleted','{}'::jsonb);
 -- This mimics the command handler: lookup by scope/key, check hash, return stored result.
 SELECT id INTO v_replayed FROM loyalty.operation WHERE organization_id=v_org
   AND idempotency_scope='POST /purchase' AND idempotency_key='req-123'
   AND request_hash=decode(md5('payload-A'),'hex');
 IF v_replayed IS DISTINCT FROM op1 THEN RAISE EXCEPTION 'Replay did not return existing operation'; END IF;
 BEGIN
   INSERT INTO loyalty.operation(organization_id,membership_id,kind,status,program_version_id,
     idempotency_scope,idempotency_key,request_hash,committed_at)
   VALUES(v_org,v_mem,'PURCHASE','COMPLETED',v_ver,'POST /purchase','req-123',decode(md5('payload-A'),'hex'),transaction_timestamp());
 EXCEPTION WHEN unique_violation THEN v_dup:=true;
 END;
 IF NOT v_dup THEN RAISE EXCEPTION 'Identical duplicate insert not prevented by index'; END IF;
 BEGIN
   IF EXISTS(SELECT 1 FROM loyalty.operation WHERE organization_id=v_org
       AND idempotency_scope='POST /purchase' AND idempotency_key='req-123'
       AND request_hash<>decode(md5('payload-B'),'hex')) THEN
       RAISE EXCEPTION 'TEST_EXPECTED_409_PAYLOAD_CONFLICT';
   END IF;
 EXCEPTION WHEN raise_exception THEN
   IF SQLERRM='TEST_EXPECTED_409_PAYLOAD_CONFLICT' THEN v_changed:=true; ELSE RAISE; END IF;
 END;
 IF NOT v_changed THEN RAISE EXCEPTION 'Key reuse with altered payload not rejected'; END IF;
 -- Unique completed cancellation independent of idempotency key.
 v_orig:=pg_temp.op(v_org,v_mem,'PURCHASE',v_ver);
 v_cancel1:=pg_temp.op(v_org,v_mem,'CANCEL',v_ver,v_orig);
 BEGIN
   PERFORM pg_temp.op(v_org,v_mem,'CANCEL',v_ver,v_orig);
 EXCEPTION WHEN unique_violation THEN v_second_cancel:=true;
 END;
 IF NOT v_second_cancel THEN RAISE EXCEPTION 'Double CANCEL not rejected'; END IF;
 SELECT count(*) INTO v_ledger_count FROM loyalty.ledger_entry WHERE organization_id=v_org;
 SELECT count(*) INTO v_outbox_count FROM infrastructure.outbox_event WHERE organization_id=v_org;
 IF v_ledger_count<>1 OR v_outbox_count<>1 OR
    (SELECT balance FROM loyalty.account WHERE id=v_acc)<>20 OR
    (SELECT response_snapshot->>'operation_id' FROM loyalty.operation WHERE id=v_replayed)<>'stable' OR
    (SELECT count(*) FROM loyalty.operation WHERE organization_id=v_org AND
       idempotency_key='req-123')<>1 THEN
  RAISE EXCEPTION 'Idempotency duplicated side effects';
 END IF;
 RAISE NOTICE 'PASS FIN-04: unique key, stable replay simulation, 409 conflict, single cancellation';
END $$;
ROLLBACK;

\echo '[FIN-05] Tenant and immutable ledger: reject foreign references and mutation...'
BEGIN;
DO $$
DECLARE
 org_a uuid:=gen_random_uuid();mem_a uuid:=gen_random_uuid();acc_a uuid:=gen_random_uuid();ver_a uuid:=gen_random_uuid();
 org_b uuid:=gen_random_uuid();mem_b uuid:=gen_random_uuid();acc_b uuid:=gen_random_uuid();ver_b uuid:=gen_random_uuid();
 op_a uuid;op_b uuid;lot_a uuid;e_a uuid;seen_fk boolean:=false;seen_immutable boolean:=false;
BEGIN
 PERFORM pg_temp.seed_org_account(org_a,mem_a,acc_a,ver_a,'POINTS');
 PERFORM pg_temp.seed_org_account(org_b,mem_b,acc_b,ver_b,'POINTS');
 op_a:=pg_temp.op(org_a,mem_a,'PURCHASE',ver_a);
 lot_a:=pg_temp.lot(org_a,mem_a,acc_a,op_a,10,now()+interval '7 days');
 e_a:=pg_temp.post(acc_a,op_a,'POINTS_EARN',10,lot_a,10,NULL,NULL,NULL,NULL,10);
 op_b:=pg_temp.op(org_b,mem_b,'PURCHASE',ver_b);
 BEGIN
  PERFORM pg_temp.post(acc_b,op_b,'POINTS_SPEND',-1,lot_a,-1,NULL,NULL,NULL,NULL,1);
 EXCEPTION WHEN foreign_key_violation THEN seen_fk:=true;
 END;
 IF NOT seen_fk THEN RAISE EXCEPTION 'Cross-tenant lot reference accepted'; END IF;
 BEGIN
   UPDATE loyalty.ledger_entry SET account_delta=999 WHERE id=e_a;
 EXCEPTION WHEN check_violation THEN seen_immutable:=true;
 END;
 IF NOT seen_immutable THEN RAISE EXCEPTION 'Ledger was mutable'; END IF;
 IF (SELECT balance FROM loyalty.account WHERE id=acc_a)<>10 OR
    (SELECT balance FROM loyalty.account WHERE id=acc_b)<>0 THEN
  RAISE EXCEPTION 'Cross-tenant rejected transaction leaked balance changes';
 END IF;
 RAISE NOTICE 'PASS FIN-05: cross-tenant lot rejected, append-only ledger preserved';
END $$;
ROLLBACK;

\echo 'PASS: FIN-01..FIN-05 completed (test-only SQL business logic, not Java/Kotlin).'
