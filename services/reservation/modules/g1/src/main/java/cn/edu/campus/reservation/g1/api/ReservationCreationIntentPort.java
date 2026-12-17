package cn.edu.campus.reservation.g1.api;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.security.CampusPrincipal;
import java.util.UUID;

public interface ReservationCreationIntentPort {
    IntentResult resolve(CampusPrincipal principal, UUID key, String requestDigest);
}
