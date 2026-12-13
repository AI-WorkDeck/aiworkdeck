// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenRouter 供应商路由偏好（dev-board#1061）。配置前缀：ai.provider-routing
 *
 * <p>请求体带 {@code "provider":{"sort":...,"quantizations":[...],"allow_fallbacks":...}}。
 * <b>适用范围与 {@code ai.reasoning.models} 相同</b>（只对名单里的思考型模型注入），不对全部模型注入：
 * {@code quantizations} 是硬过滤，单供应商模型（qwen 只有 Alibaba、seed 只有 Seed）一旦上游改了量化标注
 * 就会整条 404；而 OpenRouter 文档写明手动路由偏好会影响提示缓存的供应商粘滞。这两件事对
 * 名单外的模型都是纯风险、没有收益。
 *
 * <p>类里的默认值是「关」：未绑定配置的实例（手工 new 的测试）行为与改动前一致，开关在 yml。
 */
@Component
@ConfigurationProperties(prefix = "ai.provider-routing")
public class AiProviderRoutingProperties {

    private boolean enabled = false;

    /** latency / throughput / price。 */
    private String sort = "latency";

    /** 允许的量化档；空 = 不限制。OpenRouter 枚举：int4 int8 fp4 mxfp4 nvfp4 fp6 fp8 mxfp8 fp16 bf16 fp32 unknown。 */
    private List<String> quantizations = new ArrayList<>();

    /** 首选供应商失败时是否允许 OpenRouter 自己换家。 */
    private boolean allowFallbacks = true;

    /**
     * 只发零留存（ZDR）端点的模型（dev-board#2233 讨论）：列在这里的模型请求体带 {@code provider.zdr=true}，
     * OpenRouter 只把请求路由到不留存提示的端点。<b>与 {@link #enabled}、思考型名单都无关</b>，逐模型生效。
     * 默认空 = 关，请求体与改动前逐字一致。只列确认有 ZDR 端点的模型：没有 ZDR 端点的模型会直接无路可走、整条报错。
     */
    private List<String> zdrModels = new ArrayList<>();

    /**
     * 优先、不保证（GM 2026-12-11）：模型 → 先试的供应商（{@code provider.order}），首选不可用时照常换家，
     * <b>不带</b> zdr / data_collection 硬过滤。用于零留存只在单一供应商处不加价的模型（kimi-k3 / kimi-k3.1-pro
     * 只有 Wafer）：平时落零留存端点，Wafer 挂了也不会无路可走或改走贵的。对用户不得宣称这些模型零留存。
     * yml 的键含 {@code /}，要写成 {@code "[moonshotai/kimi-k3]"}。
     */
    private Map<String, List<String>> preferredProviders = new LinkedHashMap<>();

    /**
     * dev-board#2280: helper model for helper calls (sub-agents, titles, summaries, memory, tagging and the
     * other aux-model calls) made on behalf of a model on {@link #zdrModels}. Must itself be on {@link #zdrModels}
     * so it carries {@code provider.zdr=true}; the startup check rejects anything else.
     */
    private String zdrHelperModel;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getSort() { return sort; }
    public void setSort(String sort) { this.sort = sort; }
    public List<String> getQuantizations() { return quantizations; }
    public void setQuantizations(List<String> quantizations) { this.quantizations = quantizations; }
    public boolean isAllowFallbacks() { return allowFallbacks; }
    public void setAllowFallbacks(boolean allowFallbacks) { this.allowFallbacks = allowFallbacks; }
    public List<String> getZdrModels() { return zdrModels; }
    public void setZdrModels(List<String> zdrModels) { this.zdrModels = zdrModels; }
    public String getZdrHelperModel() { return zdrHelperModel; }
    public void setZdrHelperModel(String zdrHelperModel) { this.zdrHelperModel = zdrHelperModel; }
    public Map<String, List<String>> getPreferredProviders() { return preferredProviders; }
    public void setPreferredProviders(Map<String, List<String>> preferredProviders) { this.preferredProviders = preferredProviders; }

    /** 该模型是否只走零留存端点。 */
    public boolean zdr(String modelId) {
        return modelId != null && zdrModels != null && zdrModels.stream()
                .anyMatch(m -> m != null && m.trim().equalsIgnoreCase(modelId.trim()));
    }

    /** 该模型先试的供应商；没配返回空表。 */
    public List<String> preferredProviders(String modelId) {
        if (modelId == null || preferredProviders == null) return List.of();
        return preferredProviders.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getKey().trim().equalsIgnoreCase(modelId.trim()))
                .map(e -> e.getValue() == null ? List.<String>of() : List.copyOf(e.getValue()))
                .findFirst().orElse(List.of());
    }
}
