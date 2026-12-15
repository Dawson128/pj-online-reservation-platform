package cn.edu.campus.reservation.g4.application;

import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimDetail;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 台账条目 + 它的最近历史。
 *
 * <p>契约 {@code Claim.history} 是<b>必填</b>且至少 1 条——台账从来不是凭空出现的，
 * 至少有一条"建立"的历史。所以视图组装必须把两者一起给出，不能只返回主体再让前端
 * 猜要不要另发一次请求。
 *
 * @param claim   台账主体
 * @param history 最近若干条历史，按处理时刻升序
 */
public record TracedClaim(ClaimDetail claim, List<HistoryRow> history) {

    public TracedClaim {
        Objects.requireNonNull(claim, "claim 不能为空");
        Objects.requireNonNull(history, "history 不能为空");
        history = List.copyOf(history);
    }
}

/**
 * 把台账主体与历史拼起来。
 *
 * <p>为什么用静态工具而不是再注册一个 bean：它没有状态、没有依赖注入需求，
 * 做成 bean 只会多一个需要保证"构造器恰好一个"的组件（见 {@code G4ComponentShapeTest}），
 * 收益为零。
 *
 * <p>历史<b>批量</b>加载：一页 20 条台账逐条查历史就是 20 次往返，
 * 追溯页恰恰是管理员会反复刷的页面。
 */
final class ClaimAssembler {

    /** 契约 {@code Claim.history} 的上限。 */
    static final int HISTORY_LIMIT = 100;

    private ClaimAssembler() {
    }

    static List<TracedClaim> withHistory(ResourceQueryRepository queries, List<ClaimDetail> claims) {
        Objects.requireNonNull(queries, "queries 不能为空");
        if (claims.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = new ArrayList<>(claims.size());
        for (ClaimDetail claim : claims) {
            ids.add(claim.id());
        }
        Map<UUID, List<HistoryRow>> histories = queries.readRecentHistory(ids, HISTORY_LIMIT);

        List<TracedClaim> result = new ArrayList<>(claims.size());
        for (ClaimDetail claim : claims) {
            result.add(new TracedClaim(claim, histories.getOrDefault(claim.id(), List.of())));
        }
        return result;
    }

    static TracedClaim one(ResourceQueryRepository queries, ClaimDetail claim) {
        return withHistory(queries, List.of(claim)).get(0);
    }
}
