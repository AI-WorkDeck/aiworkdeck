// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.LangText;
import com.checkba.service.ai.mcp.UserMcpConnectionService;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Dual-mode host service for bid/tender leads ({@code status}, {@code search}, {@code detail}).
 *
 * <p>Routing invariant (zero silent fallback across billing boundaries):
 * <ol>
 *   <li>If the user has an enabled BYO-MCP override ({@code qichacha-tender} or unified {@code qichacha} exposing
 *       {@code search_tenders}), ALWAYS route to {@link ByoMcpBidLeadAdapter}. Errors propagate directly and
 *       NEVER silently fall back to the paid {@link PlatformGatewayBidLeadAdapter}.</li>
 *   <li>Otherwise, route to {@link PlatformGatewayBidLeadAdapter} ONLY when explicitly enabled and available.</li>
 *   <li>Otherwise, report {@code unconfigured} cleanly without leaking secrets or making outbound calls.</li>
 * </ol>
 */
@Service
public class BidLeadService {

    private final ByoMcpBidLeadAdapter byoAdapter;
    private final PlatformGatewayBidLeadAdapter platformAdapter;

    public BidLeadService(ByoMcpBidLeadAdapter byoAdapter, PlatformGatewayBidLeadAdapter platformAdapter) {
        this.byoAdapter = byoAdapter;
        this.platformAdapter = platformAdapter;
    }

    public BidLeadStatus status(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        boolean platformFlag = platformAdapter.isFeatureEnabled();
        Optional<UserMcpConnectionService.Connection> meta = byoAdapter.inspectConfiguredPreset(userId);
        if (byoAdapter.hasOverride(userId)) {
            UserMcpConnectionService.Connection conn = meta.orElse(null);
            List<String> tools = conn == null || conn.tools() == null
                    ? List.of()
                    : conn.tools().stream().map(UserMcpConnectionService.RemoteTool::name).toList();
            boolean ready = byoAdapter.isAvailable(userId);
            String msg = ready
                    ? LangText.of("已连接自配企查查标讯 MCP", "Connected to your Qichacha Tender MCP")
                    : LangText.of("已启用自配企查查标讯 MCP，但未发现 search_tenders 工具，请检查服务地址并重新测试连接",
                    "Qichacha Tender MCP is enabled but search_tenders was not found. Check the endpoint and re-test.");
            String provider = "byo-mcp:" + (conn == null ? ByoMcpBidLeadAdapter.PRESET_ID : conn.id());
            long connRevision = conn == null ? 0L : conn.revision();
            String rev = computeConnectionRevision(byoAdapter.mode(), provider,
                    conn == null ? ByoMcpBidLeadAdapter.PRESET_ID : conn.id(),
                    true, conn != null && conn.tested(), connRevision, conn == null ? "" : conn.url(), tools, platformFlag);
            return new BidLeadStatus(
                    ready,
                    byoAdapter.mode(),
                    provider,
                    conn == null ? ByoMcpBidLeadAdapter.PRESET_ID : conn.id(),
                    conn != null && conn.configured(),
                    true,
                    conn != null && conn.tested(),
                    platformFlag,
                    tools,
                    msg,
                    rev);
        }
        if (platformAdapter.isAvailable(userId)) {
            List<String> pTools = List.of(ByoMcpBidLeadAdapter.SEARCH_TOOL, ByoMcpBidLeadAdapter.DETAIL_TOOL);
            long connRevision = meta.map(UserMcpConnectionService.Connection::revision).orElse(0L);
            String rev = computeConnectionRevision(platformAdapter.mode(), platformAdapter.providerId(),
                    ByoMcpBidLeadAdapter.PRESET_ID, true, true, connRevision, "", pTools, platformFlag);
            return new BidLeadStatus(
                    true,
                    platformAdapter.mode(),
                    platformAdapter.providerId(),
                    ByoMcpBidLeadAdapter.PRESET_ID,
                    meta.map(UserMcpConnectionService.Connection::configured).orElse(false),
                    false,
                    meta.map(UserMcpConnectionService.Connection::tested).orElse(false),
                    platformFlag,
                    pTools,
                    LangText.of("当前使用平台标讯通道", "Using platform bid-lead gateway"),
                    rev);
        }
        boolean configured = meta.map(UserMcpConnectionService.Connection::configured).orElse(false);
        boolean tested = meta.map(UserMcpConnectionService.Connection::tested).orElse(false);
        List<String> tools = meta.map(c -> c.tools() == null ? List.<String>of()
                : c.tools().stream().map(UserMcpConnectionService.RemoteTool::name).toList()).orElse(List.of());
        String msg = configured
                ? LangText.of("已保存企查查标讯配置，请在设置 → MCP 连接中测试并启用。",
                "Qichacha Tender MCP is saved; test and enable it in Settings -> MCP Connections.")
                : LangText.of("尚未连接标讯数据源，请在设置 → MCP 连接中配置「企查查标讯」。",
                "No bid-lead data source is connected. Configure 'Qichacha Tender' in Settings -> MCP Connections.");
        long connRevision = meta.map(UserMcpConnectionService.Connection::revision).orElse(0L);
        String rev = computeConnectionRevision("unconfigured", "", ByoMcpBidLeadAdapter.PRESET_ID,
                false, tested, connRevision, meta.map(UserMcpConnectionService.Connection::url).orElse(""), tools, platformFlag);
        return new BidLeadStatus(
                false,
                "unconfigured",
                "",
                ByoMcpBidLeadAdapter.PRESET_ID,
                configured,
                false,
                tested,
                platformFlag,
                tools,
                msg,
                rev);
    }

