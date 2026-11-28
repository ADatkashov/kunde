-- Estimates and extra work of a Home Services order. Money is integer minor units computed on the server.
-- The order price in Booking never changes: final price = order price + accepted proposals.
CREATE TABLE marketplace.home_service_estimates (
    id uuid PRIMARY KEY,
    booking_id uuid NOT NULL,
    venue_id uuid NOT NULL,
    partner_id uuid,
    city_id uuid,
    proposed_by uuid NOT NULL,
    idempotency_key uuid NOT NULL,
    request_sha256 bytea NOT NULL CHECK (octet_length(request_sha256) = 32),
    sequence integer NOT NULL CHECK (sequence >= 1),
    kind text NOT NULL CHECK (kind IN ('DIAGNOSTIC', 'EXTRA_WORK')),
    reason text NOT NULL CHECK (char_length(reason) BETWEEN 3 AND 1000),
    total_minor bigint NOT NULL CHECK (total_minor BETWEEN 1 AND 100000000000),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'WITHDRAWN')),
    decided_by uuid,
    decided_at timestamptz,
    decision_note text CHECK (decision_note IS NULL OR char_length(decision_note) <= 500),
    version bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (proposed_by, idempotency_key),
    UNIQUE (booking_id, sequence),
    CHECK ((status = 'PENDING') = (decided_at IS NULL))
);
-- Only one proposal waits for the customer at a time.
CREATE UNIQUE INDEX home_service_estimates_pending_idx ON marketplace.home_service_estimates (booking_id) WHERE status = 'PENDING';
CREATE INDEX home_service_estimates_booking_idx ON marketplace.home_service_estimates (booking_id, sequence);

CREATE TABLE marketplace.home_service_estimate_items (
    estimate_id uuid NOT NULL REFERENCES marketplace.home_service_estimates(id),
    position integer NOT NULL CHECK (position >= 1),
    title text NOT NULL CHECK (char_length(title) BETWEEN 1 AND 200),
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 1000),
    unit_price_minor bigint NOT NULL CHECK (unit_price_minor BETWEEN 1 AND 10000000000),
    line_total_minor bigint NOT NULL CHECK (line_total_minor = quantity * unit_price_minor),
    PRIMARY KEY (estimate_id, position)
);

CREATE TABLE marketplace.home_service_estimate_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    estimate_id uuid NOT NULL REFERENCES marketplace.home_service_estimates(id),
    actor_id uuid NOT NULL,
    actor_role text NOT NULL,
    action text NOT NULL CHECK (action IN ('PROPOSED', 'ACCEPTED', 'REJECTED', 'WITHDRAWN')),
    occurred_at timestamptz NOT NULL DEFAULT now()
);
