ALTER TABLE maintenance_intents
 ADD COLUMN existing_bookings boolean NOT NULL DEFAULT false,
 ADD COLUMN retry_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX pending_maintenance_sync ON maintenance_intents(retry_at) WHERE sync_status='UNCONFIRMED';
CREATE TABLE work_order_notices (
 event_id uuid PRIMARY KEY,
 work_order_id uuid NOT NULL REFERENCES work_orders(id),
 recipient_id uuid NOT NULL,
 title text NOT NULL,
 retry_at timestamptz NOT NULL DEFAULT now(),
 accepted_at timestamptz
);
