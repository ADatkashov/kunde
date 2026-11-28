-- H7 consolidation: support.cases is the single case and dispute system of Home Services (ADR-028).
-- V82 home_service_disputes (+ messages, events) is migrated into support.cases / case_messages / case_events and frozen read-only.
-- The old tables are intentionally NOT dropped here: they stay as the verified source until the migration is confirmed on DEV and PROD.
-- Forward-only; V82-V85 are not edited.

-- 1. Support gains what the dispute system had: city for the admin queue, a version for optimistic decisions,
--    the role of the actor in the audit trail, and the full set of Home Services reasons and decisions.
ALTER TABLE support.cases
    ADD COLUMN home_city_id uuid,
    ADD COLUMN home_version bigint NOT NULL DEFAULT 0;
ALTER TABLE support.case_events ADD COLUMN actor_role text
    CHECK (actor_role IS NULL OR actor_role IN ('CUSTOMER', 'PARTNER', 'EXECUTOR', 'ADMIN'));

ALTER TABLE support.cases DROP CONSTRAINT support_case_home_subject;
ALTER TABLE support.cases ADD CONSTRAINT support_case_home_subject CHECK (
    (home_booking_id IS NOT NULL) = (category IN ('HOME_COMPLAINT', 'HOME_WARRANTY'))
    AND (home_booking_id IS NOT NULL OR home_partner_id IS NULL)
    AND ((home_reason IS NOT NULL) = (home_booking_id IS NOT NULL))
    AND (category <> 'HOME_COMPLAINT' OR home_reason IN ('SERVICE_NOT_DELIVERED', 'QUALITY', 'DAMAGE', 'CONDUCT', 'NO_SHOW',
        'INCOMPLETE_WORK', 'UNAGREED_EXTRA_COST', 'OTHER'))
    AND (category <> 'HOME_WARRANTY' OR home_reason = 'DEFECT_RETURNED')
);
ALTER TABLE support.cases DROP CONSTRAINT support_case_home_outcome;
ALTER TABLE support.cases ADD CONSTRAINT support_case_home_outcome CHECK (
    (home_decision IS NOT NULL) = (home_booking_id IS NOT NULL AND status = 'RESOLVED')
    AND (home_decision_note IS NOT NULL) = (home_decision IS NOT NULL)
    AND (home_resolved_at IS NOT NULL) = (home_decision IS NOT NULL)
    AND (home_decision IS NULL OR home_decision IN ('UPHELD', 'DISMISSED', 'PARTIAL', 'NO_ACTION'))
    AND (home_decision_note IS NULL OR length(btrim(home_decision_note)) BETWEEN 1 AND 2000)
);

