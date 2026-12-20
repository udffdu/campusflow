package io.campusflow.seats;

import java.util.Objects;

/** Lifecycle transitions are enforced by ReservationStore. */
public enum ReservationStatus {
    CONFIRMED,
    CHECKED_IN,
    COMPLETED,
    NO_SHOW,
    DISRUPTED,
    CANCELLED;

    public boolean blocks(TimeRange reservation, TimeRange requested) {
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(requested, "requested");
        return (this == CONFIRMED || this == CHECKED_IN) && reservation.overlaps(requested);
    }
}
