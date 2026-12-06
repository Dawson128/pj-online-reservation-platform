package cn.edu.campus.reservation.g4.api;

/**
 * 分页请求参数。
 *
 * <p>边界与技术文档 §5.6 / 契约 {@code g4.yaml} 的查询参数一致：
 * 页码从 1 开始、最大 1000000；每页 1—100 条，默认 20。
 *
 * <p>越界页（例如 total=5 却请求第 3 页）<b>不报错</b>：返回空列表但保留 {@code total}，
 * 这样前端翻页时不会因为数据被并发删除而整页失败。
 */
public record PageRequest(int page, int pageSize) {

    public static final int MAX_PAGE = 1_000_000;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int DEFAULT_PAGE_SIZE = 20;

    public PageRequest {
        if (page < 1 || page > MAX_PAGE) {
            throw new IllegalArgumentException("page 必须在 1.." + MAX_PAGE + "，实际 " + page);
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("pageSize 必须在 1.." + MAX_PAGE_SIZE + "，实际 " + pageSize);
        }
    }

    public static PageRequest of(int page, int pageSize) {
        return new PageRequest(page, pageSize);
    }

    /** 第 1 页、默认每页条数。 */
    public static PageRequest firstPage() {
        return new PageRequest(1, DEFAULT_PAGE_SIZE);
    }

    /** SQL 偏移量。page 上界 1000000 × pageSize 上界 100 仍在 int 范围内。 */
    public int offset() {
        return (page - 1) * pageSize;
    }
}
