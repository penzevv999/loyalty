-- Manual retention for customers.customer_qr_presentation.
-- Not a Flyway migration. Do not put this file on the migration classpath.
-- Deletes rows older than 30 days. That is outside the QR rate window,
-- so the deletion does not reset issuance limits.
-- The table stores token_hash only. Raw QR payloads are not in PostgreSQL.

-- A presentation linked from loyalty.purchase_authorization stays.
-- That row is the audit link of a staff-attested purchase, not an expired secret.
DELETE FROM customers.customer_qr_presentation AS presentation
WHERE presentation.issued_at < clock_timestamp() - interval '30 days'
  AND NOT EXISTS (
      SELECT 1
      FROM loyalty.purchase_authorization AS authorization
      WHERE authorization.qr_presentation_id = presentation.presentation_id
  );
