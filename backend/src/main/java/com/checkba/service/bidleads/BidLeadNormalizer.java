// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure deterministic normalizer converting Qichacha Tender MCP (structured JSON or raw prose/Markdown)
 * and future gateway payloads into the canonical 15-field {@link LeadRecord} contract.
 */
public final class BidLeadNormalizer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_SUMMARY_CHARS = 320;
    private static final int MAX_FULL_TEXT_CHARS = 120_000;
    private static final int MAX_LEADS = 200;

    private BidLeadNormalizer() {}

    public static BidLeadSearchResult normalizeSearch(String rawPayload, String sourceProvider) {
        String raw = rawPayload == null ? "" : rawPayload.trim();
        String provider = safeProvider(sourceProvider);
        if (raw.isEmpty()) {
            return new BidLeadSearchResult(List.of(), 0, null, "", provider, false);
        }

        JsonNode root = tryParseJson(raw);
        if (root != null) {
            JsonNode envelope = unwrapEnvelope(root);
            JsonNode listNode = findListNode(envelope);
            if (listNode != null && listNode.isArray()) {
                List<LeadRecord> leads = new ArrayList<>();
                int count = 0;
                for (JsonNode item : listNode) {
                    if (count >= MAX_LEADS) break;
                    if (item != null && item.isObject()) {
                        leads.add(normalizeItem(item, null, provider));
                        count++;
                    }
                }
                Integer total = extractTotal(envelope, leads.size());
                String nextCursor = firstNonBlank(envelope, "nextCursor", "next_cursor", "cursor", "下一页游标");
                if (nextCursor.isEmpty() && envelope.has("查询摘要")) {
                    nextCursor = firstNonBlank(envelope.get("查询摘要"), "nextCursor", "next_cursor", "cursor", "下一页游标");
                }
                String summary = extractQuerySummary(envelope);
                return new BidLeadSearchResult(leads, total, nextCursor.isEmpty() ? null : nextCursor, summary, provider, false);
            }
            if (envelope != null && envelope.isObject() && looksLikeLeadObject(envelope)) {
                LeadRecord one = normalizeItem(envelope, null, provider);
                return new BidLeadSearchResult(List.of(one), 1, null, one.summary(), provider, false);
            }
        }

        // Raw text / Markdown fallback: preserve content so downstream extraction never silently drops leads.
        String fullText = truncate(raw, MAX_FULL_TEXT_CHARS);
        String summary = truncate(collapseWhitespace(raw), MAX_SUMMARY_CHARS);
        String fallbackTitle = extractFirstHeadingOrLine(raw);
        LeadRecord fallback = new LeadRecord(
                "raw-" + shortHash(raw),
                fallbackTitle.isEmpty() ? "Raw Tender Search Output" : fallbackTitle,
                "", "", "", "", "", "", "", "",
                summary,
                fullText,
                "",
                List.of(),
                provider
        );
        return new BidLeadSearchResult(List.of(fallback), 1, null, summary, provider, true);
    }

    public static LeadRecord normalizeDetail(String rawPayload, String requestedLeadId, String sourceProvider) {
        String raw = rawPayload == null ? "" : rawPayload.trim();
        String provider = safeProvider(sourceProvider);
        String fallbackId = requestedLeadId == null ? "" : requestedLeadId.trim();
        if (raw.isEmpty()) {
            return new LeadRecord(fallbackId, "", "", "", "", "", "", "", "", "", "", "", "", List.of(), provider);
        }

        JsonNode root = tryParseJson(raw);
        if (root != null) {
            JsonNode envelope = unwrapEnvelope(root);
            JsonNode detailNode = findDetailNode(envelope);
            if (detailNode != null && detailNode.isObject()) {
                LeadRecord normalized = normalizeItem(detailNode, fallbackId, provider);
                // If structured detail didn't contain an explicit body field, keep formatted JSON/text in fullText
                // only when fullText is empty so downstream extraction still has full announcement context.
                if (normalized.fullText().isEmpty()) {
                    String synthesized = truncate(raw, MAX_FULL_TEXT_CHARS);
                    String summary = normalized.summary().isEmpty()
                            ? truncate(collapseWhitespace(synthesized), MAX_SUMMARY_CHARS)
                            : normalized.summary();
                    return new LeadRecord(
                            normalized.leadId(), normalized.title(), normalized.buyer(), normalized.agency(),
                            normalized.region(), normalized.industry(), normalized.budget(), normalized.publishDate(),
                            normalized.deadline(), normalized.announcementType(), summary, synthesized,
                            normalized.sourceUrl(), normalized.attachments(), normalized.sourceProvider());
                }
                return normalized;
            }
        }

        // Raw text / Markdown detail fallback
        String fullText = truncate(raw, MAX_FULL_TEXT_CHARS);
        String summary = truncate(collapseWhitespace(raw), MAX_SUMMARY_CHARS);
        String title = extractFirstHeadingOrLine(raw);
        return new LeadRecord(
                fallbackId.isEmpty() ? "raw-" + shortHash(raw) : fallbackId,
                title,
                "", "", "", "", "", "", "", "",
                summary,
                fullText,
                extractFirstSafeHttpUrl(raw),
                List.of(),
                provider
        );
    }

    public static LeadRecord normalizeItem(JsonNode node, String fallbackLeadId, String sourceProvider) {
        String provider = safeProvider(sourceProvider);
        String leadId = firstNonBlank(node,
                "标讯ID", "拟建项目ID", "leadId", "tenderId", "id", "ID", "关联项目ID", "项目ID", "projectId");
        if (leadId.isEmpty() && fallbackLeadId != null) {
            leadId = fallbackLeadId.trim();
        }
        String title = firstNonBlank(node,
                "标题", "公告标题", "项目名称", "title", "name", "projectName");
        String buyer = extractEntityNames(node,
                "招采单位", "采购人", "采购单位", "招标人", "招标单位", "建设单位", "业主单位",
                "buyer", "purchaser", "owner", "procuringEntity");
        String agency = extractEntityNames(node,
                "代理单位", "代理机构", "招标代理", "招标代理机构", "采购代理机构", "agency", "agent");
        String region = firstNonBlank(node,
                "省市区", "地区", "所在地区", "行政区划", "项目地点", "region", "area", "province", "location");
        String industry = extractStringListOrText(node,
                "标讯行业分类", "行业分类", "行业", "所属行业", "招采类型", "industry", "industries", "category");
        String budget = firstNonBlank(node,
                "预算金额（元）", "预算金额", "中标金额（元）", "中标金额", "项目总投资（元）", "总投资", "金额",
                "budget", "budgetAmount", "winningAmount", "amount");
        String publishDate = firstNonBlank(node,
                "发布时间", "发布日期", "公告时间", "publishDate", "publishTime", "publishedAt");
        String deadline = firstNonBlank(node,
                "投标截止时间", "开标时间", "截止时间", "递交截止时间", "报名截止时间", "响应截止时间",
                "deadline", "bidDeadline", "openTime", "submissionDeadline");
        String announcementType = buildAnnouncementType(node);
        String fullText = truncate(firstNonBlank(node,
                "正文", "公告正文", "公告内容", "内容", "正文内容", "原文正文", "详情", "详细内容",
                "fullText", "content", "body", "noticeContent", "text"), MAX_FULL_TEXT_CHARS);
        String summary = firstNonBlank(node,
                "摘要", "公告摘要", "项目概况", "结果说明", "summary", "description");
        if (summary.isEmpty()) {
            String products = extractStringListOrText(node, "相关产品", "products");
            if (!products.isEmpty()) {
                summary = products;
            } else if (!fullText.isEmpty()) {
                summary = truncate(collapseWhitespace(fullText), MAX_SUMMARY_CHARS);
            }
        } else {
            summary = truncate(summary, MAX_SUMMARY_CHARS);
        }
        String sourceUrl = sanitizeHttpUrl(firstNonBlank(node,
                "来源链接", "原文链接", "公告链接", "链接", "sourceUrl", "originalUrl", "url", "link"));
        List<LeadRecord.Attachment> attachments = extractAttachments(node);

        if (leadId.isEmpty()) {
            leadId = "lead-" + shortHash(title + "|" + buyer + "|" + publishDate + "|" + sourceUrl);
        }

        return new LeadRecord(
                leadId, title, buyer, agency, region, industry, budget, publishDate, deadline,
                announcementType, summary, fullText, sourceUrl, attachments, provider);
    }

    private static String buildAnnouncementType(JsonNode node) {
        String infoType = firstNonBlank(node, "信息类型", "公告类型", "announcementType", "infoType", "type");
        String subStatus = firstNonBlank(node, "公告子状态", "项目阶段", "noticeStatus", "status");
        String method = firstNonBlank(node, "招采方式", "采购方式", "procurementMethod");
        List<String> parts = new ArrayList<>();
        if (!infoType.isEmpty()) parts.add(infoType);
        if (!subStatus.isEmpty() && !subStatus.equals(infoType)) parts.add(subStatus);
        if (!method.isEmpty() && !parts.contains(method)) parts.add(method);
        return String.join(" · ", parts);
    }

    private static JsonNode tryParseJson(String raw) {
        String candidate = raw;
        if (candidate.startsWith("```")) {
            int firstNewline = candidate.indexOf('\n');
            int closingFence = candidate.lastIndexOf("```");
            if (firstNewline > 0 && closingFence > firstNewline) {
                candidate = candidate.substring(firstNewline + 1, closingFence).trim();
            }
        }
        if (!(candidate.startsWith("{") || candidate.startsWith("["))) {
            return null;
        }
        try {
            return JSON.readTree(candidate);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static JsonNode unwrapEnvelope(JsonNode root) {
        JsonNode current = root;
        for (int depth = 0; depth < 4 && current != null && current.isObject(); depth++) {
            if (current.has("标讯列表") || current.has("拟建项目列表") || current.has("查询摘要")
                    || current.has("leads") || current.has("items") || current.has("records")) {
                return current;
            }
            if (current.has("data") && (current.get("data").isObject() || current.get("data").isArray())) {
                current = current.get("data");
                continue;
            }
            if (current.has("result") && (current.get("result").isObject() || current.get("result").isArray())) {
                current = current.get("result");
                continue;
            }
            if (current.has("structuredContent") && current.get("structuredContent").isObject()) {
                current = current.get("structuredContent");
                continue;
            }
            break;
        }
        return current;
    }

    private static JsonNode findListNode(JsonNode node) {
        if (node == null) return null;
        if (node.isArray()) return node;
        if (!node.isObject()) return null;
        for (String key : List.of("标讯列表", "拟建项目列表", "leads", "items", "list", "records", "rows", "results")) {
            JsonNode child = node.get(key);
            if (child != null && child.isArray()) return child;
        }
        return null;
    }

    private static JsonNode findDetailNode(JsonNode node) {
        if (node == null) return null;
        if (node.isObject()) {
            for (String key : List.of("标讯详情", "公告详情", "项目详情", "detail", "tender", "lead", "item")) {
                JsonNode child = node.get(key);
                if (child != null && child.isObject()) return child;
            }
            if (looksLikeLeadObject(node)) return node;
            JsonNode list = findListNode(node);
            if (list != null && list.isArray() && !list.isEmpty() && list.get(0).isObject()) {
                return list.get(0);
            }
            return node;
        }
        if (node.isArray() && !node.isEmpty() && node.get(0).isObject()) {
            return node.get(0);
        }
        return null;
    }

    private static boolean looksLikeLeadObject(JsonNode node) {
        for (String key : List.of("标讯ID", "拟建项目ID", "标题", "项目名称", "正文", "公告正文",
                "leadId", "tenderId", "title", "fullText", "content", "buyer", "招采单位")) {
            if (node.has(key)) return true;
        }
        return false;
    }

    private static Integer extractTotal(JsonNode envelope, int fallbackSize) {
        if (envelope == null || !envelope.isObject()) return fallbackSize;
        JsonNode summary = envelope.get("查询摘要");
        Integer fromSummary = firstInt(summary, "命中总数", "total", "totalCount", "count");
        if (fromSummary != null) return fromSummary;
        Integer fromRoot = firstInt(envelope, "命中总数", "total", "totalCount", "count");
        return fromRoot != null ? fromRoot : fallbackSize;
    }

    private static String extractQuerySummary(JsonNode envelope) {
        if (envelope == null || !envelope.isObject()) return "";
        JsonNode summary = envelope.get("查询摘要");
        if (summary != null && summary.isObject()) {
            String text = firstNonBlank(summary, "结果说明", "summary", "description");
            if (!text.isEmpty()) return truncate(text, MAX_SUMMARY_CHARS);
        }
        return truncate(firstNonBlank(envelope, "结果说明", "summary", "message"), MAX_SUMMARY_CHARS);
    }

    private static Integer firstInt(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return null;
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val == null || val.isNull()) continue;
            if (val.isInt() || val.isLong()) return val.asInt();
            if (val.isTextual()) {
                String text = val.asText("").trim();
                if (text.matches("\\d{1,9}")) {
                    try { return Integer.parseInt(text); } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    private static String firstNonBlank(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return "";
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val == null || val.isNull()) continue;
            if (val.isTextual() || val.isNumber() || val.isBoolean()) {
                String text = val.asText("").trim();
                if (!text.isEmpty()) return text;
            }
        }
        return "";
    }

    private static String extractEntityNames(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return "";
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val == null || val.isNull()) continue;
            if (val.isTextual()) {
                String text = val.asText("").trim();
                if (!text.isEmpty()) return text;
            } else if (val.isObject()) {
                String name = firstNonBlank(val, "企业名称", "名称", "name", "companyName");
                if (!name.isEmpty()) return name;
            } else if (val.isArray()) {
                Set<String> names = new LinkedHashSet<>();
                for (JsonNode elem : val) {
                    if (elem == null || elem.isNull()) continue;
                    String name = elem.isTextual()
                            ? elem.asText("").trim()
                            : firstNonBlank(elem, "企业名称", "名称", "name", "companyName");
                    if (!name.isEmpty()) names.add(name);
                }
                if (!names.isEmpty()) return String.join("、", names);
            }
        }
        return "";
    }

    private static String extractStringListOrText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return "";
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val == null || val.isNull()) continue;
            if (val.isTextual()) {
                String text = val.asText("").trim();
                if (!text.isEmpty()) return text;
            } else if (val.isArray()) {
                Set<String> items = new LinkedHashSet<>();
                for (JsonNode elem : val) {
                    if (elem == null || elem.isNull()) continue;
                    String text = elem.isTextual() ? elem.asText("").trim()
                            : firstNonBlank(elem, "名称", "name", "label", "value");
                    if (!text.isEmpty()) items.add(text);
                }
                if (!items.isEmpty()) return String.join("、", items);
            }
        }
        return "";
    }

    private static List<LeadRecord.Attachment> extractAttachments(JsonNode node) {
        if (node == null || !node.isObject()) return List.of();
        for (String key : List.of("附件列表", "附件", "attachments", "files")) {
            JsonNode arr = node.get(key);
            if (arr == null || !arr.isArray()) continue;
            List<LeadRecord.Attachment> out = new ArrayList<>();
            for (JsonNode elem : arr) {
                if (out.size() >= 50) break;
                if (elem == null || elem.isNull()) continue;
                if (elem.isTextual()) {
                    String url = sanitizeHttpUrl(elem.asText(""));
                    if (!url.isEmpty()) out.add(new LeadRecord.Attachment(url, url));
                } else if (elem.isObject()) {
                    String url = sanitizeHttpUrl(firstNonBlank(elem, "url", "link", "href", "下载地址", "链接", "文件链接"));
                    String name = firstNonBlank(elem, "name", "fileName", "title", "名称", "文件名");
                    if (!url.isEmpty()) {
                        out.add(new LeadRecord.Attachment(name.isEmpty() ? url : name, url));
                    }
                }
            }
            if (!out.isEmpty()) return List.copyOf(out);
        }
        return List.of();
    }

    static String sanitizeHttpUrl(String candidate) {
        if (candidate == null) return "";
        String trimmed = candidate.trim();
        if (trimmed.isEmpty() || trimmed.length() > 2048) return "";
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null) return "";
            String lower = scheme.toLowerCase(Locale.ROOT);
            if (!"https".equals(lower) && !"http".equals(lower)) return "";
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) return "";
            if (uri.getHost() == null || uri.getHost().isBlank()) return "";
            return uri.toASCIIString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String extractFirstSafeHttpUrl(String text) {
        if (text == null || text.isEmpty()) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://[^\\s\\)\\]>\"'<>]+").matcher(text);
        while (m.find()) {
            String safe = sanitizeHttpUrl(m.group());
            if (!safe.isEmpty()) return safe;
        }
        return "";
    }

    private static String extractFirstHeadingOrLine(String text) {
        for (String line : text.split("\\r?\\n")) {
            String cleaned = line.replaceFirst("^#+\\s*", "").trim();
            if (!cleaned.isEmpty()) {
                return truncate(cleaned, 120);
            }
        }
        return "";
    }

    private static String collapseWhitespace(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars);
    }

    private static String safeProvider(String sourceProvider) {
        return sourceProvider == null || sourceProvider.isBlank() ? "unknown" : sourceProvider.trim();
    }

    private static String shortHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
