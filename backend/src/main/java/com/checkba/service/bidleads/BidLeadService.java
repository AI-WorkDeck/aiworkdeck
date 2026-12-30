// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.LangText;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Host service for bid/tender leads ({@code status}, {@code search}, {@code detail}).
 *
 * <p>Per Item 775 decision, v1 routes exclusively through the official website platform channel
 * ({@link PlatformGatewayBidLeadAdapter}) with zero BYO-MCP configuration friction.
 */
@Service
public class BidLeadService {

    private final PlatformGatewayBidLeadAdapter platformAdapter;

    public BidLeadService(PlatformGatewayBidLeadAdapter platformAdapter) {
        this.platformAdapter = platformAdapter;
    }

    public BidLeadStatus status(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        boolean enabled = platformAdapter.isFeatureEnabled();
        boolean permitted = platformAdapter.isGatewayPermitted();
        boolean signedIn = platformAdapter.isSignedIn();
        PlatformGatewayBidLeadAdapter.Prices prices = platformAdapter.prices(permitted && signedIn);

        if (permitted && signedIn) {
            String rev = platformAdapter.connectionRevision(userId, platformAdapter.mode(), true);
            return new BidLeadStatus(
                    true,
                    platformAdapter.mode(),
                    platformAdapter.providerId(),
                    true,
                    enabled,
                    prices.search(),
                    LangText.of("标讯服务已就绪", "Bid leads are ready"),
                    rev,
                    prices.detail());
        }
        if (permitted) {
            String rev = platformAdapter.connectionRevision(userId, "not_signed_in", false);
            return new BidLeadStatus(
                    false,
                    "not_signed_in",
                    "",
                    false,
                    enabled,
                    prices.search(),
                    LangText.branded("连接 [[brand]] 账号后，即可检索全国最新法律服务标讯。",
                            "Connect your [[brand]] account to search the latest legal service tenders."),
                    rev,
                    prices.detail());
        }
        String rev = platformAdapter.connectionRevision(userId, "unavailable", false);
        return new BidLeadStatus(
                false,
                "unavailable",
                "",
                signedIn,
                enabled,
                "",
                LangText.of("标讯服务当前暂未开放，请稍后再试。",
                        "Bid-lead search is not available yet. Please try again later."),
                rev,
                "");
    }

    /** Which account the price on the caller's screen belonged to; paid calls run inside a scope of that account only. */
    public String payerSeen(Long userId, String revisionShown) {
        return platformAdapter.payerSeen(userId, revisionShown);
    }

    /** {@code priceShown}: the price text the user has on screen; without it the paid call is refused. */
    public BidLeadSearchResult search(Long userId, BidLeadSearchQuery query, String priceShown) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        return platformAdapter.search(userId, query, priceShown);
    }

    public LeadRecord detail(Long userId, String leadId, String priceShown) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        if (leadId == null || leadId.isBlank()) {
            throw new IllegalArgumentException(LangText.of("缺少标讯编号", "leadId is required"));
        }
        return platformAdapter.detail(userId, leadId, priceShown);
    }

    /**
     * Parse loosely-typed map arguments (from REST or HostServiceRegistry) into a live-schema-aligned
     * {@link BidLeadSearchQuery}. Intentionally ignores unsupported {@code cursor}, {@code limit}, and {@code userRequest}.
     */
    public static BidLeadSearchQuery queryFromMap(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return new BidLeadSearchQuery(
                    List.of(), List.of(), null, null, List.of(), List.of(),
                    List.of(), List.of(), List.of(), null, null, null, null, null);
        }
        List<String> regions = stringList(args.get("regions"), args.get("region"), null, 20).stream()
                .map(PlatformGatewayBidLeadAdapter::normalizeRegionForQuery)
                .filter(s -> s.length() >= 2)
                .toList();
        return new BidLeadSearchQuery(
                stringList(args.get("keywords"), args.get("keyword"), args.get("query"), 10),
                regions,
                stringArg(args.get("beginDate")),
                stringArg(args.get("endDate")),
                stringList(args.get("infoTypes"), args.get("infoType"), null, 10),
                stringList(args.get("bidStatuses"), args.get("bidStatus"), null, 10),
                stringList(args.get("procurementMethods"), args.get("procurementMethod"), null, 10),
                stringList(args.get("procurementTypes"), args.get("procurementType"), null, 10),
                stringList(args.get("industries"), args.get("industry"), args.get("TenderIndustries"), 24),
                doubleArg(args.get("budgetMin")),
                doubleArg(args.get("budgetMax")),
                doubleArg(args.get("winningAmountMin")),
                doubleArg(args.get("winningAmountMax")),
                boolArg(args.get("smartSort"))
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

    private static Boolean boolArg(Object value) {
        if (value == null) return null;
        if (value instanceof Boolean b) return b;
        String s = value.toString().trim().toLowerCase();
        if ("true".equals(s)) return Boolean.TRUE;
        if ("false".equals(s)) return Boolean.FALSE;
        return null;
    }
}
