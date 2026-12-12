package cn.edu.campus.reservation.g4.api;

import java.util.List;
import java.util.Objects;

/**
 * 分页结果。
 *
 * <p>{@code total} 是<b>满足筛选条件的总数</b>，不是本页条数，也不是全表条数。
 * 前端翻页、计算总页数都依赖它，因此分页查询必须单独执行计数，不能省略。
 *
 * @param items    当前页数据；越界页为空列表
 * @param page     当前页码，从 1 开始
 * @param pageSize 每页条数
 * @param total    满足条件的总条数
 * @param <T>      条目类型
 */
public record PageResult<T>(List<T> items, int page, int pageSize, long total) {

    public PageResult {
        Objects.requireNonNull(items, "items 不能为空");
        if (page < 1) {
            throw new IllegalArgumentException("page 必须从 1 开始，实际 " + page);
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize 必须大于 0，实际 " + pageSize);
        }
        if (total < 0) {
            throw new IllegalArgumentException("total 不能为负，实际 " + total);
        }
        items = List.copyOf(items);
    }

    public static <T> PageResult<T> of(List<T> items, PageRequest request, long total) {
        Objects.requireNonNull(request, "request 不能为空");
        return new PageResult<>(items, request.page(), request.pageSize(), total);
    }

    /** 空结果。用于"无可访问数据"与"越界页"两种情形，语义由调用方区分。 */
    public static <T> PageResult<T> empty(PageRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        return new PageResult<>(List.of(), request.page(), request.pageSize(), 0L);
    }

    public boolean isEmpty() {
        return items.isEmpty();
    }
}
