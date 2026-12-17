package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.security.CampusPrincipal;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** G4-L14 房间目录按当前授权及历史登记时间筛选。 */
public interface StatisticsRoomPort {
    record StatisticRoom(UUID roomId, String code, String name, Instant registeredAt, boolean enabled) {}
    PageResult<StatisticRoom> list(CampusPrincipal principal, LocalDate startDate, LocalDate endDate,
                                   UUID roomId, PageRequest page);
}
