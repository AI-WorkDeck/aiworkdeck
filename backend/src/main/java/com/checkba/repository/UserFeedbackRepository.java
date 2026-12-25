// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.UserFeedback;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface UserFeedbackRepository extends JpaRepository<UserFeedback, Long> {

    /** 优化者每轮取的就是这一批：待分诊 + 重试次数没到顶，最老的先处理。 */
    List<UserFeedback> findByStatusAndAttemptsLessThanOrderByIdAsc(String status, int maxAttempts, Pageable pageable);

    /** 系统发起的复核单，与 {@link UserFeedback#isSystemReview()} 同一口径。 */
    String SYSTEM_REVIEW = "f.source = 'CLOUD' and f.userId is not null and f.platform = 'system-content-review'"
            + " and f.installId = concat('mobile-assistant-', cast(f.userId as string)) and f.clientRef like 'review-%'";

    /**
     * 复核单何时到期：<b>自处理完毕（结案）起算，没结案的不删</b>。保存期限的起算点只写在这一处。
     */
    String REVIEW_EXPIRED = "f.status = 'RESOLVED' and f.resolvedAt < :cutoff";

    /** 未结案的系统复核单排最前，其余按编号倒序。 */
    String REVIEWS_FIRST = " order by case when " + SYSTEM_REVIEW + " and f.status <> 'RESOLVED' then 0 else 1 end, f.id desc";

    @Query("select f from UserFeedback f where f.status = :status" + REVIEWS_FIRST)
    List<UserFeedback> listByStatus(@Param("status") String status, Pageable pageable);

    @Query("select f from UserFeedback f" + REVIEWS_FIRST)
    List<UserFeedback> listAll(Pageable pageable);

    /** 到期的系统复核单，加行锁读出：随后在同一事务里删处置历史与这些行。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from UserFeedback f where " + SYSTEM_REVIEW + " and " + REVIEW_EXPIRED + " order by f.id")
    List<UserFeedback> lockExpiredSystemReviews(@Param("cutoff") LocalDateTime cutoff);

    /** 建单早于 {@code before} 仍没结案的系统复核单编号。 */
    @Query("select f.id from UserFeedback f where " + SYSTEM_REVIEW
            + " and f.status <> 'RESOLVED' and f.createdAt < :before order by f.id")
    List<Long> findOpenSystemReviewIds(@Param("before") LocalDateTime before);

    /** 人工处置用：先锁住这一行再写处置记录，与到期清理互斥，不会留下没有主单的处置记录。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from UserFeedback f where f.id = :id")
    Optional<UserFeedback> findByIdForUpdate(@Param("id") Long id);

    @Modifying
    @Query("delete from UserFeedback f where f.id in :ids")
    int deleteByIds(@Param("ids") List<Long> ids);

    /** 用户自己提交过的反馈（浮窗「我的反馈」用），最新的在前。 */
    List<UserFeedback> findByUserIdOrderByIdDesc(Long userId, Pageable pageable);

    long countByStatus(String status);

    /** 待上传到云端收件箱的本机反馈（只传本机自己产生的，收上来的不再转发）。 */
    List<UserFeedback> findByUploadedFalseAndSourceOrderByIdAsc(String source, Pageable pageable);

    /** 已上传、还在等云端处理结果的本机反馈（含已通知但仍可能人工结案的 EMAILED）。 */
    List<UserFeedback> findByUploadedTrueAndSourceAndStatusInOrderByIdAsc(
            String source, List<String> statuses, Pageable pageable);

    /** 幂等键：同一个安装的同一条反馈，重传不得在云端变成两条。 */
    Optional<UserFeedback> findByInstallIdAndClientRef(String installId, String clientRef);

    /** 系统复核单按幂等键找：只认 {@link UserFeedback#isSystemReview()} 的行，同键的别的行不算。 */
    List<UserFeedback> findAllByInstallIdAndClientRefOrderByIdAsc(String installId, String clientRef);

    /**
     * 客户端凭 installId 自证身份查回执：鉴权就是 installId 本身，
     * 必须与 source=CLOUD 一起过滤，绝不能只按 clientRef 查（那样谁都能猜别人的编号）。
     */
    List<UserFeedback> findByInstallIdAndSourceAndClientRefIn(
            String installId, String source, List<String> clientRefs);

    long countByInstallIdAndCreatedAtAfter(String installId, LocalDateTime after);

    long countByCreatedAtAfter(LocalDateTime after);

    /**
     * 待上传的本机反馈，跳过源码 dev 构建的行（dev-board#2587）。单独一条查询而不是取一批再跳过：
     * 同一个本机库里排在前面的 dev 行不能把后面正式版的行永远挡在批次外。
     */
    @Query("select f from UserFeedback f where f.uploaded = false and f.source = :source"
            + " and (f.appVersion is null or lower(trim(f.appVersion)) <> 'dev') order by f.id asc")
    List<UserFeedback> findUploadableExcludingDevBuilds(@Param("source") String source, Pageable pageable);

    /** 同一安装、同一段话、还在待分诊的那条（dev-board#2587：后来的记为它的重复，不重复进队列）。 */
    Optional<UserFeedback> findFirstByInstallIdAndTextAndStatusAndCreatedAtAfterOrderByIdAsc(
            String installId, String text, String status, LocalDateTime after);

    /** 近期交过一字不差同一段话的其他正式版安装数（dev 构建的行不算，dev-board#2587）。 */
    @Query("select count(distinct f.installId) from UserFeedback f where f.text = :text"
            + " and f.installId <> :installId and f.createdAt > :after"
            + " and (f.appVersion is null or lower(trim(f.appVersion)) <> 'dev')")
    long countOtherReleaseInstallsWithText(@Param("text") String text, @Param("installId") String installId,
                                           @Param("after") LocalDateTime after);
}
