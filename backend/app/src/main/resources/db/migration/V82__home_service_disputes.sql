-- H7: disputes and warranty claims about a Home Services order. The booking is referenced by ID only (Booking owns it);
-- access is resolved through BookingService scope locks. Resolving a dispute never changes order status or money.
CREATE TABLE marketplace.home_service_disputes (
    id uuid PRIMARY KEY,
    booking_id uuid NOT NULL,
    venue_id uuid NOT NULL,
    partner_id uuid,
    opened_by uuid NOT NULL,
    idempotency_key uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('QUALITY', 'NO_SHOW', 'INCOMPLETE_WORK', 'UNAGREED_EXTRA_COST', 'WARRANTY', 'OTHER')),
    description text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 2000),
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    resolution text CHECK (resolution IN ('CUSTOMER_FAVOR', 'PARTNER_FAVOR', 'PARTIAL', 'NO_ACTION')),
    resolution_note text CHECK (resolution_note IS NULL OR char_length(resolution_note) BETWEEN 1 AND 2000),
    resolved_by uuid,
    resolved_at timestamptz,
    version bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (opened_by, idempotency_key),
    CHECK ((status = 'OPEN' AND resolution IS NULL AND resolved_at IS NULL)
        OR (status = 'RESOLVED' AND resolution IS NOT NULL AND resolution_note IS NOT NULL AND resolved_by IS NOT NULL AND resolved_at IS NOT NULL))
);

-- One open dispute per order and kind keeps a repeated tap from creating parallel cases.
CREATE UNIQUE INDEX home_service_disputes_open_kind_idx ON marketplace.home_service_disputes (booking_id, kind) WHERE status = 'OPEN';
CREATE INDEX home_service_disputes_booking_idx ON marketplace.home_service_disputes (booking_id, created_at DESC);
CREATE INDEX home_service_disputes_partner_idx ON marketplace.home_service_disputes (partner_id, status, created_at DESC);
CREATE INDEX home_service_disputes_queue_idx ON marketplace.home_service_disputes (status, created_at, id);

CREATE TABLE marketplace.home_service_dispute_messages (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dispute_id uuid NOT NULL REFERENCES marketplace.home_service_disputes(id),
    author_id uuid NOT NULL,
    author_role text NOT NULL CHECK (author_role IN ('CUSTOMER', 'EXECUTOR', 'PARTNER', 'ADMIN')),
    body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 2000),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX home_service_dispute_messages_idx ON marketplace.home_service_dispute_messages (dispute_id, id);

CREATE TABLE marketplace.home_service_dispute_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dispute_id uuid NOT NULL REFERENCES marketplace.home_service_disputes(id),
    actor_id uuid NOT NULL,
    actor_role text NOT NULL,
    action text NOT NULL CHECK (action IN ('OPENED', 'MESSAGE', 'RESOLVED')),
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX home_service_dispute_events_idx ON marketplace.home_service_dispute_events (dispute_id, id);
