// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 每用户一把的平台 AI 通道密钥（server 模式多租户）。
 *
 * <p>为什么不挂在 {@link AccountBinding} 上：那张表是纯身份映射、每次桥接登录都要读，
 * 把密文塞进去会改变它的安全等级；分表还让「吊销即删行」不碰身份数据。
 *
 * <p>{@code keyEnc} 是限权平台 runtime key 明文的 AES-256-GCM 密文
 * （{@link com.checkba.service.ai.PlatformAiKeyCipher}）。awdk_ 账户 Key 明文
 * <b>永不落库</b>——本表存的是它换来的、额度受本站网关（百炼）或 OpenRouter 强制的 runtime key。
 */
@Entity
@Table(name = "platform_ai_key",
        uniqueConstraints = @UniqueConstraint(columnNames = {"user_id"}))
@Data
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
public class PlatformAiKey {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @EqualsAndHashCode.Include
    private Long id;

    @Column(nullable = false)
    private Long userId;

    /** 密文，格式 v1:<ivB64>:<tagB64>:<cipherB64>。 */
    @Column(nullable = false, length = 1024)
    private String keyEnc;

    /** SHA-256(明文) 前 12 位十六进制：模型实例缓存键与对账 baseline 的分桶键。 */
    @Column(nullable = false, length = 32)
    private String keyFingerprint;

    /** 官网返回的额度上限（美元），展示用；官网未给时为 null。 */
    private Double limitUsd;

    /**
     * 站点计价币种（CNY/USD）与 provision 当时的官网汇率、毛利乘数（官网 ai-usage 给的）。
     * limitUsd/用量是美元，用户钱包是站点币种：实付 = 美元 × 汇率 × 毛利乘数。
     * 官网没给或取不到时为 null，展示端退回美元并标明，不自己猜汇率。
     */
    @Column(length = 8)
    private String currency;

    private Double exchangeRate;

    private Double marginMultiplier;

    @Column(length = 20)
    private String provider;

    @Column(length = 512)
    private String baseUrl;

    @Column(length = 200)
    private String defaultModel;

    /** Closed-weight families the website allowed for this key ("anthropic,openai"), null for none; see {@code ServerAiRegion}. */
    @Column(length = 60)
    private String closedWeight;

    @Column(nullable = false)
    private LocalDateTime fetchedAt;

    /**
     * 最近一次向对应平台验证成功的时间。超过 30 天未成功验证即判为过期
     * （与 EntitlementService/LicenseService 的 OFFLINE_GRACE 同口径：
     * 永久离线不能等于永久可用）。
     */
    @Column(nullable = false)
    private LocalDateTime lastVerifiedAt;
}
