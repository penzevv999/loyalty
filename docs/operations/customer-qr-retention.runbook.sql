-- Manual retention for customers.customer_qr_presentation.
-- Not a Flyway migration. Do not put this file on the migration classpath.
-- Deletes rows older than 30 days. That is outside the QR rate window,
-- so the deletion does not reset issuance limits.
-- The table stores token_hash only. Raw QR payloads are not in PostgreSQL.

DELETE FROM customers.customer_qr_presentation
WHERE issued_at < clock_timestamp() - interval '30 days';
