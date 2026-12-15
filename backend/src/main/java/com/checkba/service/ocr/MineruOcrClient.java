// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ocr;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local scanned-PDF OCR straight against mineru-service ({@code POST /file_parse}), without pptx-service.
 * The clean build has no pptx-service (AGPL, dev-board#1941), and this keeps local OCR working there.
 * Same result shape as pptx-service's {@code /api/pdf/ocr-markdown-local}: {@code markdown}, and with
 * {@code layout} also {@code pages} (per-line text and boxes), {@code images} (base64) and {@code warnings}.
 * Local only: a failure is never retried in the cloud.
 */
public class MineruOcrClient {

    static final long MAX_IMAGE_BYTES = 8L * 1024 * 1024;
    static final long MAX_TOTAL_IMAGE_BYTES = 64L * 1024 * 1024;
    private static final Pattern MD_IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\(([^)\\s]+)");

    private final String baseUrl;
    private final int timeoutSeconds;

    public MineruOcrClient(String baseUrl, int timeoutSeconds) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.timeoutSeconds = timeoutSeconds;
    }

    /** The official mineru-api answers 200 on /docs. */
    public boolean isHealthy() {
        if (baseUrl.isBlank()) return false;
        try (HttpResponse resp = HttpRequest.get(baseUrl + "/docs").timeout(5000).execute()) {
            return resp.getStatus() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    public JSONObject ocrPdf(String pdfPath, boolean layout) {
        try (var work = com.checkba.service.pack.PackWork.start("mineru-runtime")) {
        if (baseUrl.isBlank()) throw new IllegalStateException(notReady());
        File pdf = new File(pdfPath);
        if (!pdf.isFile()) throw new IllegalArgumentException("File not found: " + pdfPath);
        HttpRequest req = HttpRequest.post(baseUrl + "/file_parse")
                .form("files", pdf)
                .form("backend", "pipeline")
                .form("lang_list", "ch")
                .form("return_md", "true")
                // middle_json carries per-line boxes (same request the pptx-service made)
                .form("return_middle_json", "true")
                .timeout(timeoutSeconds * 1000);
        if (layout) req.form("return_images", "true");
        String body;
        try (HttpResponse resp = req.execute()) {
            if (resp.getStatus() != 200) throw new RuntimeException("Failed to OCR PDF: " + resp.body());
            body = resp.body();
        }
        return parse(body, layout);
            }
    }

    public static JSONObject parse(String body, boolean layout) {
        JSONObject result = JSONUtil.parseObj(body);
        Object error = result.get("error");
        if (error != null && !String.valueOf(error).isBlank() && !"null".equals(String.valueOf(error))) {
            throw new IllegalStateException("Local MinerU parsing error: " + error);
        }
        JSONObject results = result.getJSONObject("results");
        JSONObject first = null;
        if (results != null && !results.isEmpty()) first = (JSONObject) results.values().iterator().next();
        String markdown = first == null ? "" : first.getStr("md_content", "");
        if (markdown.isBlank()) throw new IllegalStateException(LangText.of(
                "本地 OCR 未返回解析内容，请检查本机扫描件 OCR 组件与模型后重试；未转用云端 OCR。",
                "Local OCR returned no content. Check the local scanned-document OCR component and models and try again; cloud OCR was not used."));
        JSONObject out = new JSONObject();
        out.set("markdown", markdown);
        if (!layout) return out;

        List<String> warnings = new ArrayList<>();
        JSONObject middle = asObject(first.get("middle_json"));
        if (middle == null) {
            warnings.add("本地 OCR 未返回版面数据（middle_json），pages 为空");
            middle = new JSONObject();
        }
        JSONObject rawImages = asObject(first.get("images"));
        out.set("pages", layoutPages(middle));
        out.set("images", collectImages(markdown, rawImages == null ? new JSONObject() : rawImages, warnings));
        out.set("warnings", warnings);
        return out;
    }

    /** MinerU sends middle_json as a JSON string or as an object. */
    private static JSONObject asObject(Object raw) {
        if (raw instanceof JSONObject o) return o;
        if (raw instanceof String s && !s.isBlank()) {
            try { return JSONUtil.parseObj(s); } catch (Exception e) { return null; }
        }
        if (raw instanceof Map<?, ?> m) return new JSONObject(m);
        return null;
    }

    static JSONArray layoutPages(JSONObject middle) {
        List<JSONObject> infos = new ArrayList<>();
        JSONArray pdfInfo = middle.getJSONArray("pdf_info");
        if (pdfInfo != null) for (Object o : pdfInfo) infos.add((JSONObject) o);
        infos.sort((a, b) -> Integer.compare(a.getInt("page_idx", 0), b.getInt("page_idx", 0)));
        JSONArray pages = new JSONArray();
        for (JSONObject info : infos) {
            JSONArray size = info.getJSONArray("page_size");
            JSONArray lines = new JSONArray();
            JSONArray blocks = info.getJSONArray("para_blocks");
            if (blocks != null) for (Object b : blocks) blockLines((JSONObject) b, lines);
            JSONObject page = new JSONObject();
            page.set("width", size != null && size.size() > 0 ? size.get(0) : 0);
            page.set("height", size != null && size.size() > 1 ? size.get(1) : 0);
            page.set("lines", lines);
            pages.add(page);
        }
        return pages;
    }

    private static void blockLines(JSONObject block, JSONArray out) {
        JSONArray lines = block.getJSONArray("lines");
        if (lines != null) {
            for (Object lo : lines) {
                JSONObject line = (JSONObject) lo;
                StringBuilder text = new StringBuilder();
                JSONArray spans = line.getJSONArray("spans");
                if (spans != null) for (Object so : spans) text.append(spanText((JSONObject) so));
                JSONArray bbox = line.getJSONArray("bbox");
                if (!text.toString().isBlank() && bbox != null && !bbox.isEmpty()) {
                    JSONObject l = new JSONObject();
                    l.set("text", text.toString());
                    l.set("bbox", bbox);
                    out.add(l);
                }
            }
        }
        JSONArray children = block.getJSONArray("blocks");
        if (children != null) for (Object c : children) blockLines((JSONObject) c, out);
    }

    private static String spanText(JSONObject span) {
        String content = span.getStr("content");
        if (content != null && !content.isEmpty()) return content;
        String html = span.getStr("html");
        if (html != null && !html.isEmpty()) {
            // table spans keep their text only in html: collect the text nodes
            return String.join(" ", java.util.Arrays.stream(html.replaceAll("<[^>]*>", "\n").split("\n"))
                    .map(String::strip).filter(s -> !s.isEmpty()).toList());
        }
        return "";
    }

    static JSONObject collectImages(String markdown, JSONObject raw, List<String> warnings) {
        Map<String, String> images = new LinkedHashMap<>();
        long total = 0;
        Matcher m = MD_IMAGE.matcher(markdown);
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        while (m.find()) refs.add(m.group(1));
        for (String ref : refs) {
            String name = ref.substring(ref.lastIndexOf('/') + 1);
            String uri = raw.getStr(name);
            if (uri == null || uri.isEmpty()) {
                warnings.add("图片未随 OCR 结果返回，已跳过: " + ref);
                continue;
            }
            String b64 = uri.startsWith("data:") ? uri.substring(uri.indexOf(',') + 1) : uri;
            long size = (long) b64.length() * 3 / 4 - (b64.endsWith("==") ? 2 : b64.endsWith("=") ? 1 : 0);
            if (size > MAX_IMAGE_BYTES) {
                warnings.add("图片超过单张上限 " + MAX_IMAGE_BYTES / (1024 * 1024) + "MB，已跳过: " + ref);
                continue;
            }
            if (total + size > MAX_TOTAL_IMAGE_BYTES) {
                warnings.add("图片合计超过上限 " + MAX_TOTAL_IMAGE_BYTES / (1024 * 1024) + "MB，已跳过: " + ref);
                continue;
            }
            total += size;
            images.put(ref, b64);
        }
        return new JSONObject(images);
    }

    private static String notReady() {
        return LangText.of("本机扫描件识别服务未配置", "The local scanned-document OCR service is not configured");
    }
}
