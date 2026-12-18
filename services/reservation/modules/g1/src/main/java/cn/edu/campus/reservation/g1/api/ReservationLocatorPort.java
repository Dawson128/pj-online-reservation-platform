package cn.edu.campus.reservation.g1.api;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import java.util.UUID;

public interface ReservationLocatorPort {
    ReservationLocation locate(UUID reservationId, ResourceCaller caller);
}
