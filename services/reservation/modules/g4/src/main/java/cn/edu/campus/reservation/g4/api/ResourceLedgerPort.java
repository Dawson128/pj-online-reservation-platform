package cn.edu.campus.reservation.g4.api;

import cn.edu.campus.reservation.g1.api.ReservationTypes.CreateInput;
import cn.edu.campus.reservation.g1.api.ReservationTypes.Reservation;
import cn.edu.campus.reservation.g1.api.ReservationTypes.ReservationTransition;
import cn.edu.campus.reservation.g1.api.ReservationTypes.Resources;
import cn.edu.campus.reservation.g1.api.ReservationTypes.TxContext;
import cn.edu.campus.security.CampusPrincipal;

import java.util.UUID;

/** 个人预约协调器使用的 G4 台账操作。除动作预检外，所有调用均加入协调器的现有事务。 */
public interface ResourceLedgerPort {
    /** 事务外校验创建动作，取得房间锁后还须按该房间的当前范围授权。 */
    void requireCreateGrant(CampusPrincipal principal);

    void lockUser(UUID userId);
    TxContext lockRoom(UUID roomId, UUID userId, UUID actorId, UUID traceId);
    TxContext lockSeatRoom(CampusPrincipal principal, UUID seatId, UUID traceId);

    void authorize(TxContext ctx, CampusPrincipal principal, CreateInput input);
    Resources check(TxContext ctx, CampusPrincipal principal, CreateInput input);
    void activate(TxContext ctx, Reservation reservation);
    void synchronize(TxContext ctx, ReservationTransition transition);
    void advanceVersion(TxContext ctx);
}
