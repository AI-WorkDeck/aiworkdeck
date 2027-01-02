// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.DeviceToken;
import com.checkba.repository.DeviceTokenRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

@Service
public class DeviceTokenService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DeviceTokenService.class);

    public static final String TOKEN_PREFIX = "awdt_";

    /**
     * lastUsedAt 写回节流：一分钟内的重复请求不再落盘。
     * 修复病灶：resolveUserId 原来对每一次设备令牌请求都无条件 SELECT+UPDATE，
     * 云端协作客户端任何一次轮询/只读请求都会被打成一次写库，放大 DB 写负载与行锁竞争。
     * 与同一文件夹下 UserSessionService 的 TOUCH_INTERVAL 是同一手法，数值也保持一致。
     */
    static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DeviceTokenRepository repository;

    /**
     * 官网登录变更撤销同步钩子：由开启了账户桥接（{@code security.awdk-login-enabled=true}）的
     * 云端/案件服务 {@code SignInChangeService} 注册。未开启桥接的桌面端与自部署服务器为 null，
     * 保持原有本地查库行为向后兼容。
     */
    public interface RevocationSync {
        /** 已落库的撤销同步代次，用于在查库前后识别并发同步是否刚作废过令牌。 */
        long appliedGeneration();

        /**
         * 若距上次同步已超过新鲜度窗口则按需拉取官网 {@code sign-in-changes}；
         * 在查库之前调用以避免在持有 OSIV 数据库连接时等待同步锁。
         */
        void syncIfStale();
    }

    private volatile RevocationSync revocationSync;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    public DeviceTokenService(DeviceTokenRepository repository) {
        this.repository = repository;
        AuthController.registerDeviceTokenService(this);
    }

    void setEntityManager(jakarta.persistence.EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    public void registerRevocationSync(RevocationSync sync) {
        this.revocationSync = sync;
    }

    public record IssuedToken(Long id, String plaintext) {}

    public IssuedToken issue(Long userId, String name) {
        return issue(userId, name, null);
    }

    /** @param accountKey 换出本令牌的官网账户 Key 明文；只存 SHA-256，供官网移除该 Key 时找到对应令牌 */
    public IssuedToken issue(Long userId, String name, String accountKey) {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String plaintext = TOKEN_PREFIX
                + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        DeviceToken t = new DeviceToken();
        t.setUserId(userId);
        t.setTokenHash(sha256(plaintext));
        t.setName(name == null || name.isBlank()
                ? LangText.of("未命名设备", "Unnamed device") : name.trim());
        t.setCreatedAt(LocalDateTime.now());
        t.setAccountKeyHash(accountKey == null ? null : sha256(accountKey));
        t = repository.save(t);
        if (firmAudit != null) {
            firmAudit.record(com.checkba.service.audit.FirmAuditLog.event("DEVICES", "DEVICE_TOKEN_ISSUED").actor(userId)
                    .target("DEVICE_TOKEN", t.getId(), t.getName()));
        }
        return new IssuedToken(t.getId(), plaintext);
    }

    /** 律所审计日志（S20）：设备连接（含账户 Key 桥接登录）与撤销。只记令牌行 id 与设备名，不记令牌。 */
    private com.checkba.service.audit.FirmAuditLog firmAudit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFirmAudit(com.checkba.service.audit.FirmAuditLog firmAudit) { this.firmAudit = firmAudit; }

    /**
     * 解析结果：这枚令牌是谁的（{@code userId}）、是哪一台设备（{@code tokenId}）。
     *
     * <p>设备维度是协作事件区分「你在另一台电脑」与「同事」的唯一依据——同一个官网
     * 账号在两台机器上桥接落到**同一行** app_users，光有 userId 分不出是哪台机器。
     */
    public record ResolvedToken(Long userId, Long tokenId) {}

    /** 未命中返回 null——调用方（静态鉴权入口）把 null 当未登录处理。 */
    public Long resolveUserId(String plaintext) {
        ResolvedToken resolved = resolve(plaintext);
        return resolved == null ? null : resolved.userId();
    }

    /** 解析本体，未命中或已撤销返回 null。顺带按节流窗口条件更新 lastUsedAt（已撤销令牌绝不更新 lastUsedAt）。 */
    public ResolvedToken resolve(String plaintext) {
        if (plaintext == null || !plaintext.startsWith(TOKEN_PREFIX)) return null;
        String tokenHash = sha256(plaintext);
        RevocationSync sync = this.revocationSync;
        // 先于 JPA 查库执行按需同步：避免在持有 OSIV Hikari 连接的状态下等待同步锁（防 AB-BA 死锁），
        // 也避免同步提交前就把旧实体提前载入当前请求的 Hibernate 一级缓存。
        if (sync != null) {
            sync.syncIfStale();
        }
        long genBeforeLookup = sync != null ? sync.appliedGeneration() : 0L;
        DeviceToken t = findFreshByTokenHash(tokenHash, false);
        if (t == null || t.getRevokedAt() != null) return null;
        if (sync != null && sync.appliedGeneration() != genBeforeLookup) {
            t = findFreshByTokenHash(tokenHash, true);
            if (t == null || t.getRevokedAt() != null) return null;
        }
        LocalDateTime now = LocalDateTime.now();
        // 节流：lastUsedAt 从未写过，或已超过节流窗口，才执行原子条件更新；
        // 仅更新 WHERE id = :id AND revoked_at IS NULL，绝不走整行 save()，
        // 返回 0 行表示并发刚被撤销，立即拒认且不污染 lastUsedAt / revoked_at。
        if (t.getLastUsedAt() == null || t.getLastUsedAt().plus(TOUCH_INTERVAL).isBefore(now)) {
            int updated = repository.touchLastUsedIfActive(t.getId(), now);
            if (updated == 0) return null;
        }
        return new ResolvedToken(t.getUserId(), t.getId());
    }

    /**
     * 绕过 OSIV 一级缓存读取最新令牌状态：读取后立即 detach，不让实体滞留在请求级 PersistenceContext 中；
     * 若本请求别处此前已加载过同一行且需要强制重查，则先 refresh 再 detach。
     */
    private DeviceToken findFreshByTokenHash(String tokenHash, boolean forceRefresh) {
        DeviceToken t = repository.findByTokenHash(tokenHash).orElse(null);
        if (t != null && entityManager != null && entityManager.contains(t)) {
            if (forceRefresh) {
                try {
                    entityManager.refresh(t);
                } catch (jakarta.persistence.EntityNotFoundException gone) {
                    return null;
                }
            }
            entityManager.detach(t);
        }
        return t;
    }

    public void revoke(Long userId, Long tokenId) {
        repository.findById(tokenId)
                .filter(t -> t.getUserId().equals(userId) && t.getRevokedAt() == null)
                .ifPresent(t -> {
                    // 保全优先：软撤销置位 revokedAt，保留原行与历史 lastUsedAt/accountKeyHash 以备取证审计。
                    t.setRevokedAt(LocalDateTime.now());
                    repository.save(t);
                    if (firmAudit != null) {
                        firmAudit.record(com.checkba.service.audit.FirmAuditLog.event("DEVICES", "DEVICE_TOKEN_REVOKED").actor(userId)
                                .target("DEVICE_TOKEN", t.getId(), t.getName()));
                    }
                });
    }

    /** 撤销该用户满足条件的全部未撤销令牌，返回条数。 */
    public int revokeWhere(Long userId, java.util.function.Predicate<DeviceToken> condition) {
        List<DeviceToken> matched = repository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .filter(t -> t.getRevokedAt() == null && condition.test(t))
                .toList();
        matched.forEach(t -> revoke(userId, t.getId()));
        return matched.size();
    }

    public List<DeviceToken> listMine(Long userId) {
        return repository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .filter(t -> t.getRevokedAt() == null)
                .toList();
    }

    private static final long IDLE_EXPIRY_DAYS = 365;

    @Scheduled(fixedDelay = 24 * 60 * 60 * 1000L, initialDelay = 90 * 60 * 1000L)
    @Transactional
    public void purgeIdleTokens() {
        try {
            int removed = repository.deleteIdleBefore(LocalDateTime.now().minusDays(IDLE_EXPIRY_DAYS));
            if (removed > 0) {
                log.info("清理空转设备令牌 {} 条（>{} 天未用）", removed, IDLE_EXPIRY_DAYS);
            }
        } catch (Exception e) {
            log.warn("空转设备令牌清理失败: {}", e.toString());
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
