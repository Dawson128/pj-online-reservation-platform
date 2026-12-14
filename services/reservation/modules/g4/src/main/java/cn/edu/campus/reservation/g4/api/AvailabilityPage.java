package cn.edu.campus.reservation.g4.api;

/**
 * G4-L01 的返回联合。
 *
 * <p>Java 无法按 {@code kind} 重载返回类型，因此用密封接口表达"同一入口、两种结果"。
 * 这与契约基线 {@code search(principal, query, kind)} 等价，调用方按 {@code kind}
 * 决定匹配哪个分支；<b>不要</b>为了省事拆成两个方法，那属于契约变更，需 G1 评审。
 */
public sealed interface AvailabilityPage {

    /** 房间维度结果。 */
    record Rooms(PageResult<RoomAvailabilityView> page) implements AvailabilityPage {
        public Rooms {
            if (page == null) {
                throw new IllegalArgumentException("page 不能为空");
            }
        }
    }

    /** 座位维度结果。 */
    record Seats(PageResult<SeatAvailabilityView> page) implements AvailabilityPage {
        public Seats {
            if (page == null) {
                throw new IllegalArgumentException("page 不能为空");
            }
        }
    }
}
