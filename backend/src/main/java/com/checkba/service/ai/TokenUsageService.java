// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.repository.TokenUsageRepository;
// import dev.langchain4j.model.output.TokenUsage; // Removed to avoid collision, use FQN
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Service
@RequiredArgsConstructor
public class TokenUsageService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TokenUsageService.class);

    private final TokenUsageRepository tokenUsageRepository;
    private final ChatModelFactory chatModelFactory;
    private final PlatformUsageAccountant platformUsageAccountant;
    private com.checkba.service.site.SiteProfileService sites;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSites(com.checkba.service.site.SiteProfileService sites) {
        this.sites = sites;
    }

    /** 一条新用量，记着此刻所在的站点（匿名统计只发往那里）。 */
    private com.checkba.model.entity.TokenUsage newUsage() {
        com.checkba.model.entity.TokenUsage entity = new com.checkba.model.entity.TokenUsage();
        if (sites != null) entity.setSite(sites.statisticsSite());
        return entity;
    }

    /**
     * 记录 Token 使用情况和成本。
     *
     * cost 分两套口径（Spec §3）：
     * <ul>
     *   <li>BYOK：按单价表本地估算，{@code costSource=estimate}——这是「本地统计」，不是账单；</li>
     *   <li>平台通道：cost 先留空，由 {@link PlatformUsageAccountant} 异步用 OpenRouter 的
     *       实际扣费补上，{@code costSource=platform}。平台的钱不允许用估算值顶替。</li>
     * </ul>
     */
    @Transactional
    public void recordUsage(Long projectId, Long userId, String modelId, dev.langchain4j.model.output.TokenUsage usage, String conversationId) {
        recordUsage(projectId, userId, modelId, usage, conversationId, null, null);
    }

    /**
     * 同上，并带上本次调用的提示缓存读/写 token 数（来自上游 usage 的 cached_tokens 等字段，只落库、不参与计费）。
     * 两个参数为 null 表示上游没回缓存字段。
     */
    @Transactional
    public void recordUsage(Long projectId, Long userId, String modelId, dev.langchain4j.model.output.TokenUsage usage,
                            String conversationId, Integer cachedTokens, Integer cacheWriteTokens) {
        recordUsageReturningId(projectId, userId, modelId, usage, conversationId, cachedTokens, cacheWriteTokens, null);
    }

    /**
     * 同上，并带上 OpenRouter 在流末尾回报的本次实扣 {@code usage.cost}（美元，可空，dev-board#2512）。
     * 只记在平台通道的行上，供交办「结算中」的估算读取；不进 cost、不影响对账。
     */
    @Transactional
    public void recordUsage(Long projectId, Long userId, String modelId, dev.langchain4j.model.output.TokenUsage usage,
                            String conversationId, Integer cachedTokens, Integer cacheWriteTokens,
                            java.math.BigDecimal providerCost) {
        recordUsageReturningId(projectId, userId, modelId, usage, conversationId, cachedTokens, cacheWriteTokens, providerCost);
    }

    /**
     * 同 {@link #recordUsage(Long, Long, String, dev.langchain4j.model.output.TokenUsage, String)}，返回落库行的 id
     * （记账失败或 usage 为空时返回 null）。抽取运行（dev-board#2506）把这些 id 挂到运行上，平台通道对账后据此汇总实扣金额。
     */
    @Transactional
    public Long recordUsageReturningId(Long projectId, Long userId, String modelId,
                                       dev.langchain4j.model.output.TokenUsage usage, String conversationId) {
        return recordUsageReturningId(projectId, userId, modelId, usage, conversationId, null, null, null);
    }

    private Long recordUsageReturningId(Long projectId, Long userId, String modelId, dev.langchain4j.model.output.TokenUsage usage,
                                        String conversationId, Integer cachedTokens, Integer cacheWriteTokens,
                                        java.math.BigDecimal providerCost) {
        if (usage == null) return null;

        try {
            com.checkba.model.entity.TokenUsage entity = newUsage();
            entity.setProjectId(projectId);
            entity.setUserId(userId);
            // model 列非空约束：空 modelId（走供应商默认模型的请求）落 "default"，
            // 否则 save 失败会把整个流式事务标记 rollback-only，对话在收尾时报错
            entity.setModel((modelId == null || modelId.isBlank()) ? "default" : modelId);
            entity.setConversationId(conversationId);
            
            int promptTokens = usage.inputTokenCount() != null ? usage.inputTokenCount() : 0;
            int completionTokens = usage.outputTokenCount() != null ? usage.outputTokenCount() : 0;
            int totalTokens = usage.totalTokenCount() != null ? usage.totalTokenCount() : (promptTokens + completionTokens);

            entity.setPromptTokens(promptTokens);
            entity.setCompletionTokens(completionTokens);
            entity.setTotalTokens(totalTokens);
            entity.setCachedTokens(cachedTokens);
            entity.setCacheWriteTokens(cacheWriteTokens);

            boolean platformChannel = isPlatformChannel();
            if (platformChannel) {
                entity.setCost(null);
                entity.setCostSource(PlatformUsageAccountant.SOURCE_PLATFORM);
                entity.setProviderCost(providerCost);
                rememberTurn(entity);
            } else {
                entity.setCost(calculateCost(modelId, promptTokens, completionTokens));
                entity.setCostSource(PlatformUsageAccountant.SOURCE_ESTIMATE);
            }

            tokenUsageRepository.save(entity);
            if (platformChannel) {
                // userId 决定这笔账查哪把 key 的累计消费（server 模式下密钥是 per-user 的）
                scheduleReconcile(entity.getId(), userId);
            }
            log.debug("Recorded usage for model {}: {} tokens, source={}",
                    modelId, totalTokens, entity.getCostSource());
            return entity.getId();
        } catch (Exception e) {
            log.error("Failed to record token usage", e);
            return null;
        }
    }

    private com.checkba.service.account.AccountService accountService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAccountService(com.checkba.service.account.AccountService accountService) {
        this.accountService = accountService;
    }

    /** What Recent Usage needs to match this call with the website's charge (dev-board#2632). */
    private void rememberTurn(com.checkba.model.entity.TokenUsage entity) {
        String tag = TurnGenerations.claim(entity.getPromptTokens(), entity.getCompletionTokens(), PlatformTurnScope.current());
        entity.setTurnTag(tag);
        if (PlatformTurnScope.hadUntaggedSpend(tag)) entity.setPresentationSpend(true);
        java.util.Optional<String> payer = PAYER.get();
        entity.setBilledTo(payer != null ? payer.orElse(null) : billingAccountOrNull());
    }

    /** Set while a call is recorded that was sent earlier: the machine can have changed account since. */
    private static final ThreadLocal<java.util.Optional<String>> PAYER = new ThreadLocal<>();

    /** Who pays for a platform call that is sent now; null when unknown. */
    public String billingAccountOrNull() {
        return accountService == null ? null : accountService.billingAccountOrNull();
    }

    /** Runs {@code record} so that its rows name {@code payer}, the account at the time the call was sent. */
    static void billedTo(String payer, Runnable record) {
        PAYER.set(java.util.Optional.ofNullable(payer));
        try {
            record.run();
        } finally {
            PAYER.remove();
        }
    }

    /**
     * 对账必须等事务提交后再入队：id 在 flush 时就有了，但对账 worker 是另一条连接，
     * 提交前 findById 查不到这条记录会静默 no-op，该条的 cost 永久留空。
     */
    private void scheduleReconcile(Long tokenUsageId, Long userId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            platformUsageAccountant.reconcileAsync(tokenUsageId, userId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                platformUsageAccountant.reconcileAsync(tokenUsageId, userId);
            }
        });
    }

    /**
     * Decision usage freezes the dispatched channel. BYOK stores the provider receipt under the existing
     * local-statistics label (estimate); platform cost stays null until cumulative reconciliation,
     * which already includes this request and must not have the receipt added a second time.
     */
    @Transactional
    public void recordDecisionUsage(Long projectId, Long userId, String conversationId, String model,
                                    int inputTokens, int outputTokens, BigDecimal providerCost, boolean platform) {
        com.checkba.model.entity.TokenUsage entity = newUsage();
        entity.setProjectId(projectId);
        entity.setUserId(userId);
        entity.setConversationId(conversationId);
        entity.setModel(model);
        entity.setPromptTokens(inputTokens);
        entity.setCompletionTokens(outputTokens);
        entity.setTotalTokens(inputTokens + outputTokens);
        // Platform cumulative reconciliation already includes this request. Never add its receipt twice.
        entity.setCost(platform ? null : providerCost);
        entity.setCostSource(platform ? PlatformUsageAccountant.SOURCE_PLATFORM
                : PlatformUsageAccountant.SOURCE_ESTIMATE);
        if (platform) rememberTurn(entity);
        tokenUsageRepository.save(entity);
        if (platform) scheduleReconcile(entity.getId(), userId);
    }

    /** Explicit platform calls keep their dispatched channel even when the server defaults to BYOK. */
    @Transactional
    public void recordPlatformUsage(Long projectId, Long userId, String model,
                                    dev.langchain4j.model.output.TokenUsage usage, String conversationId) {
        if (usage == null) return;
        recordDecisionUsage(projectId, userId, conversationId, model,
                usage.inputTokenCount() == null ? 0 : usage.inputTokenCount(),
                usage.outputTokenCount() == null ? 0 : usage.outputTokenCount(), null, true);
    }

    /** 当前是否走平台通道。供应商解析失败按 BYOK 处理——记账问题不该拖垮对话。 */
    /** 本次调用走的是平台通道（官方 AI，按余额扣费）——前端据此不给律师看 token 数（Q24）。 */
    public boolean isPlatformChannel() {
        try {
            return chatModelFactory.resolveProvider()
                    == com.checkba.config.AiModelProperties.Provider.AWD_CLOUD;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * BYOK 本地估算单价 × token 数。
     *
     * <p><b>分档</b>：OpenRouter 对部分模型按输入长度分档涨价（本白名单里 4 个模型有分档），
     * 所以单价必须按本轮的 promptTokens 取档——只读首档会在长上下文下系统性低报。
     *
     * <p><b>已知偏差，不是 bug</b>：命中提示缓存的轮次估算值会偏高。多数模型的
     * {@code input_cache_read} 单价约为输入价的 1/10，但 langchain4j 0.36 的 TokenUsage
     * 只回 input/output 两个数，拿不到缓存命中的 token 数，无法把这一档建模进来。
     * 真花的钱以平台对账为准（{@link PlatformUsageAccountant}），这里的值只是本地统计。
     */
    public BigDecimal calculateCost(String modelId, int promptTokens, int completionTokens) {
        AllowedModels model = AllowedModels.fromId(modelId);
        if (model == null) {
            return BigDecimal.ZERO; // Unknown model, 0 cost
        }

        AllowedModels.PriceTier tier = model.priceTierFor(promptTokens);
        BigDecimal inputPrice = BigDecimal.valueOf(tier.inputPricePerM());
        BigDecimal outputPrice = BigDecimal.valueOf(tier.outputPricePerM());
        BigDecimal millions = BigDecimal.valueOf(1_000_000);

        BigDecimal inputCost = BigDecimal.valueOf(promptTokens).multiply(inputPrice).divide(millions, 10, RoundingMode.HALF_UP);
        BigDecimal outputCost = BigDecimal.valueOf(completionTokens).multiply(outputPrice).divide(millions, 10, RoundingMode.HALF_UP);

        return inputCost.add(outputCost);
    }
}
