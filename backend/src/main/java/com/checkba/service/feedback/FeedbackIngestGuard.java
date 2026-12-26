// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.LangText;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 云端收件箱的准入闸。
 *
 * <p><b>为什么 ingest 不要求登录：</b>最该被听见的正是那些没注册、没付费、刚装上就撞墙的用户。
 * 要求账号等于把他们静音。代价是这条端点对公网开着，所以闸门全压在配额与体积上：
 * 单安装每天多少条、全站每天多少条、单个附件多大、一次几个附件。
 *
 * <p>限流的口径是**按天计数已入库的行**而不是内存令牌桶：进程重启不该把配额清零，
 * 而反馈本来就是低频动作，查一次 count 的代价可以忽略。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FeedbackIngestGuard {

    private final UserFeedbackRepository feedbackRepository;

    @Value("${feedback.ingest.enabled:false}")
    private boolean enabled;

    /** 单个安装每天最多传几条：一个人一天认真写 20 条反馈已经是极限 */
    @Value("${feedback.ingest.per-install-daily:20}")
    private int perInstallDaily;

    /** 全站每天上限：兜住"某个版本刚发出去，所有人同时报同一个崩溃"之外的异常量 */
    @Value("${feedback.ingest.global-daily:2000}")
    private int globalDaily;

    /** ingest 的单附件上限比本地严：截图几百 KB，几 MB 已经不正常 */
    @Value("${feedback.ingest.max-attachment-bytes:5242880}")
    private long maxAttachmentBytes;

    @Value("${feedback.ingest.max-attachments:4}")
    private int maxAttachments;

    /**
     * 单个来源 IP 每分钟最多收几条（dev-board#2587）。按 installId 计数挡不住「每次换一个新 installId」
     * 的脚本，只能再按来源压一层。真人积压补传超了也不丢：429 不算上传成功，下轮（半小时）再传。
     */
    @Value("${feedback.ingest.per-ip-per-minute:6}")
    private int perIpPerMinute;

    /** 单个来源 IP 每小时上限：律所出口 NAT 后面几十个人同一小时交 30 条反馈已经极少见。 */
    @Value("${feedback.ingest.per-ip-hourly:30}")
    private int perIpHourly;

    private static final long MINUTE_MS = 60_000L;
    private static final long HOUR_MS = 3_600_000L;
    /** 每隔这么久（惰性，随请求触发）把一小时内没占名额的来源整个清掉。 */
    private static final long SWEEP_EVERY_MS = 10 * MINUTE_MS;

    /**
     * 每个来源最近一小时占用的名额（时间戳）。进程内计数，重启清零——单实例基线，与 AuthAbuseGuard 同款取舍。
     * 没收下的请求会退回名额，所以长期留下的条目数被全站日配额兜住；每个 key 的读改写都在
     * {@code ConcurrentHashMap.compute*} 里原子完成，清理与计数不会把同一来源拆成两份。
     * 过期是惰性的：只在有请求进 {@link #reserveClient} 时顺带清，最多每 10 分钟一遍。
     */
    private final ConcurrentHashMap<String, ArrayDeque<Long>> ipHits = new ConcurrentHashMap<>();
    private volatile long lastSweep;
    private LongSupplier nowMillis = System::currentTimeMillis;

    /** 测试用：拨钟。 */
    void setClock(LongSupplier clock) {
        this.nowMillis = clock;
    }

    /** 测试用：当前在计数的来源数。 */
    int trackedSources() {
        return ipHits.size();
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 配额到顶（可重试）与请求不合法（重试也没用）分开抛，控制器据此给 429 / 400。 */
    public static class QuotaExceededException extends IllegalArgumentException {
        public QuotaExceededException(String message) {
            super(message);
        }
    }

    /** 不通过就抛：配额类抛 {@link QuotaExceededException}，其余抛 IllegalArgumentException。 */
    public void check(String installId, List<MultipartFile> files) {
        if (!enabled) throw new IllegalStateException(LangText.of("本实例未开启反馈收件箱", "The feedback inbox is not enabled on this instance"));
        // 这个前缀留给系统发起的复核单，上传方不能用
        if (installId == null || installId.isBlank() || installId.length() > 64
                || installId.trim().startsWith(com.checkba.model.entity.UserFeedback.SYSTEM_REVIEW_INSTALL_PREFIX)) {
            throw new IllegalArgumentException(LangText.of("缺少或非法的 installId", "Missing or invalid installId"));
        }
        List<MultipartFile> safe = files == null ? List.of() : files;
        if (safe.size() > maxAttachments) {
            throw new IllegalArgumentException(LangText.of("附件过多", "Too many attachments"));
        }
        for (MultipartFile f : safe) {
            if (f != null && f.getSize() > maxAttachmentBytes) {
                throw new IllegalArgumentException(LangText.of("附件过大", "Attachment is too large"));
            }
        }
        LocalDateTime since = LocalDateTime.now().minusDays(1);
        if (feedbackRepository.countByInstallIdAndCreatedAtAfter(installId, since) >= perInstallDaily) {
            throw new QuotaExceededException(LangText.of("该安装今日提交已达上限", "This installation has reached today's submission limit"));
        }
        if (feedbackRepository.countByCreatedAtAfter(since) >= globalDaily) {
            log.warn("反馈收件箱触到全站日上限 {}，本条被拒", globalDaily);
            throw new QuotaExceededException(LangText.of("今日收件已满，请稍后再试", "Today's inbox is full, please try again later"));
        }
    }

    /**
     * 按来源 IP 限速（dev-board#2587）：判定与占位在同一个 {@code compute} 里原子完成，
     * 不同 installId（不同分条锁）的并发请求也越不过上限。超了抛 {@link QuotaExceededException}（429，上传方下轮再试）。
     * 返回占位时间戳；这次没有真正新收下一行（不合法、出错）就用 {@link #releaseClient} 退回名额——
     * 否则几条永远传不上去的坏行会每轮把名额吃光，后面的好行永远轮不到。重传已收过的 clientRef 由调用方直接跳过本闸。
     * IP 取自 {@link com.checkba.util.ClientIp#of}；取不到（单测、非 HTTP 调用）就不按来源限，返回 -1。
     */
    public long reserveClient(String clientIp) {
        if (clientIp == null || clientIp.isBlank()) return -1L;
        long now = nowMillis.getAsLong();
        sweepIfDue(now);
        boolean[] over = {false};
        ipHits.compute(clientIp, (k, hits) -> {
            ArrayDeque<Long> h = hits == null ? new ArrayDeque<>() : hits;
            prune(h, now);
            long lastMinute = h.stream().filter(t -> now - t < MINUTE_MS).count();
            if (lastMinute >= perIpPerMinute || h.size() >= perIpHourly) {
                over[0] = true;
            } else {
                h.addLast(now);
            }
            return h.isEmpty() ? null : h;
        });
        if (over[0]) {
            throw new QuotaExceededException(LangText.of("提交太频繁，请稍后再试", "Too many submissions, please try again later"));
        }
        return now;
    }

    /** 退回 {@link #reserveClient} 占的那一个名额。 */
    public void releaseClient(String clientIp, long reservedAt) {
        if (clientIp == null || clientIp.isBlank() || reservedAt < 0) return;
        ipHits.computeIfPresent(clientIp, (k, hits) -> {
            hits.removeLastOccurrence(reservedAt);
            return hits.isEmpty() ? null : hits;
        });
    }

    private void sweepIfDue(long now) {
        if (now - lastSweep < SWEEP_EVERY_MS) return;
        lastSweep = now;
        for (String key : ipHits.keySet()) {
            ipHits.computeIfPresent(key, (k, hits) -> {
                prune(hits, now);
                return hits.isEmpty() ? null : hits;
            });
        }
    }

    private static void prune(ArrayDeque<Long> hits, long now) {
        while (!hits.isEmpty() && now - hits.peekFirst() >= HOUR_MS) hits.pollFirst();
    }

    /**
     * installId 维度的分条锁，供 {@code FeedbackIngestController#ingest} 把
     * check() 与真正的落库动作（{@code FeedbackService.ingest}）包进同一段互斥区间。
     *
     * <p>check() 只读 count，真正的插入在别处（FeedbackService.ingest），二者之间
     * 此前完全没有互斥：两个并发请求都能查到"还没到每日上限"再各自落库，共同越过配额。
     * 全站日上限不在这把锁的保护范围内——不同 installId 之间仍可能小幅越过，
     * 但这不是这道闸主要防的"同一个人一次性猛刷"场景，2000/天的余量也足够宽松，
     * 不值得为此换成跨请求的全局串行。
     *
     * <p>固定条数的锁数组而非按 installId 建 Map：写法与 ProjectMemoryExtractor 的
     * PROJECT_LOCKS 同款，避免锁随 installId 数量无界增长。单实例基线。
     */
    private static final Object[] INSTALL_LOCKS = new Object[32];

    static {
        for (int i = 0; i < INSTALL_LOCKS.length; i++) {
            INSTALL_LOCKS[i] = new Object();
        }
    }

    public Object lockFor(String installId) {
        int idx = installId == null ? 0 : Math.floorMod(installId.hashCode(), INSTALL_LOCKS.length);
        return INSTALL_LOCKS[idx];
    }

    /** 供状态展示：收件箱是否在收、今天收了多少。 */
    public long todayCount() {
        return feedbackRepository.countByCreatedAtAfter(LocalDateTime.now().minusDays(1));
    }

    public long pendingCount() {
        return feedbackRepository.countByStatus(UserFeedback.STATUS_NEW);
    }
}
