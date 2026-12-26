// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an AI PPT run ended with, for the chat (SSE {@code ppt_generation_result}).
 *
 * <p>The generation result reaches the controller as the tool's text (the model reads the same text), so the
 * outcome is read back from a few fixed lines: the partial header written here, "- 文件 ID", "- 页数" (slides
 * actually in the file) and the error prefixes. Status: {@code succeeded} / {@code partial} (some pages have no
 * picture; the file holds the rest) / {@code failed}. Codes are content-free; the UI words them.
 */
public final class PptOutcome {

    public static final String EVENT = "ppt_generation_result";

    private static final String PARTIAL_PREFIX = "PPTX 部分生成";
    private static final String NOT_STARTED_PREFIX = "错误：PPTX 无法开始";
    private static final Pattern FILE_ID = Pattern.compile("^- 文件 ID: (\\d+)$", Pattern.MULTILINE);
    private static final Pattern SLIDES = Pattern.compile("^- 页数: (\\d+)$", Pattern.MULTILINE);
    private static final Pattern PLANNED = Pattern.compile("^- 计划页数: (\\d+)$", Pattern.MULTILINE);
    private static final Pattern MISSING = Pattern.compile("^- 缺失页: ([\\d,]+)$", Pattern.MULTILINE);
    private static final Pattern FILE_NAME = Pattern.compile("^- 文件名: (.+)$", Pattern.MULTILINE);
    private static final Pattern KIND = Pattern.compile("Image generation failed \\(kind=(\\w+)\\)");
    private static final Pattern FEATURE = Pattern.compile("^错误：PPTX 无法开始（([\\w-]+)）");

    private PptOutcome() {}

    /** First lines of the tool text for a deck with missing pages; empty when every page has its picture. */
    public static String partialHeader(PptxServiceClient.PptxGenerationResult r) {
        if (!r.isPartial()) return "";
        List<Integer> missing = r.getMissingPages();
        int count = missing.isEmpty() ? r.getMissingUnknown() : missing.size();
        int planned = r.getPlannedPages() > 0 ? r.getPlannedPages() : r.getPagesCount() + count;
        String which = missing.isEmpty() ? "" : "（第 " + String.join("、", missing.stream().map(String::valueOf).toList()) + " 页）";
        return PARTIAL_PREFIX + "：计划 " + planned + " 页，其中 " + count + " 页没做出来" + which
                + "，文件里实际 " + r.getPagesCount() + " 页。可以只重新生成缺的页，已有的页不重做。\n"
                + "- 计划页数: " + planned + "\n"
                + (missing.isEmpty() ? "" : "- 缺失页: " + String.join(",", missing.stream().map(String::valueOf).toList()) + "\n");
    }

    /** Retry outcome line: the completed deck is a new file; the original (named after the colon) is unchanged. */
    public static final String SAVED_AS_NEW_LINE = "- 另存为新文件，原文件未改: ";

    /** The user-facing sentence stored in the history for a partial deck (the tool text is for the model). */
    public static String partialDisplay(String outcome) {
        Map<String, Object> p = payload(outcome, null);
        Integer planned = (Integer) p.get("plannedPages");
        Integer slides = (Integer) p.get("slideCount");
        @SuppressWarnings("unchecked") List<Integer> missing = (List<Integer>) p.get("missingPages");
        int count = !missing.isEmpty() ? missing.size() : planned != null && slides != null ? Math.max(planned - slides, 0) : 0;
        String zhList = missing.isEmpty() ? "" : "：第 " + String.join("、", missing.stream().map(String::valueOf).toList()) + " 页";
        String enList = missing.isEmpty() ? "" : " (slide numbers: " + String.join(", ", missing.stream().map(String::valueOf).toList()) + ")";
        return com.checkba.service.LangText.of(
                (planned == null ? "" : planned + " 页里") + "有 " + count + " 页没做出来" + zhList + "。文件已保存，现在共 "
                        + (slides == null ? "?" : slides) + " 页；可以只重新生成缺的页。",
                count + (planned == null ? "" : " of " + planned) + " slides could not be made" + enList
                        + ". The file was saved with " + (slides == null ? "?" : slides)
                        + " slides; you can regenerate only the missing ones.");
    }

    /** Tool text when the run could not start (AI not set up, component missing/old/not answering). */
    public static String notStarted(String feature, String message) {
        return NOT_STARTED_PREFIX + "（" + (feature == null ? "unknown" : feature) + "）: " + message;
    }

    /** The SSE payload for this outcome (conversation id, task id and request fields added by the caller). */
    public static Map<String, Object> payload(String outcome, String outdatedText) {
        Map<String, Object> p = new LinkedHashMap<>();
        String text = outcome == null ? "" : outcome;
        boolean partial = text.startsWith(PARTIAL_PREFIX);
        boolean ok = partial || text.startsWith("PPTX 生成成功");
        p.put("status", partial ? "partial" : ok ? "succeeded" : "failed");
        p.put("code", ok ? null : code(text, outdatedText));
        Integer slides = ok ? intOf(SLIDES, text) : null;
        Integer planned = intOf(PLANNED, text);
        p.put("plannedPages", planned != null ? planned : slides);
        p.put("slideCount", slides);
        p.put("missingPages", missing(text));
        p.put("fileId", ok ? longOf(FILE_ID, text) : null);
        Matcher name = FILE_NAME.matcher(text);
        p.put("fileName", ok && name.find() ? name.group(1).trim() : null);
        int saved = text.indexOf(SAVED_AS_NEW_LINE);
        p.put("savedAsNewOf", ok && saved >= 0
                ? text.substring(saved + SAVED_AS_NEW_LINE.length()).split("\n", 2)[0].trim() : null);
        return p;
    }

    static String code(String text, String outdatedText) {
        Matcher feature = FEATURE.matcher(text);
        if (feature.find()) {
            if ("ai-ppt-component".equals(feature.group(1))) {
                return outdatedText != null && text.contains(outdatedText) ? "COMPONENT_OUTDATED" : "SERVICE_UNAVAILABLE";
            }
            return "NOT_CONFIGURED";
        }
        if (text.startsWith("错误：PPTX 生成服务当前不可用")) return "SERVICE_UNAVAILABLE";
        Matcher kind = KIND.matcher(text);
        if (kind.find()) {
            return switch (kind.group(1)) {
                case "busy" -> "IMAGES_BUSY";
                case "model_unavailable" -> "IMAGE_MODEL_UNAVAILABLE";
                case "account" -> "ACCOUNT";
                default -> "IMAGES_FAILED";
            };
        }
        if (text.contains("Image generation failed")) return "IMAGES_FAILED";
        if (text.contains("Failed to generate outline") || text.contains("Description generation failed")) {
            return "TEXT_FAILED";
        }
        // 生成了但没存进项目（#2649 的文案：目标文件夹不在了 / 存不进文件夹 / 登记失败）
        if (text.startsWith("错误：PPTX 已生成但") || text.startsWith("错误：PPT 已生成")
                || text.startsWith("Error: The presentation was generated")) return "SAVE_FAILED";
        return "UNKNOWN";
    }

    private static List<Integer> missing(String text) {
        List<Integer> pages = new ArrayList<>();
        Matcher m = MISSING.matcher(text);
        if (m.find()) for (String n : m.group(1).split(",")) if (!n.isBlank()) pages.add(Integer.parseInt(n.trim()));
        return pages;
    }

    private static Integer intOf(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    private static Long longOf(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? Long.valueOf(m.group(1)) : null;
    }
}