-- 2. Existing V85 cases get their city (soft reference through the booking's venue).
UPDATE support.cases c SET home_city_id = v.city_id
FROM transactions.bookings b
JOIN marketplace.booking_venues v ON v.id = b.venue_id
WHERE c.home_booking_id = b.id AND c.home_city_id IS NULL;

-- 3. Explicit old -> new mapping. The case keeps the dispute id unless the dispute was folded into an already open case.
CREATE TABLE support.home_dispute_map (
    dispute_id uuid PRIMARY KEY,
    case_id uuid NOT NULL REFERENCES support.cases(id),
    merged boolean NOT NULL,
    migrated_at timestamptz NOT NULL DEFAULT now()
);

-- 4. Pre-flight: every participant has to exist, otherwise the migration fails loudly instead of dropping history.
DO $$
DECLARE missing bigint;
BEGIN
    SELECT count(*) INTO missing FROM (
        SELECT opened_by AS u FROM marketplace.home_service_disputes
        UNION SELECT resolved_by FROM marketplace.home_service_disputes WHERE resolved_by IS NOT NULL
        UNION SELECT actor_id FROM marketplace.home_service_dispute_events
    ) participants WHERE NOT EXISTS (SELECT 1 FROM identity.users i WHERE i.id = participants.u);
    IF missing > 0 THEN
        RAISE EXCEPTION 'V86: % dispute participants have no identity.users row; resolve them before consolidating', missing;
    END IF;
END $$;

-- The V85 per-category open index would reject a migrated QUALITY dispute next to an open SERVICE_NOT_DELIVERED case; the per-reason one replaces it in step 11.
DROP INDEX support.support_home_open_kind;

-- 5. Kind <-> reason mapping lives in one place for the whole migration.
CREATE TEMPORARY TABLE h7_dispute_source ON COMMIT DROP AS
SELECT d.id, d.booking_id, d.partner_id, d.opened_by, d.idempotency_key, d.description, d.status, d.resolution, d.resolution_note,
       d.resolved_at, d.version, d.created_at, d.updated_at, d.venue_id,
       CASE WHEN d.kind = 'WARRANTY' THEN 'HOME_WARRANTY' ELSE 'HOME_COMPLAINT' END AS category,
       CASE d.kind WHEN 'WARRANTY' THEN 'DEFECT_RETURNED' ELSE d.kind END AS reason,
       CASE d.resolution WHEN 'CUSTOMER_FAVOR' THEN 'UPHELD' WHEN 'PARTNER_FAVOR' THEN 'DISMISSED'
            WHEN 'PARTIAL' THEN 'PARTIAL' WHEN 'NO_ACTION' THEN 'NO_ACTION' END AS decision
FROM marketplace.home_service_disputes d;

-- 6. An open dispute that duplicates an already open support case (same order, same reason) is folded into that case.
INSERT INTO support.home_dispute_map (dispute_id, case_id, merged)
SELECT s.id, c.id, true
FROM h7_dispute_source s
JOIN support.cases c ON c.home_booking_id = s.booking_id AND c.home_reason = s.reason AND c.status <> 'RESOLVED'
WHERE s.status = 'OPEN';

-- 7. All other disputes become cases with the same id.
INSERT INTO support.cases (id, owner_user_id, category, message, status, idempotency_key, request_sha256, created_at, updated_at,
                           home_booking_id, home_partner_id, home_reason, home_decision, home_decision_note, home_resolved_at,
                           home_city_id, home_version)
SELECT s.id, s.opened_by, s.category, s.description, s.status,
       CASE WHEN EXISTS (SELECT 1 FROM support.cases k WHERE k.owner_user_id = s.opened_by AND k.idempotency_key = s.idempotency_key::text)
            THEN 'migrated-dispute-' || s.id::text ELSE s.idempotency_key::text END,
       encode(sha256(convert_to(s.category || E'\n' || s.booking_id::text || E'\n' || coalesce(s.partner_id::text, 'null') || E'\n'
                                || s.reason || E'\n' || s.description, 'UTF8')), 'hex'),
       s.created_at, s.updated_at, s.booking_id, s.partner_id, s.reason, s.decision, s.resolution_note, s.resolved_at,
       (SELECT v.city_id FROM marketplace.booking_venues v WHERE v.id = s.venue_id), s.version
FROM h7_dispute_source s
WHERE NOT EXISTS (SELECT 1 FROM support.home_dispute_map m WHERE m.dispute_id = s.id);

INSERT INTO support.home_dispute_map (dispute_id, case_id, merged)
SELECT s.id, s.id, false FROM h7_dispute_source s
WHERE NOT EXISTS (SELECT 1 FROM support.home_dispute_map m WHERE m.dispute_id = s.id);

-- 8. Messages keep their author, role, text and time.
INSERT INTO support.case_messages (case_id, actor_user_id, actor_role, message, request_key, created_at)
SELECT m.case_id, dm.author_id, dm.author_role, dm.body, 'migrated-dispute-msg-' || dm.id::text, dm.created_at
FROM marketplace.home_service_dispute_messages dm
JOIN support.home_dispute_map m ON m.dispute_id = dm.dispute_id
WHERE length(btrim(dm.body)) > 0
ORDER BY dm.id;

-- 9. Audit trail keeps actor, role and time. The OPENED event of a folded dispute is dropped: the target case has its own CREATED.
INSERT INTO support.case_events (case_id, event_type, actor_user_id, actor_role, occurred_at)
SELECT m.case_id,
       CASE e.action WHEN 'OPENED' THEN 'CREATED' WHEN 'MESSAGE' THEN 'REPLIED' ELSE 'RESOLVED' END,
       e.actor_id, e.actor_role, e.occurred_at
FROM marketplace.home_service_dispute_events e
JOIN support.home_dispute_map m ON m.dispute_id = e.dispute_id
WHERE NOT (m.merged AND e.action = 'OPENED')
ORDER BY e.id;

-- 10. Verify before the old tables are frozen: nothing lost, nothing duplicated.
DO $$
DECLARE
    disputes bigint; mapped bigint; src_messages bigint; new_messages bigint; src_events bigint; new_events bigint; src_resolved bigint; new_resolved bigint;
BEGIN
    SELECT count(*) INTO disputes FROM marketplace.home_service_disputes;
    SELECT count(*) INTO mapped FROM support.home_dispute_map;
    IF disputes <> mapped THEN
        RAISE EXCEPTION 'V86: % disputes but % mapped', disputes, mapped;
    END IF;
    SELECT count(*) INTO src_messages FROM marketplace.home_service_dispute_messages WHERE length(btrim(body)) > 0;
    SELECT count(*) INTO new_messages FROM support.case_messages WHERE request_key LIKE 'migrated-dispute-msg-%';
    IF src_messages <> new_messages THEN
        RAISE EXCEPTION 'V86: % messages in disputes but % migrated', src_messages, new_messages;
    END IF;
    SELECT count(*) INTO src_events FROM marketplace.home_service_dispute_events e
        JOIN support.home_dispute_map m ON m.dispute_id = e.dispute_id WHERE NOT (m.merged AND e.action = 'OPENED');
    SELECT count(*) INTO new_events FROM support.case_events WHERE actor_role IS NOT NULL;
    IF src_events <> new_events THEN
        RAISE EXCEPTION 'V86: % events in disputes but % migrated', src_events, new_events;
    END IF;
    SELECT count(*) INTO src_resolved FROM marketplace.home_service_disputes WHERE status = 'RESOLVED';
    SELECT count(*) INTO new_resolved FROM support.cases c JOIN support.home_dispute_map m ON m.case_id = c.id AND m.dispute_id = c.id
        WHERE c.status = 'RESOLVED' AND c.home_decision IS NOT NULL;
    IF src_resolved <> new_resolved THEN
        RAISE EXCEPTION 'V86: % resolved disputes but % resolved cases', src_resolved, new_resolved;
    END IF;
END $$;

-- 11. One open case per order and reason (this was the dispute rule; the V85 rule was per category). Queue indexes.
CREATE UNIQUE INDEX support_home_open_reason ON support.cases (home_booking_id, home_reason)
    WHERE home_booking_id IS NOT NULL AND status <> 'RESOLVED';
CREATE INDEX support_home_queue ON support.cases (status, created_at, id) WHERE home_booking_id IS NOT NULL;
CREATE INDEX support_home_city_queue ON support.cases (home_city_id, status, created_at) WHERE home_booking_id IS NOT NULL;

-- 12. Freeze the superseded tables: no second write path can exist while they are kept for verification.
CREATE FUNCTION marketplace.home_service_disputes_frozen() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'home_service_disputes is superseded by support.cases (V86) and read-only';
END $$;
CREATE TRIGGER home_service_disputes_frozen BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON marketplace.home_service_disputes
    FOR EACH STATEMENT EXECUTE FUNCTION marketplace.home_service_disputes_frozen();
CREATE TRIGGER home_service_dispute_messages_frozen BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON marketplace.home_service_dispute_messages
    FOR EACH STATEMENT EXECUTE FUNCTION marketplace.home_service_disputes_frozen();
CREATE TRIGGER home_service_dispute_events_frozen BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON marketplace.home_service_dispute_events
    FOR EACH STATEMENT EXECUTE FUNCTION marketplace.home_service_disputes_frozen();
COMMENT ON TABLE marketplace.home_service_disputes IS 'DEPRECATED by V86: migrated to support.cases (see support.home_dispute_map); read-only until verified, then drop.';
