// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.LangText;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Phase 1 BYO-MCP adapter: calls the user's connected Qichacha Tender MCP server via
 * {@link UserMcpConnectionService}. Credentials stay encrypted inside {@code PluginCredentialStore};
 * plugins and callers never see tokens. Works in global (project-less) plugin views.
 */
@Component
public class ByoMcpBidLeadAdapter implements BidLeadAdapter {

    public static final String PRESET_ID = "qichacha-tender";
    public static final String UNIFIED_FALLBACK_PRESET_ID = "qichacha";
    public static final String SEARCH_TOOL = "search_tenders";
    public static final String DETAIL_TOOL = "get_tender_detail";

    private final UserMcpConnectionService userMcp;

    public ByoMcpBidLeadAdapter(UserMcpConnectionService userMcp) {
        this.userMcp = userMcp;
    }

    @Override
    public String mode() {
        return "byo-mcp";
    }

    @Override
    public String providerId() {
        return "byo-mcp:" + PRESET_ID;
    }

    /**
     * Returns true when the user explicitly enabled a BYO tender MCP override
     * ({@code qichacha-tender}, or a unified {@code qichacha} connection that exposes {@code search_tenders}).
     * When true, {@link BidLeadService} MUST stay on BYO-MCP and never silently fall back to a paid gateway.
     */
    public boolean hasOverride(Long userId) {
        if (userId == null) return false;
        if (userMcp.hasOverride(userId, PRESET_ID)) return true;
        Optional<UserMcpConnectionService.Connection> unified = userMcp.findEnabledConnection(userId, UNIFIED_FALLBACK_PRESET_ID);
        return unified.isPresent() && findTool(unified.get(), SEARCH_TOOL).isPresent();
    }

    @Override
    public boolean isAvailable(Long userId) {
        return resolveActiveConnection(userId)
                .map(c -> c.enabled() && c.tested() && findTool(c, SEARCH_TOOL).isPresent())
                .orElse(false);
    }

    public Optional<UserMcpConnectionService.Connection> resolveActiveConnection(Long userId) {
        if (userId == null) return Optional.empty();
        Optional<UserMcpConnectionService.Connection> dedicated = userMcp.findEnabledConnection(userId, PRESET_ID);
        if (dedicated.isPresent()) return dedicated;
        Optional<UserMcpConnectionService.Connection> unified = userMcp.findEnabledConnection(userId, UNIFIED_FALLBACK_PRESET_ID);
        if (unified.isPresent() && findTool(unified.get(), SEARCH_TOOL).isPresent()) return unified;
        return Optional.empty();
    }

    public Optional<UserMcpConnectionService.Connection> inspectConfiguredPreset(Long userId) {
        if (userId == null) return Optional.empty();
        Optional<UserMcpConnectionService.Connection> active = resolveActiveConnection(userId);
        if (active.isPresent()) return active;
        return userMcp.findConnectionMetadata(userId, PRESET_ID);
    }

    @Override
    public BidLeadSearchResult search(Long userId, BidLeadSearchQuery query) {
        UserMcpConnectionService.Connection conn = resolveActiveConnection(userId).orElseThrow(() ->
                new IllegalStateException(LangText.of(
                        "尚未启用企查查标讯 MCP 连接，请先在设置 → MCP 连接中配置并启用「企查查标讯」。",
                        "Qichacha Tender MCP is not enabled. Configure and enable 'Qichacha Tender' in Settings -> MCP Connections.")));
        UserMcpConnectionService.RemoteTool tool = findTool(conn, SEARCH_TOOL).orElseThrow(() ->
                new IllegalStateException(LangText.of(
                        "当前自配企查查标讯 MCP 未提供 search_tenders 工具，请检查服务地址与工具清单。未改用官方收费通道。",
                        "The configured Qichacha Tender MCP does not expose search_tenders. Check its endpoint and tools. The paid official channel was not used.")));
        Map<String, Object> args = buildSearchArguments(query, tool.inputSchema());
        String raw = userMcp.callPresetForUser(userId, conn.id(), tool.name(), args);
        return BidLeadNormalizer.normalizeSearch(raw, "byo-mcp:" + conn.id());
    }

    @Override
    public LeadRecord detail(Long userId, String leadId) {
        if (leadId == null || leadId.isBlank()) {
            throw new IllegalArgumentException(LangText.of("缺少标讯 ID（leadId）", "leadId is required"));
        }
        UserMcpConnectionService.Connection conn = resolveActiveConnection(userId).orElseThrow(() ->
                new IllegalStateException(LangText.of(
                        "尚未启用企查查标讯 MCP 连接，请先在设置 → MCP 连接中配置并启用「企查查标讯」。",
                        "Qichacha Tender MCP is not enabled. Configure and enable 'Qichacha Tender' in Settings -> MCP Connections.")));
        UserMcpConnectionService.RemoteTool tool = findTool(conn, DETAIL_TOOL).orElseThrow(() ->
                new IllegalStateException(LangText.of(
                        "当前自配企查查标讯 MCP 未提供 get_tender_detail 工具，请检查服务地址与工具清单。未改用官方收费通道。",
                        "The configured Qichacha Tender MCP does not expose get_tender_detail. Check its endpoint and tools. The paid official channel was not used.")));
        Map<String, Object> args = buildDetailArguments(leadId.trim(), tool.inputSchema());
        String raw = userMcp.callPresetForUser(userId, conn.id(), tool.name(), args);
        return BidLeadNormalizer.normalizeDetail(raw, leadId.trim(), "byo-mcp:" + conn.id());
    }

