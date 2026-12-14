-- =============================================================================
-- G4 空间资源：开放例外的"整日关闭"表达
--
-- owner : G4
-- schema: m1
-- 依据  : 需求 §6.2（开放时间与停用）、技术 §4.3（Opening/ExceptionDay）、
--         需求 §6.3（影响预览需能说明停用当天的情况）
--
-- 背景（这是一次真实缺陷修复，不是功能扩展）：
-- 001 的 opening_exception 只有 start_minute/end_minute，且 CHECK 要求 start < end。
-- 这意味着"国庆整日闭馆"这一类规则**根本无法录入**：
--   * 不建记录 = 该日无例外，沿用周规则，仍然是开放的；
--   * 建一条 0..0 的记录 = 违反 start < end；
--   * 建一条 0..1 的记录 = 只关闭 00:00-00:01，语义完全错误。
-- 001 的表注释写了"有记录但无可用段 = 整日关闭"，但结构上无法表达这个状态。
--
-- 本迁移用 is_closed 显式标记，并把区间改为"关闭日可为空、开放日必填"。
-- 之所以新增 004 而不是改 001：001 已合入主干，迁移一旦合入不得改写校验和。
-- =============================================================================

ALTER TABLE opening_exception
    ADD COLUMN is_closed boolean NOT NULL DEFAULT false;

COMMENT ON COLUMN opening_exception.is_closed IS
    'true=该日整日关闭，此时 start_minute/end_minute 必须为空；false=按区间开放。';

-- 关闭日没有区间，先放开非空约束，再由下面的复合 CHECK 保证"开放日必填"。
ALTER TABLE opening_exception ALTER COLUMN start_minute DROP NOT NULL;
ALTER TABLE opening_exception ALTER COLUMN end_minute   DROP NOT NULL;

-- 三条旧约束对 NULL 一律放行（CHECK 结果为 UNKNOWN 视为通过），
-- 无法区分"关闭日"和"漏填区间"，因此合并成一条显式约束。
ALTER TABLE opening_exception DROP CONSTRAINT opening_exception_start_ck;
ALTER TABLE opening_exception DROP CONSTRAINT opening_exception_end_ck;
ALTER TABLE opening_exception DROP CONSTRAINT opening_exception_order_ck;

ALTER TABLE opening_exception
    ADD CONSTRAINT opening_exception_interval_ck CHECK (
        (is_closed AND start_minute IS NULL AND end_minute IS NULL)
        OR (
            (NOT is_closed)
            -- 必须显式判 IS NOT NULL：SQL 的三值逻辑下，NULL BETWEEN ... 结果是 UNKNOWN，
            -- 而 CHECK 对 UNKNOWN 是放行的，只写 BETWEEN 会让"开放日缺区间"直接通过。
            AND start_minute IS NOT NULL
            AND end_minute IS NOT NULL
            AND start_minute BETWEEN 0 AND 1439
            AND end_minute BETWEEN 1 AND 1440
            AND start_minute < end_minute
        )
    );

COMMENT ON CONSTRAINT opening_exception_interval_ck ON opening_exception IS
    '关闭日必须无区间；开放日必须有合法且 start<end 的区间。二者不可混用。';

-- 同一规则的同一天不允许既关闭又开放：关闭日只保留 seq=1 一行，
-- 由唯一约束 (rule_id, business_date, seq) 保证不重复；跨 seq 的混用由应用层拒绝，
-- 并在打开规则时校验（见 OpeningCalendar 的例外整体覆盖语义）。
