ALTER TABLE m1.reservations
    DROP CONSTRAINT reservations_status_check,
    ADD CONSTRAINT reservations_status_check
    CHECK (status IN ('CONFIRMED','CHECKED_IN','COMPLETED','NO_SHOW','DISRUPTED','CANCELLED'));
ALTER TABLE m1.reservation_transitions
    DROP CONSTRAINT reservation_transitions_from_status_check,
    ADD CONSTRAINT reservation_transitions_from_status_check
    CHECK (from_status IN ('CONFIRMED','CHECKED_IN','COMPLETED','NO_SHOW','DISRUPTED','CANCELLED'));
ALTER TABLE m1.reservation_transitions
    DROP CONSTRAINT reservation_transitions_to_status_check,
    ADD CONSTRAINT reservation_transitions_to_status_check
    CHECK (to_status IN ('CONFIRMED','CHECKED_IN','COMPLETED','NO_SHOW','DISRUPTED','CANCELLED'));