    static Optional<UserMcpConnectionService.RemoteTool> findTool(UserMcpConnectionService.Connection c, String toolName) {
        if (c == null || c.tools() == null) return Optional.empty();
        List<UserMcpConnectionService.RemoteTool> matches = c.tools().stream()
                .filter(t -> toolName.equals(t.name()) || t.name().endsWith("." + toolName) || t.name().endsWith("__" + toolName))
                .toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    /**
     * Schema-aware argument mapper: adapts to the live {@code tools/list} schema discovered from the user's MCP
     * connection so minor casing/alias drift (e.g. {@code TenderIndustries} vs {@code industries}, or array vs string
     * {@code keywords}) does not fail strict schema validation.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> buildSearchArguments(BidLeadSearchQuery q, Map<String, Object> inputSchema) {
        Map<String, Object> props = inputSchema != null && inputSchema.get("properties") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        boolean strictAdditional = inputSchema != null && Boolean.FALSE.equals(inputSchema.get("additionalProperties"));

        Map<String, Object> args = new LinkedHashMap<>();
        if (q == null) return args;

        if (!q.keywords().isEmpty()) {
            putMatchedListOrString(args, props, strictAdditional, q.keywords(), "keywords", "keyword", "searchKey", "query");
        }
        if (!q.regions().isEmpty()) {
            putMatchedListOrString(args, props, strictAdditional, q.regions(), "regions", "region", "areas", "provinces");
        }
        if (nonBlank(q.beginDate())) {
            putMatchedScalar(args, props, strictAdditional, q.beginDate().trim(), "beginDate", "startDate", "publishDateStart");
        }
        if (nonBlank(q.endDate())) {
            putMatchedScalar(args, props, strictAdditional, q.endDate().trim(), "endDate", "publishDateEnd");
        }
        if (!q.infoTypes().isEmpty()) {
            putMatchedListOrString(args, props, strictAdditional, q.infoTypes(), "infoTypes", "infoType", "announcementTypes");
        }
        if (!q.procurementMethods().isEmpty()) {
            putMatchedListOrString(args, props, strictAdditional, q.procurementMethods(), "procurementMethods", "procurementMethod");
        }
        if (!q.procurementTypes().isEmpty()) {
            putMatchedListOrString(args, props, strictAdditional, q.procurementTypes(), "procurementTypes", "procurementType");
        }
        if (!q.industries().isEmpty()) {
            putMatchedListOrString(args, props, strictAdditional, q.industries(), "TenderIndustries", "tenderIndustries", "industries", "industry");
        }
        if (q.budgetMin() != null) {
            putMatchedScalar(args, props, strictAdditional, q.budgetMin(), "budgetMin", "minBudget");
        }
        if (q.budgetMax() != null) {
            putMatchedScalar(args, props, strictAdditional, q.budgetMax(), "budgetMax", "maxBudget");
        }
        if (nonBlank(q.cursor())) {
            putMatchedScalar(args, props, strictAdditional, q.cursor().trim(), "cursor", "nextCursor");
        }
        if (q.limit() != null && q.limit() > 0) {
            putMatchedScalar(args, props, strictAdditional, Math.min(q.limit(), 100), "limit", "pageSize", "size");
        }
        return args;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> buildDetailArguments(String leadId, Map<String, Object> inputSchema) {
        Map<String, Object> props = inputSchema != null && inputSchema.get("properties") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        for (String key : List.of("id", "tenderId", "leadId", "noticeId")) {
            if (props.containsKey(key)) {
                return Map.of(key, leadId);
            }
        }
        return Map.of("id", leadId);
    }

    private static void putMatchedListOrString(Map<String, Object> out, Map<String, Object> props, boolean strict,
                                               List<String> values, String... candidates) {
        String chosen = matchKey(props, strict, candidates);
        if (chosen == null) return;
        Object propDef = props.get(chosen);
        if (propDef instanceof Map<?, ?> def && "string".equals(def.get("type"))) {
            out.put(chosen, String.join(" ", values));
        } else {
            out.put(chosen, values);
        }
    }

    private static void putMatchedScalar(Map<String, Object> out, Map<String, Object> props, boolean strict,
                                         Object value, String... candidates) {
        String chosen = matchKey(props, strict, candidates);
        if (chosen != null) out.put(chosen, value);
    }

    private static String matchKey(Map<String, Object> props, boolean strict, String... candidates) {
        for (String key : candidates) {
            if (props.containsKey(key)) return key;
        }
        if (strict && !props.isEmpty()) return null;
        return candidates[0];
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
