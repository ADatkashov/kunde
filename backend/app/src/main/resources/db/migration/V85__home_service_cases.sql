-- Support keeps case ownership, message history and outcome. Home Services authorizes the soft booking reference.
ALTER TABLE support.cases
    ADD COLUMN home_booking_id uuid,
    ADD COLUMN home_partner_id uuid,
    ADD COLUMN home_reason text,
    ADD COLUMN home_decision text,
    ADD COLUMN home_decision_note text,
    ADD COLUMN home_resolved_at timestamptz;

ALTER TABLE support.cases DROP CONSTRAINT cases_category_check;
ALTER TABLE support.cases ADD CONSTRAINT cases_category_check
    CHECK (category IN ('GENERAL', 'ACCOUNT', 'PRIVACY', 'APP_PROBLEM', 'HOME_COMPLAINT', 'HOME_WARRANTY'));
ALTER TABLE support.cases DROP CONSTRAINT support_case_single_transaction;
ALTER TABLE support.cases ADD CONSTRAINT support_case_single_transaction
    CHECK (num_nonnulls(ride_id, delivery_id, home_booking_id) <= 1);
ALTER TABLE support.cases ADD CONSTRAINT support_case_home_subject CHECK (
    (home_booking_id IS NOT NULL) = (category IN ('HOME_COMPLAINT', 'HOME_WARRANTY'))
    AND (home_booking_id IS NOT NULL OR home_partner_id IS NULL)
    AND ((home_reason IS NOT NULL) = (home_booking_id IS NOT NULL))
    AND (category <> 'HOME_COMPLAINT' OR home_reason IN ('SERVICE_NOT_DELIVERED', 'QUALITY', 'DAMAGE', 'CONDUCT', 'OTHER'))
    AND (category <> 'HOME_WARRANTY' OR home_reason = 'DEFECT_RETURNED')
);
ALTER TABLE support.cases ADD CONSTRAINT support_case_home_outcome CHECK (
    (home_decision IS NOT NULL) = (home_booking_id IS NOT NULL AND status = 'RESOLVED')
    AND (home_decision_note IS NOT NULL) = (home_decision IS NOT NULL)
    AND (home_resolved_at IS NOT NULL) = (home_decision IS NOT NULL)
    AND home_decision IN ('UPHELD', 'DISMISSED')
    AND length(btrim(home_decision_note)) BETWEEN 1 AND 2000
);

CREATE UNIQUE INDEX support_home_open_kind ON support.cases (home_booking_id, home_partner_id, category) NULLS NOT DISTINCT
    WHERE home_booking_id IS NOT NULL AND status <> 'RESOLVED';
CREATE INDEX support_home_order_created ON support.cases (home_booking_id, created_at DESC, id)
    WHERE home_booking_id IS NOT NULL;

ALTER TABLE support.case_events DROP CONSTRAINT case_events_event_type_check;
ALTER TABLE support.case_events ADD CONSTRAINT case_events_event_type_check
    CHECK (event_type IN ('CREATED', 'ESCALATION_REQUESTED', 'REPLIED', 'RESOLVED'));

CREATE TABLE support.case_messages (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    case_id uuid NOT NULL REFERENCES support.cases(id),
    actor_user_id uuid NOT NULL,
    actor_role text NOT NULL CHECK (actor_role IN ('CUSTOMER', 'PARTNER', 'EXECUTOR', 'ADMIN')),
    message text NOT NULL CHECK (length(btrim(message)) BETWEEN 1 AND 2000),
    request_key text NOT NULL CHECK (request_key ~ '^[A-Za-z0-9_-]{16,64}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (case_id, actor_user_id, request_key)
);
CREATE INDEX support_case_messages_case_created ON support.case_messages (case_id, created_at, id);

-- Case evidence reuses the private photo lifecycle. It is never a catalogue item.
ALTER TABLE marketplace.home_service_photos DROP CONSTRAINT home_service_photos_subject_type_check;
ALTER TABLE marketplace.home_service_photos ADD CONSTRAINT home_service_photos_subject_type_check
    CHECK (subject_type IN ('BOOKING', 'OFFER', 'REVIEW', 'CASE'));
ALTER TABLE marketplace.home_service_photos DROP CONSTRAINT home_service_photos_check2;
ALTER TABLE marketplace.home_service_photos ADD CONSTRAINT home_service_photos_permissions_check CHECK (
    (subject_type = 'BOOKING' AND purpose IN ('PROBLEM', 'BEFORE', 'AFTER', 'EXTRA') AND moderation = 'PRIVATE')
    OR (subject_type = 'OFFER' AND purpose = 'GALLERY' AND moderation <> 'PRIVATE')
    OR (subject_type = 'REVIEW' AND purpose = 'REVIEW' AND moderation <> 'PRIVATE')
    OR (subject_type = 'CASE' AND purpose = 'EVIDENCE' AND moderation = 'PRIVATE')
);

-- Track read receipts for in-app case updates without dispatching SMS or push.
CREATE TABLE support.case_reads (
    case_id uuid NOT NULL REFERENCES support.cases(id),
    viewer_id uuid NOT NULL,
    last_event_id bigint NOT NULL CHECK (last_event_id > 0),
    PRIMARY KEY (case_id, viewer_id)
);
