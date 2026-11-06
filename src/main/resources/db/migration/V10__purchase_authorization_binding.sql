-- A staff-attested authorization may remember the accepted amount and the client
-- idempotency key while it is still ACTIVE. That binding is not a financial commit.
-- COMPLETED remains the only state that points at a Loyalty Core operation.
-- V1–V9 are unchanged.

ALTER TABLE loyalty.purchase_authorization
    DROP CONSTRAINT ck_purchase_auth_state;

ALTER TABLE loyalty.purchase_authorization
    ADD CONSTRAINT ck_purchase_auth_state CHECK (
        (status = 'ACTIVE'
            AND completed_at IS NULL AND cancelled_at IS NULL AND expired_at IS NULL
            AND operation_id IS NULL AND program_type IS NULL AND response_snapshot IS NULL
            AND (
                (idempotency_key IS NULL AND request_hash IS NULL AND gross_kopeks IS NULL)
                OR (idempotency_key IS NOT NULL AND request_hash IS NOT NULL AND gross_kopeks IS NOT NULL)
            ))
        OR
        (status = 'COMPLETED'
            AND completed_at IS NOT NULL AND cancelled_at IS NULL AND expired_at IS NULL
            AND operation_id IS NOT NULL AND idempotency_key IS NOT NULL AND request_hash IS NOT NULL
            AND gross_kopeks IS NOT NULL AND program_type IS NOT NULL AND response_snapshot IS NOT NULL)
        OR
        (status = 'CANCELLED'
            AND cancelled_at IS NOT NULL AND completed_at IS NULL AND expired_at IS NULL
            AND operation_id IS NULL AND gross_kopeks IS NULL AND program_type IS NULL
            AND response_snapshot IS NULL)
        OR
        (status = 'EXPIRED'
            AND expired_at IS NOT NULL AND completed_at IS NULL AND cancelled_at IS NULL
            AND operation_id IS NULL AND gross_kopeks IS NULL AND program_type IS NULL
            AND response_snapshot IS NULL)
    );
