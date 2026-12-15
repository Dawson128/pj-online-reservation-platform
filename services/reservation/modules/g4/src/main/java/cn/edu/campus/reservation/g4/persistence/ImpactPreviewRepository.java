package cn.edu.campus.reservation.g4.persistence;

import cn.edu.campus.reservation.g4.api.PageRequest;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.ItemRow;
import cn.edu.campus.reservation.g4.persistence.ImpactRows.PreviewRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.PageSlice;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 影响预览的持久化（G4-P06 / G4-P07）。
 *
 * <p>与方法上声明的"读写分离"不冲突：预览表不是台账，它不承载任何业务事实，
 * 写入预览不会改变"谁占了哪"。因此这里的插入<b>不需要房间锁</b>——
 * 需要锁的是提交（G4-P08/P12），那一步由协调器负责。
 *
 * <p>但有一条必须守住：<b>预览与提交必须看到同一个房间版本</b>。预览记录里存了
 * {@code roomVersion}，提交时在锁内比对；不相等就是 {@code IMPACT_CHANGED}。
 * 如果只比对摘要而不比版本，房间被改过一次又改回来，摘要相同但受影响集合已经变了。
 */
public interface ImpactPreviewRepository {

    /**
     * 写入预览头与全部明细。
     *
     * <p>调用方负责事务：头与明细必须同生同死，明细写了头没写会让 P07 读出孤儿行。
     */
    void insertPreview(PreviewRow preview, List<ItemRow> items);

    /** 按 ID 取预览头；不存在返回空。是否过期、是否本人由调用方判断。 */
    Optional<PreviewRow> findPreview(UUID previewId);

    /** 分页读取明细，按 {@code seq} 升序。 */
    PageSlice<ItemRow> readItems(UUID previewId, PageRequest page);

    /**
     * 清理已过期预览。
     *
     * <p>不放进业务路径：预览过期是正常现象，不该让读请求承担删除成本。
     * 由计划任务或 DBA 调用，返回值仅用于观察。
     */
    int deleteExpired(Instant now);
}
