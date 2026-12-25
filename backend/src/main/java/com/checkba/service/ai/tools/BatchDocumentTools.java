// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.ai.AiDocxExportService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 批量文书生成（邮件合并，dev-board#1889）：一份 Markdown 模板 × 多条记录，确定性地逐条替换占位符，
 * 写成一个合并 .docx（记录之间分页）或每条一个 .docx。
 *
 * <p>「10 位股东 × 10 份文件 = 100 张签字页，一个落款都不能错」：落款由每条记录的 {@code partyType}
 * 在调用方给出的命名变体里选（自然人 / 公司 / 合伙企业 / 其他……），不让模型逐份去猜；任何一条缺字段、
 * 类型对不上或留下未替换的 {@code {{…}}}，整批一份都不写，回执逐条列出问题。
 *
 * <p>每一页都要认得出是谁的（dev-board#1900）：用了落款时每条记录必须带 {@code partyName}，每类落款都必须含
 * {@code {{partyName}}}；记录里给了的字段（法定代表人、委派代表、受托人……）这条用到的模板与落款必须印出来，
 * 不许数据给了、页面上却没有。
 *
 * <p>落盘复用 write_docx 的同一条路径（{@link FileTools#writeDocxDispatch}）：文件名闸、项目目录围栏、
 * 文件夹归属校验、登记与样式画像都与 write_docx 一致。
 */
@Component
@Slf4j
public class BatchDocumentTools implements AgentToolComponent {

    public static final String TOOL_NAME = "generate_documents_batch";
    /** 合并模式一次最多多少节（记录 × 文件）。 */
    static final int MAX_SECTIONS = 200;
    /** 逐条成文件模式一次最多建多少个文件。 */
    static final int MAX_FILES = 100;
    static final String SIGNATURE_BLOCK = "signature_block";
    static final String PARTY_TYPE = "partyType";
    /** 签署主体名称（自然人姓名 / 单位全称）：每类落款都必须印它，否则批量签字页逐页无法区分（dev-board#1900）。 */
    static final String PARTY_NAME = "partyName";
    private static final int MAX_LISTED_PROBLEMS = 20;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^{}\\r\\n]+?)\\s*\\}\\}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final FileTools fileTools;

    public BatchDocumentTools(FileTools fileTools) {
        this.fileTools = fileTools;
    }

    @ToolMeta(displayName = "批量生成Word文档", category = "file", fileEffect = "ADDED", fileArg = "fileName", refreshFiles = true)
    @Tool("按一份 Markdown 模板批量生成 Word 文档（邮件合并）：逐条替换 {{字段}}，写成一个合并 .docx（每条另起一页）或每条一个 .docx。\n"
            + "何时用：签字页、通知、授权委托书等同一格式要按多个主体 / 多份文件逐份生成时，不要逐份调 write_docx。\n"
            + "落款按主体类型确定：模板落款处写 {{signature_block}}，signatureBlocksJson 给出各类型的落款写法"
            + "（如 natural_person / company / partnership / other），每条记录用 partyType 指定类型，不要自己判断。\n"
            + "每页必须认得出是谁的：每条记录用 partyName 给出签署主体名称（自然人姓名 / 单位全称），每类落款都必须含 {{partyName}}"
            + "（自然人也一样，如「签字：____ 姓名：{{partyName}}」）；法定代表人、授权代表、委派代表、受托人等有姓名就放进记录"
            + "（如 \"法定代表人\":\"王五\"）并在该类落款里用 {{法定代表人}} 印出。记录里给了却没有任何地方印出的字段会被拒绝。\n"
            + "documentsJson 可选：给了就按「每份文件 × 每条记录」展开（如 10 份文件 × 10 位股东 = 100 页）。\n"
            + "任何一条缺字段、类型对不上或留有未替换的 {{…}}，整批不写并逐条列出问题；成功回执带节数与文件清单，交付前按它核对数量。")
    public String generate_documents_batch(
            @P("combined：输出文件名，如 '股东会签字页.docx'；per_record：文件名模板，须含 {{字段}}，如 '{{文件}}-{{姓名}}-签字页.docx'") String fileName,
            @P("Markdown 模板，用 {{字段}} 占位，落款处写 {{signature_block}}；模板内独占一行的 <!-- pagebreak --> 可再分页") String templateMarkdown,
            @P("JSON 数组，每条一个主体的字段对象，如 [{\"partyName\":\"张三\",\"partyType\":\"natural_person\"},{\"partyName\":\"甲公司\",\"法定代表人\":\"王五\",\"partyType\":\"company\"}]；用落款时 partyName 必填，给了的字段都必须被模板或落款印出") String recordsJson,
            @P(value = "可选。JSON 数组，每份文件的字段对象，如 [{\"文件\":\"股东会决议\"}]；字段名不能与 recordsJson 重复", required = false) String documentsJson,
            @P(value = "可选。JSON 对象：主体类型 → 落款 Markdown，每类都必须含 {{partyName}}，可含其他 {{字段}}（如 {{法定代表人}}）；模板用了 {{signature_block}} 时必填", required = false) String signatureBlocksJson,
            @P(value = "combined（缺省，一个文件、每条一页）/ per_record（每条一个文件）", required = false) String mode,
            @P("项目ID") Long projectId,
            @P(value = "目标文件夹 ID（可选；省略沿用本轮打开文档所在目录，传 0 放根目录）", required = false) Long parentFolderId,
            @P(value = "样式画像 JSON（可选，同 write_docx）", required = false) String styleProfileJson
    ) {
        log.info("Tool: generate_documents_batch called mode={} file={}", LogSafe.choice(mode), LogSafe.chars(fileName));
        boolean perRecord;
        if (mode == null || mode.isBlank() || "combined".equalsIgnoreCase(mode.trim())) {
            perRecord = false;
        } else if ("per_record".equalsIgnoreCase(mode.trim())) {
            perRecord = true;
        } else {
            return error("mode 只能是 combined 或 per_record，收到「" + mode + "」",
                    "mode must be combined or per_record, got \"" + mode + "\"");
        }
        Plan plan;
        try {
            plan = plan(fileName, templateMarkdown, recordsJson, documentsJson, signatureBlocksJson, perRecord);
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
        if (!plan.problems().isEmpty()) {
            List<String> ps = plan.problems();
            StringBuilder sb = new StringBuilder(LangText.of(
                    "Error: 有 " + ps.size() + " 处问题，整批没有写入任何文件，请补齐后重新调用：",
                    "Error: " + ps.size() + " problem(s) found; nothing was written. Fix them and call again:"));
            for (int i = 0; i < Math.min(ps.size(), MAX_LISTED_PROBLEMS); i++) sb.append("\n- ").append(ps.get(i));
            if (ps.size() > MAX_LISTED_PROBLEMS) {
                sb.append("\n").append(LangText.of("……另有 " + (ps.size() - MAX_LISTED_PROBLEMS) + " 处",
                        "... and " + (ps.size() - MAX_LISTED_PROBLEMS) + " more"));
            }
            return sb.toString();
        }

        ArrayNode files = JSON.createArrayNode();
        if (perRecord) {
            for (int i = 0; i < plan.sections().size(); i++) {
                String out = fileTools.writeDocxDispatch(plan.fileNames().get(i), plan.sections().get(i),
                        projectId, parentFolderId, styleProfileJson);
                JsonNode created = createdNode(out);
                if (created == null) {
                    return LangText.of(
                            "Error: 第 " + (i + 1) + "/" + plan.sections().size() + " 个文件「" + plan.fileNames().get(i)
                                    + "」写入失败，已停止；此前已建成 " + i + " 个：" + names(files) + "。失败原因：" + out,
                            "Error: file " + (i + 1) + "/" + plan.sections().size() + " \"" + plan.fileNames().get(i)
                                    + "\" failed, stopped; " + i + " file(s) were already created: " + names(files)
                                    + ". Cause: " + out);
                }
                files.add(created);
            }
        } else {
            String combined = String.join("\n\n" + AiDocxExportService.PAGE_BREAK_MARKER + "\n\n", plan.sections());
            String out = fileTools.writeDocxDispatch(plan.fileNames().get(0), combined, projectId, parentFolderId,
                    styleProfileJson);
            JsonNode created = createdNode(out);
            if (created == null) return out;
            files.add(created);
        }

        int n = plan.sections().size();
        ObjectNode manifest = JSON.createObjectNode();
        manifest.put("mode", perRecord ? "per_record" : "combined");
        manifest.put("records", plan.records());
        manifest.put("documents", plan.documents());
        manifest.put("sections", n);
        manifest.put("files", files.size());
        if (!perRecord) manifest.put("pageBreaksBetweenSections", n - 1);
        ObjectNode byType = manifest.putObject("partyTypes");
        plan.partyTypeCounts().forEach(byType::put);
        manifest.putArray("missingFields");

        ObjectNode result = JSON.createObjectNode();
        result.put("status", "success");
        result.set("files", files);
        result.set("manifest", manifest);
        result.put("message", perRecord
                ? LangText.of("已按模板生成 " + n + " 个文件（" + plan.records() + " 条记录 × " + plan.documents()
                        + " 份文件），全部占位符已替换。", "Generated " + n + " files from the template ("
                        + plan.records() + " records x " + plan.documents() + " documents); every placeholder was filled.")
                : LangText.of("已按模板生成 1 个文件，共 " + n + " 节（" + plan.records() + " 条记录 × " + plan.documents()
                        + " 份文件），每节另起一页，全部占位符已替换。", "Generated 1 file with " + n + " sections ("
                        + plan.records() + " records x " + plan.documents()
                        + " documents), each starting on a new page; every placeholder was filled."));
        return result.toString();
    }

    /** 渲染计划：全部校验通过时 problems 为空，sections 与 fileNames 一一对应（合并模式 fileNames 只有一项）。 */
    record Plan(List<String> sections, List<String> fileNames, List<String> problems, int records, int documents,
                Map<String, Integer> partyTypeCounts) {}

    /** 纯渲染与校验，不落盘。调用方传参的结构性错误抛 IllegalArgumentException；逐条的数据问题收进 problems。 */
    static Plan plan(String fileName, String template, String recordsJson, String documentsJson,
                     String signatureBlocksJson, boolean perRecord) {
        if (fileName == null || fileName.isBlank()) throw bad("fileName 不能为空", "fileName is required");
        if (template == null || template.isBlank()) throw bad("templateMarkdown 不能为空", "templateMarkdown is required");
        List<Map<String, String>> records = parseObjects(recordsJson, "recordsJson", false);
        List<Map<String, String>> documents = parseObjects(documentsJson, "documentsJson", true);
        if (records.isEmpty()) throw bad("recordsJson 至少要有一条记录", "recordsJson needs at least one record");
        Map<String, String> blocks = parseBlocks(signatureBlocksJson);

        int total = records.size() * documents.size();
        int cap = perRecord ? MAX_FILES : MAX_SECTIONS;
        if (total > cap) {
            throw bad("一次最多生成 " + cap + (perRecord ? " 个文件" : " 节") + "，这次是 " + total + "，请分批调用",
                    "at most " + cap + (perRecord ? " files" : " sections") + " per call, this one has " + total
                            + "; split it into batches");
        }
        rejectMalformed(template, "templateMarkdown");
        blocks.forEach((type, block) -> rejectMalformed(block, "signatureBlocksJson." + type));
        boolean usesBlock = placeholders(template).contains(SIGNATURE_BLOCK);
        if (usesBlock && blocks.isEmpty()) {
            throw bad("模板用了 {{signature_block}}，但没有给 signatureBlocksJson", "the template uses {{signature_block}} but signatureBlocksJson is missing");
        }
        if (usesBlock) {
            List<String> nameless = blocks.entrySet().stream()
                    .filter(e -> !placeholders(e.getValue()).contains(PARTY_NAME)).map(Map.Entry::getKey).toList();
            if (!nameless.isEmpty()) {
                throw bad("signatureBlocksJson 的 " + String.join(", ", nameless) + " 落款没有 {{partyName}}：每类落款都必须印出签署主体名称"
                                + "（自然人姓名 / 单位全称），否则各页无法区分。请改成如「签字：__________ 姓名：{{partyName}}」，"
                                + "记录里用 partyName 给出名称",
                        "signatureBlocksJson " + String.join(", ", nameless) + " has no {{partyName}}: every signature block must print "
                                + "the signing party's name, otherwise the pages cannot be told apart. Use e.g. \"Signature: ______ Name: "
                                + "{{partyName}}\" and give partyName in each record");
            }
        }
        if (perRecord) {
            rejectMalformed(fileName, "fileName");
            if (total > 1 && placeholders(fileName).isEmpty()) {
                throw bad("per_record 模式的 fileName 必须含 {{字段}}，否则文件会重名", "in per_record mode fileName must contain a {{field}}, otherwise the files collide");
            }
        } else if (!placeholders(fileName).isEmpty()) {
            throw bad("combined 模式只生成一个文件，fileName 不能含占位符", "combined mode writes one file; fileName cannot contain placeholders");
        }

        List<String> problems = new ArrayList<>();
        List<String> sections = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        Map<String, Integer> counts = new TreeMap<>();
        if (!perRecord) names.add(checkedFileName(fileName, "", problems));
        for (int d = 0; d < documents.size(); d++) {
            for (int r = 0; r < records.size(); r++) {
                String where = documents.size() > 1
                        ? LangText.of("文件 " + (d + 1) + " × 记录 " + (r + 1), "document " + (d + 1) + " x record " + (r + 1))
                        : LangText.of("记录 " + (r + 1), "record " + (r + 1));
                Map<String, String> fields = new LinkedHashMap<>(documents.get(d));
                for (var e : records.get(r).entrySet()) {
                    if (fields.containsKey(e.getKey())) {
                        throw bad("字段「" + e.getKey() + "」同时出现在 documentsJson 与 recordsJson 里，请改名",
                                "field \"" + e.getKey() + "\" appears in both documentsJson and recordsJson; rename one");
                    }
                    fields.put(e.getKey(), e.getValue());
                }
                String body = template;
                String block = null;
                if (usesBlock) {
                    String type = fields.get(PARTY_TYPE);
                    block = type == null ? null : blocks.get(type.trim());
                    if (block == null) {
                        problems.add(where + LangText.of(
                                type == null || type.isBlank() ? "：缺 partyType" : "：partyType「" + type + "」没有对应的落款写法",
                                type == null || type.isBlank() ? ": partyType is missing" : ": no signature block for partyType \"" + type + "\"")
                                + LangText.of("（可用：", " (available: ") + String.join(", ", blocks.keySet()) + ")");
                        continue;
                    }
                    String name = fields.get(PARTY_NAME);
                    if (name == null || name.isBlank()) {
                        problems.add(where + LangText.of("：缺 partyName（签署主体名称，落款要印出来）",
                                ": partyName is missing (the signing party's name, printed in the signature block)"));
                        continue;
                    }
                    counts.merge(type.trim(), 1, Integer::sum);
                    String chosen = block;
                    body = PLACEHOLDER.matcher(body).replaceAll(m -> SIGNATURE_BLOCK.equals(m.group(1).trim())
                            ? Matcher.quoteReplacement(chosen) : Matcher.quoteReplacement(m.group()));
                }
                if (d == 0) unprinted(records.get(r), body, perRecord ? fileName : null, block, r, problems);
                List<String> missing = new ArrayList<>();
                sections.add(fill(body, fields, missing, true));
                if (perRecord) {
                    String name = fill(fileName, fields, missing, false);
                    String checked = checkedFileName(name, where + "：", problems);
                    if (checked != null && !seenNames.add(checked.toLowerCase(java.util.Locale.ROOT))) {
                        problems.add(where + LangText.of("：文件名「" + checked + "」与前面的重复",
                                ": file name \"" + checked + "\" duplicates an earlier one"));
                    }
                    names.add(checked);
                }
                if (!missing.isEmpty()) {
                    problems.add(where + LangText.of("：缺字段 ", ": missing field(s) ") + String.join(", ", missing));
                }
            }
        }
        return new Plan(sections, names, problems, records.size(), documents.size(), counts);
    }

    /**
     * 记录里给了值、但这条实际用到的模板（含已选落款）与文件名都不引用的字段：数据给了页面上却没有，
     * 正是「法定代表人王五没印出来」那类错（dev-board#1900）。每条记录只报一次。
     */
    private static void unprinted(Map<String, String> record, String body, String fileName, String block, int r,
                                  List<String> problems) {
        Set<String> used = placeholders(body);
        if (fileName != null) used.addAll(placeholders(fileName));
        for (var e : record.entrySet()) {
            String key = e.getKey();
            if (PARTY_TYPE.equals(key) || used.contains(key) || e.getValue() == null || e.getValue().isBlank()) continue;
            String where = LangText.of("记录 " + (r + 1), "record " + (r + 1));
            String in = block == null ? LangText.of("模板", "the template")
                    : LangText.of("模板与 " + record.get(PARTY_TYPE).trim() + " 落款", "the template and the "
                    + record.get(PARTY_TYPE).trim() + " signature block");
            problems.add(where + LangText.of(
                    "：给了「" + key + "」=「" + e.getValue().trim() + "」，但" + in + "都不印它；在落款里加 {{" + key + "}}，或从记录里删掉",
                    ": \"" + key + "\" = \"" + e.getValue().trim() + "\" is given but " + in + " never print it; add {{" + key
                            + "}} to the block or drop the field"));
        }
    }

    /** 单次替换（值里的 {{…}} 不会再被展开）；缺的字段记进 missing、原样留着占位。 */
    private static String fill(String text, Map<String, String> fields, List<String> missing, boolean markdown) {
        return PLACEHOLDER.matcher(text).replaceAll(m -> {
            String key = m.group(1).trim();
            String value = fields.get(key);
            if (value == null || value.isBlank()) {
                if (!missing.contains(key)) missing.add(key);
                return Matcher.quoteReplacement(m.group());
            }
            String v = value.replaceAll("\\s*[\\r\\n]+\\s*", " ").trim();
            return Matcher.quoteReplacement(markdown ? escapeMarkdown(v) : v);
        });
    }

    /** 名称、金额里的 * _ # 等不能被当成 Markdown 排版符号吃掉：落款一个字都不能变。 */
    static String escapeMarkdown(String v) {
        StringBuilder sb = new StringBuilder(v.length());
        for (char c : v.toCharArray()) {
            if ("\\`*_[]<>|~#".indexOf(c) >= 0) sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    /** 逐条生成的文件名：不许带路径成分（项目目录围栏在落盘处还会再判一次），统一补 .docx。 */
    private static String checkedFileName(String name, String where, List<String> problems) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.contains("/") || n.contains("\\") || n.contains("..")
                || n.chars().anyMatch(c -> c < 0x20) || n.startsWith(".")) {
            problems.add(where + LangText.of("文件名「" + n + "」不合法（不能为空、不能含 / \\ .. 或控制字符）",
                    "file name \"" + n + "\" is not allowed (empty, or contains / \\ .. or control characters)"));
            return null;
        }
        if (!n.toLowerCase(java.util.Locale.ROOT).endsWith(".docx")) n += ".docx";
        if (n.matches(FileTools.REVISION_LIKE_NAME)) {
            problems.add(where + LangText.of("文件名「" + n + "」带修订类字样，新建文件不能这样命名",
                    "file name \"" + n + "\" looks like a revision copy; new files cannot be named that way"));
            return null;
        }
        return n;
    }

    private static Set<String> placeholders(String text) {
        Set<String> out = new HashSet<>();
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) out.add(m.group(1).trim());
        return out;
    }

    /** 去掉合法占位后仍有 {{ 或 }} = 写坏了的占位（跨行、嵌套、缺括号），整批拒绝。 */
    private static void rejectMalformed(String text, String what) {
        String rest = PLACEHOLDER.matcher(text).replaceAll("");
        if (rest.contains("{{") || rest.contains("}}")) {
            throw bad(what + " 里有写坏的占位符（应为同一行内的 {{字段}}）",
                    what + " contains a malformed placeholder (expected {{field}} on one line)");
        }
    }

    private static List<Map<String, String>> parseObjects(String json, String what, boolean optional) {
        if (json == null || json.isBlank()) {
            if (optional) return List.of(Map.of());
            throw bad(what + " 不能为空", what + " is required");
        }
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (Exception e) {
            throw bad(what + " 不是合法 JSON", what + " is not valid JSON");
        }
        if (root == null || !root.isArray()) throw bad(what + " 必须是 JSON 数组", what + " must be a JSON array");
        if (optional && root.isEmpty()) return List.of(Map.of());
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 0; i < root.size(); i++) {
            JsonNode item = root.get(i);
            if (!item.isObject()) throw bad(what + " 第 " + (i + 1) + " 项不是对象", what + " item " + (i + 1) + " is not an object");
            Map<String, String> fields = new LinkedHashMap<>();
            for (var it = item.fields(); it.hasNext(); ) {
                var e = it.next();
                JsonNode v = e.getValue();
                if (v.isContainerNode()) {
                    throw bad(what + " 第 " + (i + 1) + " 项的「" + e.getKey() + "」必须是文字或数字",
                            what + " item " + (i + 1) + " field \"" + e.getKey() + "\" must be text or a number");
                }
                fields.put(e.getKey().trim(), v.isNull() ? null : v.asText());
            }
            out.add(fields);
        }
        return out;
    }

    private static Map<String, String> parseBlocks(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return out;
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (Exception e) {
            throw bad("signatureBlocksJson 不是合法 JSON", "signatureBlocksJson is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw bad("signatureBlocksJson 必须是 JSON 对象（类型 → 落款）", "signatureBlocksJson must be a JSON object (type -> block)");
        }
        for (var it = root.fields(); it.hasNext(); ) {
            var e = it.next();
            if (!e.getValue().isTextual() || e.getValue().asText().isBlank()) {
                throw bad("signatureBlocksJson 的「" + e.getKey() + "」必须是非空文字", "signatureBlocksJson \"" + e.getKey() + "\" must be non-empty text");
            }
            out.put(e.getKey().trim(), e.getValue().asText());
        }
        return out;
    }

    private static JsonNode createdNode(String out) {
        if (GeneratedFileLocation.createdId(out) == null) return null;
        try {
            return JSON.readTree(out);
        } catch (Exception e) {
            return null;
        }
    }

    private static String names(ArrayNode files) {
        List<String> out = new ArrayList<>();
        files.forEach(f -> out.add(f.path("file_name").asText() + " (" + f.path("db_id").asText() + ")"));
        return out.isEmpty() ? "-" : String.join(", ", out);
    }

    private static IllegalArgumentException bad(String zh, String en) {
        return new IllegalArgumentException(LangText.of(zh, en));
    }

    private static String error(String zh, String en) {
        return "Error: " + LangText.of(zh, en);
    }
}
