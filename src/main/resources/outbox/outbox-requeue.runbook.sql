-- Operator runbook template. Not a Flyway migration and not an application endpoint.
-- Run only in a controlled SQL session, with bind variables, for one event id.
-- Confirm exactly one audit row before COMMIT. Do not store incident text or PII.
-- See spec/docs/07_pr003/docs/04_OPERATIONS.md.

BEGIN;
WITH reset_event AS (
  UPDATE infrastructure.outbox_event
  SET dead_at = NULL,
      next_attempt_at = clock_timestamp(),
      attempt_count = 0,
      lease_owner = NULL,
      lease_token = NULL,
      lease_until = NULL,
      last_error_code = NULL
  WHERE id = :event_id
    AND dead_at IS NOT NULL
    AND published_at IS NULL
    AND lease_token IS NULL
  RETURNING id, organization_id
)
INSERT INTO infrastructure.audit_event
  (organization_id, actor_user_id, action, target_type,
   target_id, correlation_id, metadata)
SELECT organization_id, :approved_operator_user_id,
       'OUTBOX_REQUEUED', 'OUTBOX_EVENT', id, :incident_correlation_id,
       jsonb_build_object('reasonCode', :approved_reason_code)
FROM reset_event
RETURNING id;
-- Operator MUST confirm exactly one audit row returned; otherwise ROLLBACK.
COMMIT;
