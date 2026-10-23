\set ON_ERROR_STOP on
BEGIN;
INSERT INTO loyalty.program_version (id,organization_id,version_number,program_type,rules) VALUES
 ('00000000-0000-0000-0000-000000000021','00000000-0000-0000-0000-000000000001',1,'POINTS','{"cashback_pct":5}');
INSERT INTO loyalty.account (id,organization_id,membership_id,asset_type) VALUES
 ('00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000011','POINTS');
INSERT INTO loyalty.operation (id,organization_id,membership_id,program_version_id,kind,status,gross_kopeks,cash_kopeks,committed_at) VALUES
 ('00000000-0000-0000-0000-000000000041','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000011','00000000-0000-0000-0000-000000000021','PURCHASE','COMPLETED',10000,10000,now());
INSERT INTO loyalty.points_lot (id,organization_id,account_id,membership_id,origin_operation_id,original_quantity,remaining_quantity,expires_at) VALUES
 ('00000000-0000-0000-0000-000000000051','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000031','00000000-0000-0000-0000-000000000011','00000000-0000-0000-0000-000000000041',100,0,now()+interval '90 days');
INSERT INTO loyalty.ledger_entry (id,organization_id,membership_id,operation_id,account_id,entry_type,nominal_quantity,account_delta,lot_delta,points_lot_id,account_sequence) VALUES
 ('00000000-0000-0000-0000-000000000061','00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000011','00000000-0000-0000-0000-000000000041','00000000-0000-0000-0000-000000000031','POINTS_EARN',100,100,100,'00000000-0000-0000-0000-000000000051',1);
COMMIT;
DO $$ BEGIN
 IF (SELECT balance FROM loyalty.account WHERE id='00000000-0000-0000-0000-000000000031') <> 100 THEN
   RAISE EXCEPTION 'Fixture did not initialize account=100';
 END IF;
END $$;
