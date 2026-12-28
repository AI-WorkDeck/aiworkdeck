// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 记录每次 LLM 调用的 Token 消耗与预估费用。
 * 用于后续按用户/项目计费。
 */
@Entity
@Table(name = "token_usage", indexes = @Index(name = "idx_token_usage_turn", columnList = "turn_tag"))
public class TokenUsage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column
    private Long userId;

    @Column
    private Long projectId;

    /**
     * 调用的模型名称 (e.g. "anthropic/claude-3.5-sonnet")
     */
    @Column(nullable = false)
    private String model;

    @Column(nullable = false)
    private Integer promptTokens;

    @Column(nullable = false)
    private Integer completionTokens;

    @Column(nullable = false)
    private Integer totalTokens;

    /**
     * 本次调用产生的费用（单位：美元或其他基准货币，保留6位小数）
     */
    @Column(precision = 19, scale = 6)
    private BigDecimal cost;

    /**
     * 本次调用 promptTokens 中命中提示缓存的部分（缓存读，约按输入价 1/10 计）。
     * 可空：历史行、上游没回缓存字段的通道为 null（与「命中 0」区分开）。ddl-auto 自动建列。
     */
    @Column
    private Integer cachedTokens;

    /** 本次调用写入提示缓存的 token 数（Anthropic/Qwen 显式缓存，约 1.25x 输入价）。可空，语义同 cachedTokens。 */
    @Column
    private Integer cacheWriteTokens;

    /**
     * 平台通道（国际站 OpenRouter）在最后一个流事件 {@code usage.cost} 里回报的本次调用实扣（美元，厂商口径，未含加价与汇率）
     * （dev-board#2512）。只用于交办「结算中」的估算，不进 cost、不改对账与结算；没回、非 OpenRouter 通道、非流式调用为 null。
     */
    @Column(precision = 20, scale = 10)
    private java.math.BigDecimal providerCost;

    /**
     * cost 的口径（Spec §3「本地统计 vs 平台结算」两套数字必须分开标注）：
     * <ul>
     *   <li>{@code estimate}：BYOK 通道，按 {@code AllowedModels} 的单价表本地估算，不是真实账单；</li>
     *   <li>{@code platform}：平台通道，来自 OpenRouter 账户实际扣费，是真花的钱。</li>
     * </ul>
     * platform 行在对账完成前 cost 为 null——平台的钱不允许用估算值顶替。
     */
    @Column(length = 16)
    private String costSource;

    @Column(nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
    
    /**
     * 关联的会话ID (可选)
     */
    @Column(length = 64)
    private String conversationId;

    /** 用量发生时所在的站点：匿名日聚合按它只发往该站点。null = 旧数据，不计入聚合。 */
    @Column(length = 32)
    private String site;

    public String getSite() {
        return site;
    }

    public void setSite(String site) {
        this.site = site;
    }

    /** Billing tag of the turn this call belongs to (dev-board#2632); null outside a turn and on older rows. */
    @Column(length = 32)
    private String turnTag;

    /** Site and account that paid (platform calls only, dev-board#2632): the machine can change account. */
    @Column(length = 96)
    private String billedTo;

    /** The turn had already made a presentation, which the website cannot assign to a turn. */
    @Column
    private Boolean presentationSpend;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Integer getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Integer promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Integer getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Integer completionTokens) {
        this.completionTokens = completionTokens;
    }

    public Integer getTotalTokens() {
        return totalTokens;
    }

    public void setTotalTokens(Integer totalTokens) {
        this.totalTokens = totalTokens;
    }

    public BigDecimal getCost() {
        return cost;
    }

    public void setCost(BigDecimal cost) {
        this.cost = cost;
    }

    public Integer getCachedTokens() {
        return cachedTokens;
    }

    public void setCachedTokens(Integer cachedTokens) {
        this.cachedTokens = cachedTokens;
    }

    public Integer getCacheWriteTokens() {
        return cacheWriteTokens;
    }

    public void setCacheWriteTokens(Integer cacheWriteTokens) {
        this.cacheWriteTokens = cacheWriteTokens;
    }

    public java.math.BigDecimal getProviderCost() {
        return providerCost;
    }

    public void setProviderCost(java.math.BigDecimal providerCost) {
        this.providerCost = providerCost;
    }

    public String getCostSource() {
        return costSource;
    }

    public void setCostSource(String costSource) {
        this.costSource = costSource;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    public String getTurnTag() {
        return turnTag;
    }

    public void setTurnTag(String turnTag) {
        this.turnTag = turnTag;
    }

    public String getBilledTo() {
        return billedTo;
    }

    public void setBilledTo(String billedTo) {
        this.billedTo = billedTo;
    }

    public Boolean getPresentationSpend() {
        return presentationSpend;
    }

    public void setPresentationSpend(Boolean presentationSpend) {
        this.presentationSpend = presentationSpend;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        TokenUsage that = (TokenUsage) o;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
