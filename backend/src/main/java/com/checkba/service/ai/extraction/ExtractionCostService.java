// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.model.entity.ExtractionRunUsage;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.ExtractionRunUsageRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.IntlPlatformPrices;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.PlatformModelCatalog;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.util.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 抽取运行的费用（dev-board#2506）：开跑前按 token 估算，跑完后汇总这次运行记下的 token_usage 行。
 *
 * <p>口径同「账户与余额」：平台通道按官网给的折算（汇率 × 加价）换成钱包币种，金额是最小单位（分），可带小数；
 * 平台的实扣金额由 PlatformUsageAccountant 异步对账，补齐前 settled=false，界面显示「约 X（结算中）」。
 * 平台通道不给律师看 token 数（Q24）。BYOK 是本机按单价表估算，币种美元。
 * 用户自己的 AI 账户（{@code own}）不报金额：费用由那一家收，我们不知道他的价（dev-board#2863）。
 */
@Service
public class ExtractionCostService {

    private static final Logger log = LoggerFactory.getLogger(ExtractionCostService.class);

    /** 每次窗口调用的固定开销（系统提示 + 问题）与每列的输出估计（token）。 */
    static final int PROMPT_OVERHEAD_TOKENS = 1_400;
    static final int PER_COLUMN_PROMPT_TOKENS = 120;
    static final int PER_COLUMN_OUTPUT_TOKENS = 160;

    private final TokenUsageService tokenUsageService;
    private final TokenUsageRepository tokenUsageRepository;
    private final ExtractionRunUsageRepository runUsageRepository;
    private PlatformModelCatalog catalog;
    private ModelPriceDisplayService priceDisplay;
    private com.checkba.service.ai.own.OwnAiRouting ownAi;

    public ExtractionCostService(TokenUsageService tokenUsageService, TokenUsageRepository tokenUsageRepository,
                                 ExtractionRunUsageRepository runUsageRepository) {
        this.tokenUsageService = tokenUsageService;
        this.tokenUsageRepository = tokenUsageRepository;
        this.runUsageRepository = runUsageRepository;
    }

    @Autowired(required = false)
    public void setCatalog(PlatformModelCatalog catalog) {
        this.catalog = catalog;
    }

    @Autowired(required = false)
    public void setPriceDisplay(ModelPriceDisplayService priceDisplay) {
        this.priceDisplay = priceDisplay;
    }

    @Autowired(required = false)
    public void setOwnAi(com.checkba.service.ai.own.OwnAiRouting ownAi) {
        this.ownAi = ownAi;
    }

    /** 走用户自己的 AI 账户：没有金额可报。 */
    public static final String OWN = "own";

    static boolean isOwn(Rate rate) {
        return rate != null && OWN.equals(rate.channel());
    }

    /** 折算口径：币种与「美元 → 钱包币种」系数。 */
    public record Rate(String channel, String currency, double factor) {}

    public Rate rate() {
        boolean platform = tokenUsageService != null && tokenUsageService.isPlatformChannel();
        if (!platform) return new Rate(ownAi != null && ownAi.active() ? OWN : "byok", "USD", 1.0);
        try {
            ModelPriceDisplayService.ChargedRate r = priceDisplay == null ? null : priceDisplay.currentRate();
            if (r != null && r.currency() != null && r.factor() > 0) return new Rate("platform", r.currency(), r.factor());
        } catch (Exception ignored) {
            // 拿不到折算口径就按美元标价
        }
        return new Rate("platform", "USD", 1.0);
    }

    /**
     * 单价（美元 / 百万 token；国内平台不走这里，见 {@link #domesticEstimateCents}）：平台通道用模型列表上显示的同一组数（没有批准主机的模型即公开标价，dev-board#2835），
     * 否则用内置白名单。拿不到返回 null。
     */
    double[] pricePerMillion(String modelId, int promptTokens) {
        // 平台目录的价只对平台通道成立；自备 Key 走的主机不同，按内置白名单
        boolean platform = catalog != null && modelId != null && tokenUsageService != null && tokenUsageService.isPlatformChannel();
        try {
            if (platform) {
                PlatformModelCatalog.Model m = catalog.model(modelId);
                if (m != null && (m.inputPricePerMillion() > 0 || m.outputPricePerMillion() > 0)) {
                    return new double[]{m.inputPricePerMillion(), m.outputPricePerMillion()};
                }
            }
        } catch (Exception ignored) {
            // 目录不可达：退回内置价
        }
        if (platform && catalog.international()) {
            AllowedModels.PriceTier approved = IntlPlatformPrices.tier(modelId, promptTokens);
            if (approved != null) return new double[]{approved.inputPricePerM(), approved.outputPricePerM()};
        }
        AllowedModels am = AllowedModels.fromId(modelId);
        if (am == null) return null;
        AllowedModels.PriceTier t = am.priceTierFor(promptTokens);
        return new double[]{t.inputPricePerM(), t.outputPricePerM()};
    }

