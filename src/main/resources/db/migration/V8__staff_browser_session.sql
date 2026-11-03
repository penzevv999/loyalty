-- Browser metadata for an existing StaffSession.
-- The opaque session secret is not stored here. identity.staff_session keeps only its SHA-256.
-- selected_location_id is the barista's current choice, not an authorization decision.

CREATE UNIQUE INDEX uq_staff_session_owner ON identity.staff_session (id, staff_user_id);

CREATE TABLE identity.staff_browser_session (
    staff_session_id uuid NOT NULL,
    staff_user_id uuid NOT NULL REFERENCES identity.staff_user (id),
    selected_location_id uuid REFERENCES organizations.location (id),
    last_activity_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (staff_session_id),
    CONSTRAINT fk_staff_browser_owner
        FOREIGN KEY (staff_session_id, staff_user_id)
        REFERENCES identity.staff_session (id, staff_user_id),
    CONSTRAINT ck_staff_browser_activity CHECK (last_activity_at >= created_at)
);

CREATE INDEX idx_staff_browser_location
    ON identity.staff_browser_session (selected_location_id)
    WHERE selected_location_id IS NOT NULL;
