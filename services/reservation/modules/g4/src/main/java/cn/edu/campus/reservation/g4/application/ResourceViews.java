package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.api.ResourceFactsPort.Seat;
import cn.edu.campus.reservation.g4.api.http.HttpViews.*;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.*;
import cn.edu.campus.security.CampusPrincipal;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

final class ResourceViews {
    private ResourceViews() {}

    static RoomView room(ResourceQueryRepository repo, RoomRow r, List<String> actions) {
        OpeningData d = repo.loadOpening(r.id(), LocalDate.of(1,1,1), LocalDate.of(9999,12,31))
                .orElse(new OpeningData(1L, List.of(), Map.of()));
        OpeningView opening = new OpeningView(d.version(), d.weekly().stream()
                .map(w -> new WeeklyView(w.weekday(), w.startMinute(), w.endMinute())).toList(),
                d.exceptions().entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .map(e -> new ExceptionDayView(e.getKey(), e.getValue().stream()
                                .map(x -> new SegmentView(x.start(), x.end())).toList())).toList());
        return new RoomView(r.id(), Long.toString(r.version()), r.createdAt(), r.updatedAt(), r.code(), r.name(),
                r.location(), r.area(), r.roomType(), r.capacity(), r.schoolWide(), r.departmentId(), r.enabled(),
                opening, actions);
    }

    static List<String> bookingActions(CampusPrincipal principal, RoomRow room) {
        try {
            return RoomReadScope.resolve(principal, "reservation:create")
                    .covers(room.id(), room.schoolWide(), room.departmentId()) ?
                    List.of("reservation:create") : List.of();
        } catch (AccessDeniedException denied) {
            return List.of();
        }
    }

    static Seat seat(SeatDetailRow s, List<String> actions) {
        return new Seat(s.id(), Long.toString(s.version()), s.createdAt(), s.updatedAt(), s.code(), s.roomId(),
                Long.toString(s.roomVersion()), s.socketType().name(), s.enabled(), List.of(), actions);
    }
}