    /**
     * 预估金额（钱包币种的分）；单价未知或走自己的 AI 账户时为 null（界面要说「无法估算」，不能当作 0 或很便宜）。
     * 国内平台的目录价本来就是人民币，只乘加价、不再乘汇率（dev-board#2837）；{@link #settledCents} 汇总的
     * token_usage.cost 是美元，那边照旧乘全系数。
     */
    public BigDecimal estimateCents(String modelId, long tokensIn, long tokensOut, int typicalPromptTokens, Rate rate) {
        if (isOwn(rate)) return null;
        if (domesticPlatform()) return domesticEstimateCents(modelId, tokensIn, tokensOut, rate);
        double[] p = pricePerMillion(modelId, typicalPromptTokens);
        if (p == null) return null;
        double usd = tokensIn / 1e6 * p[0] + tokensOut / 1e6 * p[1];
        return BigDecimal.valueOf(usd * 100 * rate.factor()).setScale(4, RoundingMode.HALF_UP);
    }

    /** 走国内平台通道：价格只认平台目录（人民币），见 {@link #estimateCents}。 */
    public boolean domesticPlatform() {
        return catalog != null && tokenUsageService != null && tokenUsageService.isPlatformChannel() && !catalog.international();
    }

    /** 国内平台：只认目录里这个模型的价。目录读不到、没有它、或币种对不上都返回 null，不退回内置美元价。 */
    private BigDecimal domesticEstimateCents(String modelId, long tokensIn, long tokensOut, Rate rate) {
        try {
            PlatformModelCatalog.Catalog c = catalog.current();
            for (PlatformModelCatalog.Model m : c.models()) {
                if (!m.id().equals(modelId)) continue;
                if (!(m.inputPricePerMillion() > 0 || m.outputPricePerMillion() > 0)
                        || !c.currency().equals(rate.currency())) return null;
                double cny = tokensIn / 1e6 * m.inputPricePerMillion() + tokensOut / 1e6 * m.outputPricePerMillion();
                return BigDecimal.valueOf(cny * 100 * c.marginMultiplier()).setScale(4, RoundingMode.HALF_UP);
            }
        } catch (Exception e) {
            log.warn("cost estimate: the platform catalogue is unavailable: {}", LogSafe.why(e));
        }
        return null;
    }

    /** 运行结束这么久之后，不再等还没对上账的行（平台对账按累计差分摊，并发调用的部分行永远不会有单独的 cost）。 */
    static final java.time.Duration SETTLE_AFTER = java.time.Duration.ofMinutes(30);

    /**
     * 已结算金额（分）：这次运行挂着的 token_usage 行的 cost 之和。全部行都有 cost，或运行结束已超过
     * {@link #SETTLE_AFTER}（且至少一行有 cost）时返回总额；否则 null（结算中）。
     *
     * <p>口径同 PlatformUsageAccountant：平台按 key 的累计消费差分记账，同一把 key 上并发的调用之间归属可能串位，
     * 所以单次运行的结算额是近似值；总额在全部记录上是精确的。
     */
    public BigDecimal settledCents(String runId, Rate rate, java.time.LocalDateTime finishedAt) {
        List<ExtractionRunUsage> links = runUsageRepository.findByRunId(runId);
        if (links.isEmpty()) return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        if (isOwn(rate)) return null;   // 用量行里的 cost 不是那一家收的钱，不拿它当结算
        List<Long> ids = new ArrayList<>();
        for (ExtractionRunUsage u : links) ids.add(u.getTokenUsageId());
        BigDecimal usd = BigDecimal.ZERO;
        int priced = 0;
        for (TokenUsage t : tokenUsageRepository.findAllById(ids)) {
            if (t.getCost() == null) continue;
            usd = usd.add(t.getCost());
            priced++;
        }
        boolean old = finishedAt != null && finishedAt.plus(SETTLE_AFTER).isBefore(java.time.LocalDateTime.now());
        if (priced < ids.size() && !(old && priced > 0)) return null;
        return usd.multiply(BigDecimal.valueOf(100 * rate.factor())).setScale(4, RoundingMode.HALF_UP);
    }
}