    /** Deterministic non-secret fingerprint of active connection metadata + monotonic revision for cache invalidation. */
    private static String computeConnectionRevision(
            String mode, String provider, String presetId, boolean enabled, boolean tested,
            long connectionRevision, String endpointUrl, List<String> tools, boolean platformFlag) {
        String sortedTools = tools == null ? "" : tools.stream().sorted().reduce((a, b) -> a + "," + b).orElse("");
        String material = String.join("|",
                mode == null ? "" : mode,
                provider == null ? "" : provider,
                presetId == null ? "" : presetId,
                String.valueOf(enabled),
                String.valueOf(tested),
                String.valueOf(connectionRevision),
                endpointUrl == null ? "" : endpointUrl,
                sortedTools,
                String.valueOf(platformFlag));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(material.hashCode());
        }
    }

    public BidLeadSearchResult search(Long userId, BidLeadSearchQuery query) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        // Strict override priority: if user enabled BYO-MCP, NEVER silently fall back to paid platform gateway.
        if (byoAdapter.hasOverride(userId)) {
            return byoAdapter.search(userId, query);
        }
        if (platformAdapter.isAvailable(userId)) {
            return platformAdapter.search(userId, query);
        }
        throw unconfiguredError();
    }

    public LeadRecord detail(Long userId, String leadId) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        if (leadId == null || leadId.isBlank()) {
            throw new IllegalArgumentException(LangText.of("缺少标讯 ID（leadId）", "leadId is required"));
        }
        if (byoAdapter.hasOverride(userId)) {
            return byoAdapter.detail(userId, leadId);
        }
        if (platformAdapter.isAvailable(userId)) {
            return platformAdapter.detail(userId, leadId);
        }
        throw unconfiguredError();
    }

    /** Parse loosely-typed map arguments (from REST or HostServiceRegistry) into a bounded {@link BidLeadSearchQuery}. */
    public static BidLeadSearchQuery queryFromMap(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return new BidLeadSearchQuery(List.of(), List.of(), null, null, List.of(), List.of(), List.of(), List.of(), null, null, null, null);
        }
        return new BidLeadSearchQuery(
                stringList(args.get("keywords"), args.get("keyword"), args.get("query"), 10),
                stringList(args.get("regions"), args.get("region"), null, 20),
                stringArg(args.get("beginDate")),
                stringArg(args.get("endDate")),
                stringList(args.get("infoTypes"), args.get("infoType"), null, 10),
                stringList(args.get("procurementMethods"), args.get("procurementMethod"), null, 10),
                stringList(args.get("procurementTypes"), args.get("procurementType"), null, 10),
                stringList(args.get("industries"), args.get("industry"), args.get("TenderIndustries"), 20),
                doubleArg(args.get("budgetMin")),
                doubleArg(args.get("budgetMax")),
                stringArg(args.get("cursor")),
                intArg(args.get("limit"))
        );
    }

    private static List<String> stringList(Object primary, Object alt1, Object alt2, int maxItems) {
        Object chosen = primary != null ? primary : (alt1 != null ? alt1 : alt2);
        if (chosen == null) return List.of();
        List<String> out = new ArrayList<>();
        if (chosen instanceof String s) {
            for (String part : s.split("[,，、]+")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                    if (out.size() >= maxItems) break;
                }
            }
        } else if (chosen instanceof Iterable<?> it) {
            for (Object item : it) {
                if (item == null) continue;
                String trimmed = item.toString().trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                    if (out.size() >= maxItems) break;
                }
            }
        }
        return List.copyOf(out);
    }

    private static String stringArg(Object value) {
        if (value == null) return null;
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Double doubleArg(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) && d >= 0 ? d : null;
        }
        String s = value.toString().trim();
        if (s.isEmpty()) return null;
        try {
            double d = Double.parseDouble(s);
            return Double.isFinite(d) && d >= 0 ? d : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Integer intArg(Object value) {
        if (value == null) return null;
        if (value instanceof Number n) {
            int i = n.intValue();
            return i > 0 ? i : null;
        }
        String s = value.toString().trim();
        if (s.isEmpty()) return null;
        try {
            int i = Integer.parseInt(s);
            return i > 0 ? i : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static IllegalStateException unconfiguredError() {
        return new IllegalStateException(LangText.of(
                "尚未连接标讯数据源，请先在设置 → MCP 连接中配置并启用「企查查标讯」。",
                "No bid-lead data source is connected. Configure and enable 'Qichacha Tender' in Settings -> MCP Connections."));
    }
}
