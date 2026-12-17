package cn.edu.campus.reservation.g1.api;

import cn.edu.campus.reservation.g1.api.ReservationTypes.*;
import cn.edu.campus.reservation.g4.api.ResourceChangeView;
import java.util.UUID;

public interface ReservationQueryPort {
    MaintenancePage maintenanceTargets(UUID roomId, ResourceChangeView change, ResourceCaller caller, UUID cursor);
}
