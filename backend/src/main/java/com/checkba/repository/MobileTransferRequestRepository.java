// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.MobileTransferRequest;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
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

    /** 已扣未退的行（EXPIRED/FAILED 且退款失败过或还没退），TTL 清扫每轮兜底重试一次。账户已注销的不取：没有可退的账户。 */
    @Query("select t from MobileTransferRequest t where t.status in ?1 and t.chargedCredits is not null and t.refundedAt is null"
            + " and not exists (select 1 from AccountDeletionJob j where j.userId = t.userId and j.status not in ('PREPARING', 'ABORTED'))")
    List<MobileTransferRequest> findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNull(
            List<String> statuses);

    /** 同上，只取这段时间里结束的，供几分钟一次的补退。 */
    @Query("select t from MobileTransferRequest t where t.status in ?1 and t.chargedCredits is not null and t.refundedAt is null"
            + " and t.updatedAt between ?2 and ?3 and not exists (select 1 from AccountDeletionJob j where j.userId = t.userId and j.status not in ('PREPARING', 'ABORTED'))")
    List<MobileTransferRequest> findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNullAndUpdatedAtBetween(
            List<String> statuses, LocalDateTime from, LocalDateTime to);

    /** 这一笔已经结束、扣过费、还没退成。直接问库，不受本次请求里读过的旧值影响。 */
    boolean existsByIdAndStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNull(Long id, List<String> statuses);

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

    /**
     * 存不进、又没能当场结束的拉取：把拒绝原因记在 payloadJson 上（拉取行别处不用这一列）。
     * 不拿账户锁，只改仍是 STAGED 的；已经存成或已经结束的不动。
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("update MobileTransferRequest t set t.payloadJson = :reason, t.updatedAt = :now"
            + " where t.id = :id and t.kind = 'PULL' and t.status = 'STAGED'")
    int markSaveRefused(@Param("id") Long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    /** 带着上面那个记号、还没结束的拉取。 */
    @Query("select t from MobileTransferRequest t"
            + " where t.kind = 'PULL' and t.status = 'STAGED' and t.payloadJson is not null")
    List<MobileTransferRequest> findRefusedButOpen();

    /** 退款成功后只记这一列；已经记过的不改。 */
    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("update MobileTransferRequest t set t.refundedAt = :at where t.id = :id and t.refundedAt is null")
    int markRefunded(@Param("id") Long id, @Param("at") LocalDateTime at);

    /** 电脑上这个案卷的全部传输，锁住再改：和正在进行的上传、取消互斥。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from MobileTransferRequest t"
            + " where t.userId = :userId and t.deviceId = :deviceId and t.projectKey = :projectKey order by t.id")
    List<MobileTransferRequest> lockOfProject(@Param("userId") Long userId, @Param("deviceId") String deviceId,
                                              @Param("projectKey") String projectKey);

    List<MobileTransferRequest> findByUserId(Long userId);

    /**
     * The account is gone: what was sent goes, what it cost and the numbers that match it to the ledger stay
     * (dev-board#2715). Files in transit are deleted by the caller.
     */
    @Modifying(flushAutomatically = true)
    @Query("update MobileTransferRequest t set t.deviceId = '', t.projectKey = '', t.remoteFileId = null, t.fileName = null,"
            + " t.fileSize = null, t.storagePath = null, t.payloadJson = null, t.errorMessage = null, t.updatedAt = :now,"
            + " t.status = case when t.status in ('PENDING', 'STAGED') then 'EXPIRED' else t.status end where t.userId = :userId")
    int closeByUserId(@Param("userId") Long userId, @Param("now") LocalDateTime now);
}
