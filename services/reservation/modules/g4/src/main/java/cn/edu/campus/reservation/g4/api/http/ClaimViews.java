package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.PersonalLedger;
import cn.edu.campus.reservation.g4.application.TracedClaim;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;

import java.util.List;

/**
 * 台账视图转换。
 *
 * <p>被 G4-P13 与 G4-P14 共用：同一份台账在两个入口返回的形状必须一致，
 * 否则前端会为"刚释放的那条"和"列表里的那条"写两套渲染逻辑，而它们的字段其实一样。
 *
 * <p>版本号统一转成十进制字符串（契约 {@code Version}），不在这里保留 {@code long}：
 * JSON 数字到了前端就是 {@code number}，超过 2^53 会静默丢精度。
 */
final class ClaimViews {

    private ClaimViews() {
    }

    static HttpViews.ClaimView of(TracedClaim traced) {
        ClaimDetail claim = traced.claim();
        boolean personal = claim.sourceType() == SourceType.PERSONAL;
        return new HttpViews.ClaimView(
                claim.id(),
                Long.toString(claim.version()),
                claim.createdAt(),
                claim.updatedAt(),
                new HttpViews.RefView(claim.sourceType().name(), claim.sourceId().toString()),
                claim.roomId(),
                claim.seatId(),
                claim.startAt(),
                claim.endAt(),
                claim.state().name(),
                claim.effectiveAt(),
                claim.releasedAt(),
                claim.reason(),
                personal ? PersonalLedger.visibleReleaseReason(claim.releaseReason()) : claim.releaseReason(),
                Long.toString(claim.sourceVersion()),
                claim.operationId(),
                historyOf(traced.history(), personal));
    }

    static List<HttpViews.ClaimHistoryView> historyOf(List<HistoryRow> rows) {
        // P15 的历史在读取时已经按来源过滤。
        return historyOf(rows, false);
    }

    private static List<HttpViews.ClaimHistoryView> historyOf(List<HistoryRow> rows, boolean personal) {
        return rows.stream()
                .map(row -> new HttpViews.ClaimHistoryView(
                        row.eventId(),
                        row.state().name(),
                        row.effectiveAt(),
                        row.processedAt(),
                        personal && row.state() == ClaimState.RELEASED
                                ? PersonalLedger.visibleReleaseReason(row.reason()) : row.reason(),
                        row.operationId(),
                        row.auditEventId(),
                        Long.toString(row.sourceVersion())))
                .toList();
    }

    static List<HttpViews.ClaimView> ofAll(List<TracedClaim> traced) {
        return traced.stream().map(ClaimViews::of).toList();
    }
}
