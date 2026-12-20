
CREATE TABLE m1.external_occupancy (
  source text NOT NULL CHECK (source IN ('M2','M3')),
  source_id uuid NOT NULL,
  room_id uuid NOT NULL,
  start_at timestamptz,
  end_at timestamptz,
  operation_version bigint NOT NULL CHECK (operation_version>0),
  desired text NOT NULL,
  state text NOT NULL CHECK(state IN ('ACTIVE','BLOCKED','CONFLICT','RELEASED')),
  reason text,
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(source,source_id),
  CHECK ((source='M2' AND start_at IS NOT NULL AND end_at IS NOT NULL AND start_at<end_at)
      OR (source='M3' AND start_at IS NULL AND end_at IS NULL))
);
CREATE INDEX external_room_live ON m1.external_occupancy(room_id) WHERE state IN ('ACTIVE','BLOCKED');
