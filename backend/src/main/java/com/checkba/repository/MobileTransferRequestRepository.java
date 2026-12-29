// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.MobileTransferRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface MobileTransferRequestRepository extends JpaRepository<MobileTransferRequest, Long> {

    /** 幂等查找：requestId 撞既有行时用它取代重复扣费/重复建行。 */
    Optional<MobileTransferRequest> findByUserIdAndRequestId(Long userId, String requestId);

    /** B 侧 /commands 的候选集：该设备当前处于 PENDING/STAGED 的行，具体三态过滤在 service 层做
     * （LIST/PULL 看 PENDING、PUSH 看 STAGED，不是简单的笛卡尔积）。 */
    List<MobileTransferRequest> findByUserIdAndDeviceIdAndStatusIn(
            Long userId, String deviceId, List<String> statuses);

    /** TTL 清扫按 (kind, status, 创建时间早于 cutoff) 取一批过期行。 */
    List<MobileTransferRequest> findByKindAndStatusAndCreatedAtBefore(
            String kind, String status, LocalDateTime cutoff);

    /** 已送达或已失败、中转原件还没删掉的行，TTL 清扫每轮再删一次。 */
    List<MobileTransferRequest> findByStatusAndStoragePathIsNotNull(String status);

    /** 已扣未退的行（EXPIRED/FAILED 且退款失败过或还没退），TTL 清扫每轮兜底重试一次。 */
    List<MobileTransferRequest> findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNull(
            List<String> statuses);

    /** 同上，只取这段时间里结束的，供几分钟一次的补退。 */
    List<MobileTransferRequest> findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNullAndUpdatedAtBetween(
            List<String> statuses, LocalDateTime from, LocalDateTime to);

    /** 同一份文件没办完的拉取（预览不算），新的在前；{@code askedAt} 以后才送达的也算没办完。 */
    @Query("select t from MobileTransferRequest t where t.userId = :userId and t.kind = 'PULL'"
            + " and t.deviceId = :deviceId and t.projectKey = :projectKey and t.remoteFileId = :fileId"
            + " and (t.previewOnly is null or t.previewOnly = false)"
            + " and (t.status in ('PENDING', 'STAGED') or (t.status = 'DELIVERED' and t.updatedAt >= :askedAt))"
            + " order by t.id desc")
    List<MobileTransferRequest> findSamePull(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                                             @Param("projectKey") String projectKey, @Param("fileId") String fileId,
                                             @Param("askedAt") LocalDateTime askedAt);

    @Modifying
    @Query("update MobileTransferRequest t set t.payloadJson = :mark where t.id = :id")
    int markShared(@Param("id") Long id, @Param("mark") String mark);

    /** 未投递 blob 的字节总和，与 MobileMediaInbox 同口径，两表之和才是配额共池的真实占用。 */
    @Query("select coalesce(sum(t.fileSize), 0) from MobileTransferRequest t"
            + " where t.userId = :userId and t.storagePath is not null")
    long sumPendingBytes(@Param("userId") Long userId);

    /** upload 落 STAGED 的条件更新：仅当行仍是 PENDING 才生效，避免陈旧实体把已取消/退款的行复活。 */
    @Modifying(clearAutomatically = true)
    @Query("update MobileTransferRequest t set t.status = 'STAGED', t.storagePath = :path, t.fileSize = :size,"
            + " t.updatedAt = :now where t.id = :id and t.status = 'PENDING'")
    int stageIfPending(@Param("id") Long id, @Param("path") String path, @Param("size") long size,
                       @Param("now") LocalDateTime now);

    /** cancel 的条件更新：仅当行仍是 PENDING 才抢到 FAILED 转换，和 stageIfPending 互斥。 */
    @Modifying
    @Query("update MobileTransferRequest t set t.status = 'FAILED', t.updatedAt = :now"
            + " where t.id = :id and t.status = 'PENDING'")
    int failIfPending(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 退款成功后只记这一列；已经记过的不改。 */
    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("update MobileTransferRequest t set t.refundedAt = :at where t.id = :id and t.refundedAt is null")
    int markRefunded(@Param("id") Long id, @Param("at") LocalDateTime at);

    List<MobileTransferRequest> findByUserId(Long userId);
    long deleteByUserId(Long userId);
}
