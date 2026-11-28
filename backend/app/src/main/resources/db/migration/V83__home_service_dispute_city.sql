-- City filter for the Admin queue without joining Booking's venue table. Filled from the order scope when a dispute opens.
ALTER TABLE marketplace.home_service_disputes ADD COLUMN city_id uuid;
CREATE INDEX home_service_disputes_city_idx ON marketplace.home_service_disputes (city_id, status, created_at);
