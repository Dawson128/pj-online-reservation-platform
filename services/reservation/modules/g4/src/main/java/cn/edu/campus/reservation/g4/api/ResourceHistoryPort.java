package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.security.CampusPrincipal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** G4-L03 无来源的 open 片为可开放底数，有来源的 active 片为单项实际作用区间。 */
public interface ResourceHistoryPort {
    record ResourceSlice(UUID seatId, Instant from, Instant to, boolean open, String sourceType,
                         UUID sourceId, boolean active, long version) {}
    record Slices(List<ResourceSlice> items, UUID nextCursor, Instant asOf) {}

    Slices slices(CampusPrincipal principal, UUID roomId, Instant from, Instant to, UUID cursor);
}
