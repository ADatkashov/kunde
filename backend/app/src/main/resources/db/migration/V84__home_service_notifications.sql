-- Internal notification centre of Home Services (H5). Rows hold only a kind and ids: the app words the message in the user's
-- language, so no personal data or free text is stored. Push delivery (FCM) is a later channel on top of these rows.
CREATE TABLE marketplace.home_service_notifications (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    venue_id uuid NOT NULL,
    recipient_user_id uuid,
    recipient_partner_id uuid,
    kind text NOT NULL CHECK (kind IN (
        'DISPUTE_OPENED', 'DISPUTE_REPLIED', 'DISPUTE_RESOLVED',
        'ESTIMATE_PROPOSED', 'ESTIMATE_ACCEPTED', 'ESTIMATE_REJECTED', 'ESTIMATE_WITHDRAWN',
        'VISIT_EN_ROUTE', 'VISIT_ARRIVED', 'WORK_STARTED', 'ORDER_COMPLETED', 'ASSIGNMENT_DECLINED')),
    booking_id uuid NOT NULL,
    subject_id uuid,
    -- clock_timestamp keeps the order of events that commit in one transaction
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    read_at timestamptz,
    CHECK ((recipient_user_id IS NULL) <> (recipient_partner_id IS NULL))
);
CREATE INDEX home_service_notifications_user_idx ON marketplace.home_service_notifications (recipient_user_id, created_at DESC, id)
    WHERE recipient_user_id IS NOT NULL;
CREATE INDEX home_service_notifications_partner_idx ON marketplace.home_service_notifications (recipient_partner_id, created_at DESC, id)
    WHERE recipient_partner_id IS NOT NULL;
