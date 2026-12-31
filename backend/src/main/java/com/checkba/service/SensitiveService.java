// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.checkba.model.SensitiveType;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import com.checkba.service.sensitive.*;
import org.springframework.stereotype.Service;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.nio.file.Path;

@Service
@Slf4j
public class SensitiveService {
    public static final String VERSION = "2.6.0";
    public static final String DESCRIPTION = "本地规则脱敏：公司、中文姓名、注册地址及正文地址、统一社会信用代码、律师执业证号等自动识别，地址仅保留行政层级，支持补充词语、预览与编号替换；校验失败的证件号单独提示不处理；支持 Word、Excel、PPT；同一项目多轮共用加密映射表（同一主体同一编号），任一轮及对方改回的版本凭密码复敏；PDF 默认不可逆黑框，也可按文字层转为 DOCX 后可复敏。引擎随桌面端更新，不调用大模型。";
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.document.DocumentGeneratorSettings documentGeneratorSettings;


    public record Options(List<String> strategies, String mode, List<String> customTerms,
                          List<String> excludedTerms, String password) {
        public Options {
            strategies = strategies == null ? List.of() : List.copyOf(strategies);
            customTerms = cleanTerms(customTerms);
            excludedTerms = cleanTerms(excludedTerms);
            mode = mode == null ? "MASK" : mode;
            if (!Set.of("MASK", "TOKEN").contains(mode)) throw new IllegalArgumentException(LangText.of("未知脱敏模式", "Unknown redaction mode"));
            if (strategies.stream().anyMatch(s -> SensitiveType.fromCode(s) == null)) throw new IllegalArgumentException(LangText.of("未知脱敏策略", "Unknown redaction strategy"));
            if (strategies.isEmpty() && customTerms.isEmpty()) throw new IllegalArgumentException(LangText.of("请选择策略或填写补充敏感词", "Please select at least one strategy or enter custom sensitive terms"));
        }
        private static List<String> cleanTerms(List<String> terms) {
            if (terms == null) return List.of();
            if (terms.size() > 500) throw new IllegalArgumentException(LangText.of("词表最多500项", "Up to 500 terms allowed"));
            if (terms.stream().anyMatch(t -> t == null || t.length() > 200)) throw new IllegalArgumentException(LangText.of("单项词条最长200字符", "Each term can be at most 200 characters"));
            return terms.stream().map(String::trim).filter(t -> !t.isEmpty()).distinct().toList();
        }
    }
    /**
     * suspects：形似但校验失败的号码候选（按类型计数），面板据此提示「未处理」（dev-board C2）。
     * name：建议的副本文件名——原文件名经同一引擎处理后加「（已脱敏）/（已复敏）」；
     * path 仍是中性临时文件，重名序号由登记方按项目目录决定（dev-board#1713 #98）。
     */
    public record Result(String path, String recoveryKit, Map<String, Integer> counts,
                         Map<String, Integer> suspects, List<String> warnings, String name,
                         List<Map<String, Object>> unresolved, List<String> exposedNames) {
        public Result(String path, String recoveryKit, Map<String, Integer> counts,
                      Map<String, Integer> suspects, List<String> warnings, String name,
                      List<Map<String, Object>> unresolved) {
            this(path, recoveryKit, counts, suspects, warnings, name, unresolved, List.of());
        }
        public Result(String path, String recoveryKit, Map<String, Integer> counts,
                      Map<String, Integer> suspects, List<String> warnings, String name) {
            this(path, recoveryKit, counts, suspects, warnings, name, List.of(), List.of());
        }
    }
    /** suspectItems：疑似号码的原值与类型（去重、最多 100 条），只在本机预览里给，面板据此提供「仍然遮蔽」。 */
    public record Preview(String text, Map<String, Integer> counts,
                          Map<String, Integer> suspects, List<String> warnings, List<Map<String, String>> suspectItems) {}
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "md", "csv", "log");
    /** Office Open XML formats handled by {@link SensitiveOoxml}; all are reversible (dev-board#1897). */
    private static final Set<String> OOXML_EXTENSIONS = Set.of("docx", "xlsx", "pptx");

    public String processFile(String filePath, List<String> strategies) throws Exception {
        return processFile(filePath, new Options(strategies, "MASK", List.of(), List.of(), null)).path();
    }

    /** Compatibility for clients that send the original customWords field. */
    public String processFile(String filePath, List<String> strategies, List<String> customWords) throws Exception {
        return processFile(filePath, new Options(strategies, "MASK", customWords, List.of(), null)).path();
    }

    String maskCustomWords(String text, List<String> words) {
        List<String> clean = words == null ? List.of() : words.stream().filter(Objects::nonNull).toList();
        return new SensitiveTextEngine(List.of(), false, clean, List.of()).apply(text);
    }

    private void writeDocx(SensitiveOoxml doc, Path destination, String ext) throws Exception {
        doc.write(destination);
        if (!ext.equals("docx")) return;
        try (XWPFDocument output = new XWPFDocument(Files.newInputStream(destination))) {
            com.checkba.util.DocumentGeneratorStamp.apply(output, documentGeneratorSettings);
            try (var stream = Files.newOutputStream(destination)) { output.write(stream); }
        }
    }

    private String validateSource(Path source, boolean reversible) throws IOException {
        if (!Files.isRegularFile(source)) throw new IllegalArgumentException(LangText.of("文件不存在或不是普通文件", "File does not exist or is not a regular file"));
        if (Files.size(source) > 32 * 1024 * 1024) throw new IllegalArgumentException(LangText.of("文件超过32MB，请拆分处理", "File exceeds 32 MB; please split it before processing"));
        String ext = FileUtil.extName(source.toFile()).toLowerCase(Locale.ROOT);
        if (!TEXT_EXTENSIONS.contains(ext) && !OOXML_EXTENSIONS.contains(ext) && !ext.equals("pdf")) {
            throw new IllegalArgumentException(LangText.of("仅支持 DOCX、XLSX、PPTX、文本型 PDF 和 UTF-8 文本（txt/md/csv/log）",
                    "Only DOCX, XLSX, PPTX, text-based PDF, and UTF-8 text files (txt/md/csv/log) are supported"));
        }
        return ext;
    }

    private List<String> warnings(String ext) {
        if (ext.equals("docx")) return List.of(LangText.of(
                "处理正文、表格、页眉页脚、脚注尾注、批注文字及文本框；图片、嵌入附件、修订作者和文档属性未处理，请人工核查。字段更新可能重新带入内容。",
                "Processes body text, tables, headers/footers, footnotes/endnotes, comments, and text boxes; images, embedded attachments, revision authors, and document properties are not processed—please review manually."));
        if (ext.equals("xlsx")) return List.of(LangText.of(
                "处理单元格文字（含共享字符串）、纯数字单元格（被替换后转为文本）、公式的文字结果缓存、页眉页脚、批注与线程批注、表格列名、文本框、图表文字与嵌入的 Office 对象；工作表名称、定义名称、公式本身、数据透视缓存、数据验证列表、超链接地址、批注作者、文档属性与图片未处理，请人工核查。",
                "Processes cell text (including shared strings), plain number cells (converted to text when replaced), cached text results of formulas, headers/footers, comments and threaded comments, table column names, text boxes, chart text and embedded Office objects. Sheet names, defined names, formulas themselves, pivot caches, data validation lists, hyperlink targets, comment authors, document properties and images are not processed—please review manually."));
        if (ext.equals("pptx")) return List.of(LangText.of(
                "处理幻灯片、版式与母版、备注、批注、表格、SmartArt、图表文字、替代文字与嵌入的 Office 对象（如图表数据表）；图片、音视频、超链接地址、批注作者、文档属性与非 Office 嵌入对象未处理，请人工核查。",
                "Processes slides, layouts and masters, notes, comments, tables, SmartArt, chart text, alt text and embedded Office objects (such as chart data workbooks). Images, audio/video, hyperlink targets, comment authors, document properties and non-Office embedded objects are not processed—please review manually."));
        if (ext.equals("pdf")) return List.of(LangText.of(
                "PDF 采用不可逆黑框并移除文字层，输出不可选中文字；图片中的内容未识别，请逐页核查。",
                "PDF redaction applies irreversible black boxes and flattens the text layer into images; content inside images is not detected—please verify page by page."));
        return List.of(LangText.of(
                "规则可能漏识别或误识别；请检查预览，并补充简称、人名等敏感词。",
                "Rule-based detection may miss or over-match items; please review the preview and add abbreviations or names as custom terms."));
    }

    /**
     * Names that are ordinary words as well (方可, 明月) are not replaced everywhere; say so (dev-board#2803).
     * Only the number; the panel lists the words itself.
     */
    private static void addNamesToCheck(SensitiveTextEngine engine, List<String> messages) {
        int count = engine.namesToCheck().size();
        if (count > 0) messages.add(RedactionText.get("namesToCheck").replace("{count}", String.valueOf(count)));
    }

    private SensitiveTextEngine engine(Options options, String text) {
        return engine(options, text, null);
    }

    private SensitiveTextEngine engine(Options options, String text, SensitiveMapping mapping) {
        SensitiveTextEngine engine = new SensitiveTextEngine(options.strategies(), options.mode().equals("TOKEN"),
                options.customTerms(), options.excludedTerms(), mapping);
        engine.learn(text);
        return engine;
    }

    public Preview previewFile(String filePath, Options options) throws Exception {
        return previewFile(filePath, options, null);
    }

    /** @param mapping project mapping (a throw-away copy: preview never persists new codes) or null */
    public Preview previewFile(String filePath, Options options, SensitiveMapping mapping) throws Exception {
        Path source = Path.of(filePath);
        String ext = validateSource(source, options.mode().equals("TOKEN"));
        if (ext.equals("pdf") && options.mode().equals("TOKEN")) {
            Path docx = pdfToDocx(source);
            try {
                Preview inner = previewFile(docx.toString(), options, mapping);
                return new Preview(inner.text(), inner.counts(), inner.suspects(), pdfDocxWarnings(inner.warnings()), inner.suspectItems());
            } finally { Files.deleteIfExists(docx); }
        }
        SensitiveTextEngine engine;
        String preview;
        if (OOXML_EXTENSIONS.contains(ext)) {
            List<String> fragments = new SensitiveOoxml(source).texts();
            engine = engine(options, String.join("\n", fragments), mapping);
            preview = String.join("\n", fragments.stream().map(engine::apply).toList());
        } else if (ext.equals("pdf")) {
            try (PDDocument pdf = org.apache.pdfbox.Loader.loadPDF(source.toFile())) {
                engine = engine(options, pdfText(pdf), mapping);
                preview = scanPdf(pdf, engine).previewText.toString();
            }
        } else {
            String text = Files.readString(source, StandardCharsets.UTF_8);
            engine = engine(options, text, mapping);
            preview = engine.apply(text);
        }
        // The preview is where somebody decides to trust the result, so it says that detection can miss something.
        var messages = new ArrayList<>(TEXT_EXTENSIONS.contains(ext) ? List.<String>of() : warnings(ext));
        messages.add(RedactionText.get("readThrough"));
        if (engine.counts().isEmpty()) messages.add(LangText.of("未识别到敏感信息，不代表原文没有敏感信息。", "No sensitive items were detected; this does not guarantee the document contains none."));
        addNamesToCheck(engine, messages);
        if (preview.length() > 12000) messages.add(LangText.of("预览仅显示前12000字符，统计和实际处理覆盖全文。", "Preview shows only the first 12,000 characters; statistics and actual processing cover the full document."));
        return new Preview(preview.substring(0, Math.min(12000, preview.length())),
                engine.counts(), engine.suspects(), messages, engine.suspectItems().stream().limit(100).toList());
    }

    public Result processFile(String filePath, Options options) throws Exception {
        return processFile(filePath, options, null);
    }

    /** @param sourceName 原文件在项目里的显示名（为空时取磁盘文件名），用于生成副本名。 */
    public Result processFile(String filePath, Options options, String sourceName) throws Exception {
        return processFile(filePath, options, sourceName, null);
    }

    public Result processFile(String filePath, Options options, String sourceName, SensitiveMapping mapping) throws Exception {
        return processFile(filePath, options, sourceName, mapping, List.of());
    }

    /**
     * @param mapping        project mapping shared by every round (dev-board#1897), mutated in place:
     *                       known originals reuse their code, new ones are appended. Null = one-off codes.
     * @param containerNames matter name and ancestor folder names; checked in memory against replaced terms (dev-board#2801)
     */
    public Result processFile(String filePath, Options options, String sourceName, SensitiveMapping mapping,
                              List<String> containerNames) throws Exception {
        Path source = Path.of(filePath);
        boolean reversible = options.mode().equals("TOKEN");
        String ext = validateSource(source, reversible);
        if (reversible) SensitiveRecoveryKit.validatePassword(options.password());
        if (ext.equals("pdf") && reversible) {
            // Restorable PDF (dev-board#1897): its text layer becomes a text-only DOCX that goes through
            // the DOCX path with the same project mapping. Black boxes (MASK) stay the default for PDF.
            Path docx = pdfToDocx(source);
            try {
                String name = sourceName == null || sourceName.isBlank() ? source.getFileName().toString() : sourceName;
                Result inner = processFile(docx.toString(), options, stem(name, source) + ".docx", mapping, containerNames);
                // The redacted output belongs next to the source like every other output; only the
                // unredacted intermediate lives in the system temp dir.
                Path dest = outputPath(source, "docx", LangText.of("已脱敏", "Redacted"));
                Files.move(Path.of(inner.path()), dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return new Result(dest.toString(), inner.recoveryKit(), inner.counts(), inner.suspects(),
                        pdfDocxWarnings(inner.warnings()), inner.name(), inner.unresolved(), inner.exposedNames());
            } finally { Files.deleteIfExists(docx); }
        }
        SensitiveOoxml doc = OOXML_EXTENSIONS.contains(ext) ? new SensitiveOoxml(source) : null;
        String text = doc != null ? String.join("\n", doc.texts()) : ext.equals("pdf") ? "" : Files.readString(source, StandardCharsets.UTF_8);
        SensitiveTextEngine engine = engine(options, text, mapping);
        Path dest = outputPath(source, ext, LangText.of("已脱敏", "Redacted"));
        try {
            if (doc != null) { doc.transform(engine::edits, engine::partReplacement); writeDocx(doc, dest, ext); }
            else if (ext.equals("pdf")) processPdf(source.toFile(), dest.toFile(), engine);
            else Files.writeString(dest, engine.apply(text), StandardCharsets.UTF_8);
            Map<String, Integer> counts = engine.counts();
            // 文件名与正文同一引擎、同一编号表，复敏时按同一份映射还原；统计只算正文。
            String stem = stem(sourceName, source);
            var nameEdits = engine.edits(stem);
            boolean neutral = engine.leavesPartOfAName(stem, nameEdits);
            String name = outputName(neutral ? LangText.of("文件", "File") : SensitiveTextEngine.apply(stem, nameEdits), LangText.of("（已脱敏）", " (Redacted)"), ext);
            String kit = reversible && !engine.recovery().isEmpty() ? SensitiveRecoveryKit.encrypt(engine.recovery(), options.password()) : "";
            var messages = new ArrayList<>(warnings(ext));
            if (doc != null) messages.addAll(embeddedWarnings(doc));
            if (counts.isEmpty()) messages.add(LangText.of("未识别到敏感信息，本次没有替换任何内容。", "No sensitive items were detected; no content was replaced."));
            addNamesToCheck(engine, messages);
            if (neutral) messages.add(LangText.of("原文件名里含有已隐去的名称或其简称，副本已改用中性的文件名。", "The original file name contained a hidden name or part of one, so the copy was given a neutral file name."));
            List<String> exposedNames = containerNames == null ? List.of() : containerNames.stream()
                    .filter(Objects::nonNull).map(String::trim).filter(n -> !n.isEmpty())
                    .filter(engine::mentionsReplaced).distinct().toList();
            return new Result(dest.toString(), kit, counts, engine.suspects(), messages, name, List.of(), exposedNames);
        } catch (Exception e) { Files.deleteIfExists(dest); throw e; }
    }

    public Result restoreFile(String filePath, String recoveryKit, String password) throws Exception {
        return restoreFile(filePath, recoveryKit, password, null);
    }

    public Result restoreFile(String filePath, String recoveryKit, String password, String sourceName) throws Exception {
        return restoreFile(filePath, SensitiveRecoveryKit.decrypt(recoveryKit, password), sourceName);
    }

    /**
     * Restores any round (dev-board#1897), including a version the counterparty edited: Word text is
     * split at tracked-change edges so a placeholder inside an insertion/deletion is restored inside
     * that same mark. Placeholders that stay behind (unknown, split across marks, or damaged) are
     * reported in {@link Result#unresolved()} — they contain no original text.
     *
     * @param recovery token → original, from the file's own kit and/or the project mapping
     */
    public Result restoreFile(String filePath, Map<String, String> recovery, String sourceName) throws Exception {
        Path source = Path.of(filePath);
        String ext = validateSource(source, true);
        if (ext.equals("pdf")) throw new IllegalArgumentException(LangText.of("PDF 黑框脱敏不可复敏；可复敏的 PDF 脱敏结果是 DOCX，请选择那份 DOCX", "PDF black-box redaction is irreversible; a restorable PDF redaction is saved as DOCX—select that DOCX"));
        SensitiveOoxml doc = OOXML_EXTENSIONS.contains(ext) ? new SensitiveOoxml(source, true) : null;
        String text = doc == null ? Files.readString(source, StandardCharsets.UTF_8) : null;
        int[] restored = {0};
        java.util.function.Function<String, List<SensitiveTextEngine.Edit>> transform = value -> {
            var edits = SensitiveTextEngine.restoreEdits(value, recovery);
            restored[0] += edits.size();
            return edits;
        };
        String result = null;
        // Report from the text BEFORE restore: it holds no restored originals, so nothing in the
        // report can echo one back (CEO review #1880 item 1).
        List<Map<String, Object>> unresolved = unresolved(doc == null
                ? List.of(new SensitiveOoxml.ParagraphFragments("", List.of(text))) : doc.paragraphFragments(), recovery);
        if (doc == null) result = SensitiveTextEngine.apply(text, transform.apply(text));
        else doc.transform(transform);
        if (restored[0] == 0) throw new IllegalArgumentException(LangText.of("没有找到与该复敏文件匹配的编号；请核对文件，星号、黑框及被改写的编号无法还原", "No matching tokens found for this recovery kit; asterisk masks, black boxes, and modified tokens cannot be restored"));
        Path dest = outputPath(source, ext, LangText.of("已复敏", "Restored"));
        try {
            if (doc != null) writeDocx(doc, dest, ext); else Files.writeString(dest, result, StandardCharsets.UTF_8);
            var messages = new ArrayList<String>();
            messages.add(LangText.of("仅恢复原样保留的编号；已删除或被改写的编号无法还原。复敏后的文件含原始敏感信息。", "Only intact tokens are restored; deleted or modified tokens cannot be recovered. The restored file contains original sensitive data."));
            int unknown = unresolved.stream().filter(u -> "unknown".equals(u.get("reason"))).mapToInt(u -> (Integer) u.get("count")).sum();
            int broken = unresolved.stream().filter(u -> !"unknown".equals(u.get("reason"))).mapToInt(u -> (Integer) u.get("count")).sum();
            if (unknown > 0) messages.add(LangText.of("另有" + unknown + "个编号不属于此复敏文件，已保留原样。", unknown + " token(s) did not belong to this recovery kit and were left unchanged."));
            if (broken > 0) messages.add(LangText.of(broken + "处编号被修订标记或编辑拆开、改动，未能还原，已原样保留，请逐项核查。",
                    broken + " placeholder(s) were split or edited (tracked changes or typing) and could not be restored; they were left unchanged—please review each one."));
            if (doc != null) messages.addAll(embeddedWarnings(doc));
            String stem = REDACTED_SUFFIX.matcher(stem(sourceName, source)).replaceFirst("");
            String name = outputName(SensitiveTextEngine.apply(stem, SensitiveTextEngine.restoreEdits(stem, recovery)),
                    LangText.of("（已复敏）", " (Restored)"), ext);
            return new Result(dest.toString(), "", Map.of("RESTORED", restored[0]), Map.of(), messages, name, unresolved);
        } catch (Exception e) { Files.deleteIfExists(dest); throw e; }
    }

    private static List<String> embeddedWarnings(SensitiveOoxml doc) {
        int skipped = doc.skippedEmbeddings().size();
        return skipped == 0 ? List.of() : List.of(LangText.of(skipped + "个嵌入对象无法打开，未处理，请人工核查。",
                skipped + " embedded object(s) could not be opened and were not processed; please review manually."));
    }

    /**
     * Placeholders a restore leaves behind, computed on the pre-restore text: {@code split} (a known
     * token that crosses a run/revision fragment edge), {@code unknown} (another project's token),
     * {@code damaged} (a piece of one of this project's tokens). Damaged pieces are matched only as
     * "[[" + known label + number + "_" + scope + "]]" fragments, never by reaching into nearby text.
     * At most 100 rows, grouped by placeholder + location.
     */
    static List<Map<String, Object>> unresolved(List<SensitiveOoxml.ParagraphFragments> paragraphs, Map<String, String> recovery) {
        Set<String> scopes = new HashSet<>();
        for (String token : recovery.keySet()) scopes.add(token.substring(token.length() - 14, token.length() - 2));
        java.util.regex.Pattern damaged = null;
        if (!scopes.isEmpty()) {
            String labels = SensitiveMapping.labels(recovery.keySet()).stream().map(java.util.regex.Pattern::quote)
                    .reduce((a, b) -> a + "|" + b).orElse("(?!)");
            String number = "\\d{1,6}(?:-\\d{1,4})?#?"; // '#': number-origin marker
            String scope = "(?:" + String.join("|", scopes) + ")";
            damaged = java.util.regex.Pattern.compile(
                    "\\[{0,2}(?:(?:" + labels + ")" + number + "|" + number + ")?_" + scope + "\\]{0,2}"
                    + "|\\[\\[(?:" + labels + ")" + number + "(?:_[0-9a-f]{0,11})?(?![0-9a-f\\]_#])"
                    + "|\\[\\[(?:" + labels + ")(?!\\d)");
        }
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (var paragraph : paragraphs) {
            String text = String.join("", paragraph.fragments());
            BitSet edges = new BitSet();
            int at = 0;
            for (String fragment : paragraph.fragments()) { at += fragment.length(); edges.set(at); }
            BitSet covered = new BitSet();
            var token = SensitiveTextEngine.TOKEN.matcher(text);
            while (token.find()) {
                String found = token.group();
                String scope = found.substring(found.length() - 14, found.length() - 2);
                if (recovery.containsKey(SensitiveTextEngine.canonical(found))) {
                    covered.set(token.start(), token.end());
                    int edge = edges.nextSetBit(token.start() + 1);
                    if (edge >= 0 && edge < token.end()) addUnresolved(rows, found, "split", paragraph.part());
                } else if (!scopes.contains(scope)) {
                    covered.set(token.start(), token.end());
                    addUnresolved(rows, found, "unknown", paragraph.part());
                }
            }
            if (damaged == null) continue;
            var piece = damaged.matcher(text);
            while (piece.find()) {
                if (piece.group().isEmpty()) continue;
                int next = covered.nextSetBit(piece.start());
                if (next >= 0 && next < piece.end()) continue;
                addUnresolved(rows, piece.group(), "damaged", paragraph.part());
            }
        }
        return rows.values().stream().limit(100).toList();
    }

    private static void addUnresolved(Map<String, Map<String, Object>> rows, String placeholder, String reason, String part) {
        String location = location(part);
        rows.computeIfAbsent(placeholder + "\u0000" + location, k -> new LinkedHashMap<>(Map.of(
                "placeholder", placeholder, "reason", reason, "location", location, "count", 0)))
                .merge("count", 1, (a, b) -> (Integer) a + (Integer) b);
    }

    /** Human-readable part name for the unresolved report. */
    static String location(String part) {
        int bang = part.indexOf('!');
        if (bang >= 0) return LangText.of("嵌入对象", "Embedded object") + " › " + location(part.substring(bang + 1));
        var number = java.util.regex.Pattern.compile("(\\d+)\\.xml$").matcher(part);
        String n = number.find() ? number.group(1) : "";
        if (part.isEmpty()) return LangText.of("正文", "Body");
        if (part.startsWith("ppt/slides/")) return LangText.of("第" + n + "张幻灯片", "Slide " + n);
        if (part.startsWith("ppt/notesSlides/")) return LangText.of("备注 " + n, "Notes " + n);
        if (part.startsWith("xl/worksheets/")) return LangText.of("工作表 " + n, "Sheet " + n);
        if (part.equals("xl/sharedStrings.xml")) return LangText.of("单元格", "Cells");
        if (part.contains("comment") || part.contains("Comment")) return LangText.of("批注", "Comments");
        if (part.contains("/charts/")) return LangText.of("图表", "Chart");
        if (part.contains("header")) return LangText.of("页眉", "Header");
        if (part.contains("footer")) return LangText.of("页脚", "Footer");
        if (part.contains("footnotes")) return LangText.of("脚注", "Footnotes");
        if (part.contains("endnotes")) return LangText.of("尾注", "Endnotes");
        if (part.startsWith("ppt/slideLayouts/") || part.startsWith("ppt/slideMasters/")) return LangText.of("版式/母版", "Layout/master");
        if (part.equals("word/document.xml")) return LangText.of("正文", "Body");
        return LangText.of("其他部分", "Other part");
    }

    private Path outputPath(Path source, String ext, String prefix) throws IOException {
        // The temporary file stays neutral; the display name comes from outputName (redacted source name).
        // The leading dot keeps the folder check from registering it before it has its final name (dev-board#3044).
        return Files.createTempFile(source.toAbsolutePath().getParent(), ".[" + prefix + "]-", "." + ext);
    }

    /** 上次处理加的后缀（含登记时的重名序号），复敏时去掉再加「（已复敏）」。 */
    private static final java.util.regex.Pattern REDACTED_SUFFIX =
            java.util.regex.Pattern.compile("(?:（已脱敏）| \\(Redacted\\))(?: \\(\\d+\\))?$");

    private static String stem(String sourceName, Path source) {
        String name = sourceName == null || sourceName.isBlank() ? source.getFileName().toString() : sourceName.strip();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** 留出「 (n)」序号与「.awd-recovery」的余量，整名不超过常见文件系统的 255 字节。 */
    static String outputName(String stem, String suffix, String ext) {
        String clean = stem.replace('*', '＊').replaceAll("[\\\\/:?\"<>|\\p{Cntrl}]", "_");
        int budget = 255 - (suffix + "." + ext + " (999).awd-recovery").getBytes(StandardCharsets.UTF_8).length;
        while (clean.getBytes(StandardCharsets.UTF_8).length > budget) {
            clean = clean.substring(0, clean.offsetByCodePoints(clean.length(), -1));
        }
        return clean + suffix + "." + ext;
    }

    /** The first warning of a DOCX result describes DOCX parts; for a converted PDF say what the conversion keeps. */
    private static List<String> pdfDocxWarnings(List<String> docxWarnings) {
        List<String> messages = new ArrayList<>();
        messages.add(LangText.of(
                "PDF 已按文字层转为仅含文字的 DOCX 后脱敏，可用密码复敏；版式、字体、图片、表格框线、页眉页脚位置与批注不保留，扫描页不支持。需要保留原版式请用黑框方式（不可复敏）。",
                "The PDF's text layer was converted into a text-only DOCX and redacted, so it can be restored with the password. Layout, fonts, images, table borders, header/footer placement and annotations are not kept, and scanned pages are not supported. To keep the original layout, use black boxes (not restorable)."));
        messages.addAll(docxWarnings.subList(Math.min(1, docxWarnings.size()), docxWarnings.size()));
        return messages;
    }

    private static IllegalArgumentException pdfTooLarge() {
        return new IllegalArgumentException(LangText.of(
                "PDF 超过 " + maxPdfDocxPages + " 页或文字超过 " + (maxPdfDocxChars / 10000) + " 万字，无法转为可复敏的 DOCX；请拆分 PDF 后再处理，或改用黑框方式",
                "The PDF has more than " + maxPdfDocxPages + " pages or " + maxPdfDocxChars + " characters, so it cannot be converted to a restorable DOCX. Split the PDF first, or use black boxes."));
    }

    /** One paragraph per extracted line, each page after the first starting on a new page. */
    /** Upper bounds for the PDF → DOCX conversion (checked before any DOCX is built). */
    static int maxPdfDocxPages = 500;
    static int maxPdfDocxChars = 2_000_000;

    /**
     * The unredacted intermediate is written to the system temp dir (owner-only on POSIX), never into
     * the project folder where a file watcher or sync could pick it up; the caller deletes it in finally.
     */
    Path pdfToDocx(Path pdf) throws Exception {
        List<String> pages;
        try (PDDocument document = org.apache.pdfbox.Loader.loadPDF(pdf.toFile())) {
            if (document.getNumberOfPages() > maxPdfDocxPages) throw pdfTooLarge();
            pages = pdfPages(document);
        }
        long chars = 0;
        for (String page : pages) chars += page.length();
        if (chars > maxPdfDocxChars) throw pdfTooLarge();
        Path docx = Files.createTempFile("awd-pdf-text-", ".docx");
        try (XWPFDocument out = com.checkba.util.DocxDefaults.apply(new XWPFDocument()); var stream = Files.newOutputStream(docx)) {
            for (int page = 0; page < pages.size(); page++) {
                String[] lines = pages.get(page).replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]", "").split("\\r?\\n");
                for (int i = 0; i < lines.length; i++) {
                    var paragraph = out.createParagraph();
                    if (page > 0 && i == 0) paragraph.setPageBreak(true);
                    paragraph.createRun().setText(lines[i]);
                }
            }
            com.checkba.util.DocumentGeneratorStamp.clearLibraryAuthor(out);
            out.write(stream);
        } catch (Exception e) {
            Files.deleteIfExists(docx);
            throw e;
        }
        return docx;
    }

    private String pdfText(PDDocument document) throws IOException {
        StringBuilder text = new StringBuilder();
        for (String page : pdfPages(document)) text.append(page).append('\n');
        return text.toString();
    }

    private List<String> pdfPages(PDDocument document) throws IOException {
        if (document.isEncrypted()) throw new IllegalArgumentException(LangText.of("请先解除 PDF 密码保护", "Please remove password protection from the PDF first"));
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setSortByPosition(true);
        List<String> pages = new ArrayList<>();
        for (int page = 1; page <= document.getNumberOfPages(); page++) {
            PDPage pdfPage = document.getPage(page - 1);
            PDRectangle crop = pdfPage.getCropBox(), media = pdfPage.getMediaBox();
            if (pdfPage.getRotation() != 0 || pdfPage.getUserUnit() != 1f
                    || crop.getLowerLeftX() != 0 || crop.getLowerLeftY() != 0
                    || media.getLowerLeftX() != 0 || media.getLowerLeftY() != 0
                    || crop.getWidth() != media.getWidth() || crop.getHeight() != media.getHeight()) {
                throw new IllegalArgumentException(LangText.of(
                        "PDF 第" + page + "页存在旋转或特殊页面坐标，请先规范页面或转为 DOCX/文本后处理",
                        "PDF page " + page + " has page rotation or non-standard coordinates; please normalize the page or convert to DOCX/text first"));
            }
            stripper.setStartPage(page); stripper.setEndPage(page);
            String pageText = stripper.getText(document);
            if (pageText.isBlank()) throw new IllegalArgumentException(LangText.of(
                    "PDF 第" + page + "页无可识别文字；扫描页或空白页请先人工核查，不能直接自动脱敏",
                    "PDF page " + page + " has no extractable text; scanned or blank pages require manual review and cannot be auto-redacted"));
            pages.add(pageText);
        }
        return pages;
    }

    private void processPdf(File src, File dest, SensitiveTextEngine engine) throws IOException {
        try (PDDocument document = org.apache.pdfbox.Loader.loadPDF(src)) {
            // 1. Scan doc to find redaction areas (page by page, so coordinates map to the right page)
            engine.learn(pdfText(document));
            List<RedactionArea> areas = computeRedactionAreas(document, engine);

            // 2. Draw black rectangles
            for (RedactionArea area : areas) {
                PDPage page = document.getPage(area.pageIndex);
                try (PDPageContentStream contentStream = new PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                    contentStream.setNonStrokingColor(0f, 0f, 0f); // Black
                    // Adjust height? PDF coordinates are bottom-up usually, but TextPosition gives specific usage.
                    // TextPosition.getY() is usually from top-left in PDFTextStripper (yDirAdj). 
                    // Let's verify: In PDFTextStripper, 'y' is usually top-down. 
                    // But PDPageContentStream uses PDF user space (usually bottom-up).
                    // We need to flip Y. 
                    // PDRectangle mediaBox = page.getMediaBox();
                    // float y = mediaBox.getHeight() - area.y - area.height; // Logic depends on stripper config.
                    
                    // Actually, let's look at SensitiveTextStripper implementation below.
                    // It will store raw Y (top-down) from TextPosition? No, it stores TextPosition values.
                    
                    contentStream.addRect(area.x, area.y, area.width, area.height);
                    contentStream.fill();
                }
            }
            
            // 3. 真删文字层：把已画黑框的每一页栅格化为图片并重建 PDF，移除底层可提取的文字对象。
            //    此前仅在文字上叠加黑框，接收方复制/文本提取仍可还原原文——脱敏形同虚设。
            //    权衡：输出为图片型 PDF（体积更大、正文不可再选中），换取"敏感文字不可提取"的安全保证。
            PDFRenderer renderer = new PDFRenderer(document);
            try (PDDocument flattened = new PDDocument()) {
                for (int i = 0; i < document.getNumberOfPages(); i++) {
                    PDRectangle mediaBox = document.getPage(i).getMediaBox();
                    BufferedImage image = renderer.renderImageWithDPI(i, 150, ImageType.RGB);
                    PDPage newPage = new PDPage(mediaBox);
                    flattened.addPage(newPage);
                    PDImageXObject xImage = LosslessFactory.createFromImage(flattened, image);
                    try (PDPageContentStream cs = new PDPageContentStream(flattened, newPage)) {
                        cs.drawImage(xImage, 0, 0, mediaBox.getWidth(), mediaBox.getHeight());
                    }
                }
                flattened.save(dest);
            }
        }
    }

    /**
     * 扫描 PDF 全文，返回命中敏感策略的黑框区域列表；按页处理，保证坐标落在正确的页。
     * 包可见（而非 private）：测试需要直接断言命中了哪些区域——脱敏后文字层会被栅格化抹掉，
     * 无法再靠"提取输出文本"这种黑盒方式验证是否真的画上了黑框（详见 SensitiveTextStripper 内的取舍说明）。
     */
    List<RedactionArea> computeRedactionAreas(PDDocument document, List<String> strategies) throws IOException {
        return computeRedactionAreas(document, new SensitiveTextEngine(strategies, false, List.of(), List.of()));
    }

    List<RedactionArea> computeRedactionAreas(PDDocument document, List<String> strategies, List<String> words) throws IOException {
        return computeRedactionAreas(document, new SensitiveTextEngine(strategies, false, words, List.of()));
    }

    private List<RedactionArea> computeRedactionAreas(PDDocument document, SensitiveTextEngine engine) throws IOException {
        return scanPdf(document, engine).getRedactionAreas();
    }

    private SensitiveTextStripper scanPdf(PDDocument document, SensitiveTextEngine engine) throws IOException {
        SensitiveTextStripper stripper = new SensitiveTextStripper(engine);
        stripper.setSortByPosition(true);
        int totalPages = document.getNumberOfPages();
        for (int i = 0; i < totalPages; i++) {
            int pageIndex = i + 1; // 1-based for stripper
            stripper.setStartPage(pageIndex);
            stripper.setEndPage(pageIndex);
            stripper.currentPdfPageIndex = i;
            stripper.getText(document); // This triggers writeString logic, accumulating into the page buffer
            stripper.finishPage(); // 整页文本收集完毕，统一匹配、求黑框，并清空缓冲避免跨页串号
        }
        return stripper;
    }

    // Inner class for coordinate extraction
    static class RedactionArea {
        int pageIndex;
        float x, y, width, height;

        public RedactionArea(int pageIndex, float x, float y, float width, float height) {
            this.pageIndex = pageIndex;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }
    }

    private class SensitiveTextStripper extends PDFTextStripper {
        private final SensitiveTextEngine engine;
        private final List<RedactionArea> redactionAreas = new ArrayList<>();
        public int currentPdfPageIndex = 0;

        // 整页累积缓冲：PDFBox 按"词/行"把文字拆成多次 writeString 回调喂进来（同一视觉行也可能因换行、
        // 分栏等原因被拆成多次回调，注释里举的 "138"/"0013" 就是这种片段）。若只在单次回调内做正则匹配，
        // 被拆开的敏感串永远凑不齐、永远命中不了。这里不在 writeString 里匹配，只积累"整页文本 + 逐字符
        // 位置"，等一页收完后在 finishPage() 里对整页文本统一匹配，再把命中区间映射回 TextPosition 求黑框。
        /** 基线 Y 相差超过它就算换行了（单位与 TextPosition 一致，磅）。 */
        private static final float LINE_TOLERANCE = 2.0f;

        private final StringBuilder pageText = new StringBuilder();
        private final List<TextPosition> pagePositions = new ArrayList<>();
        private final BitSet separators = new BitSet();
        private final StringBuilder previewText = new StringBuilder();
        // Preserve the existing split-phone behavior without concatenating whole
        // lines (which turns two complete phones into an unrecognizable 22 digits).
        private static final java.util.regex.Pattern SPLIT_PHONE = java.util.regex.Pattern.compile(
                "(?<![0-9])1[3-9](?:\\n?[0-9]){9}(?![0-9])");

        public SensitiveTextStripper(SensitiveTextEngine engine) throws IOException {
            super();
            this.engine = engine;
        }

        public List<RedactionArea> getRedactionAreas() {
            return redactionAreas;
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
            if (StrUtil.isEmpty(text)) return;

            if (text.length() != textPositions.size()) {
                // 极少数情况（连字/组合字符等）字符数与位置数对不上，没法为这个片段建立可靠的
                // 字符->坐标映射。不静默丢弃：打日志留痕，并用 null 占位保持下标对齐——匹配阶段一旦
                // 命中区间落在 null 占位上，就如实判定"这次命中没能画框"而不是瞎猜一个位置画错框。
                log.warn("PDF脱敏：第{}页出现字符数({})与位置数({})不一致的文本片段，该片段可能无法精确定位黑框",
                        currentPdfPageIndex + 1, text.length(), textPositions.size());
                pageText.append(text);
                for (int i = 0; i < text.length(); i++) {
                    pagePositions.add(null);
                }
                return;
            }

            pageText.append(text);
            pagePositions.addAll(textPositions);
        }

        @Override
        protected void writeLineSeparator() { appendSeparator('\n'); }

        @Override
        protected void writeWordSeparator() { appendSeparator(' '); }

        @Override
        protected void writeParagraphSeparator() { appendSeparator('\n'); }

        private void appendSeparator(char value) {
            if (pageText.isEmpty() || (value == '\n' && pageText.charAt(pageText.length() - 1) == '\n')) return;
            separators.set(pageText.length());
            pageText.append(value);
            pagePositions.add(null);
        }

        void finishPage() {
            var splitPhones = SPLIT_PHONE.matcher(pageText).results()
                    .filter(match -> match.group().contains("\n")).toList();
            for (int i = splitPhones.size() - 1; i >= 0; i--) {
                var match = splitPhones.get(i);
                String joined = match.group().replace("\n", "");
                if (!engine.accepts("PHONE", joined) || !SensitiveType.PHONE.getPattern().matcher(joined).matches()) continue;
                for (int at = match.end() - 1; at >= match.start(); at--) {
                    if (pageText.charAt(at) != '\n' || !separators.get(at)) continue;
                    pageText.deleteCharAt(at);
                    pagePositions.remove(at);
                    for (int k = at; k < pageText.length(); k++) separators.set(k, separators.get(k + 1));
                    separators.clear(pageText.length());
                }
            }
            String text = pageText.toString();
            var edits = engine.edits(text);
            for (var edit : edits) addRedactionArea(edit.start(), edit.end());
            previewText.append(SensitiveTextEngine.apply(text, edits)).append('\n');
            pageText.setLength(0);
            pagePositions.clear();
            separators.clear();
        }

        private void addRedactionArea(int start, int end) {
            if (start < 0 || end > pagePositions.size() || start >= end) {
                log.warn("PDF脱敏：第{}页命中{}但匹配区间越界（start={}, end={}, size={}），跳过画框",
                        currentPdfPageIndex + 1, "敏感信息", start, end, pagePositions.size());
                return;
            }

            // **按行分段画框**：命中区间可能跨行（整页累积匹配的代价），而一个横跨两行的
            // 包围盒会把两行之间、左右两侧的全部内容一起涂黑——那是把无关正文毁掉，
            // 比漏盖更糟。所以先按基线把命中字符切成若干段，每段各画一个框。
            List<Integer> segmentStarts = new ArrayList<>();
            List<Integer> segmentEnds = new ArrayList<>();
            int segStart = start;
            Float lineY = null;
            for (int k = start; k < end; k++) {
                TextPosition tp = pagePositions.get(k);
                if (tp == null && separators.get(k)) {
                    if (segStart < k) {
                        segmentStarts.add(segStart);
                        segmentEnds.add(k);
                    }
                    segStart = k + 1;
                    lineY = null;
                    continue;
                }
                if (tp == null) {
                    // 该字符缺少可靠坐标（字符数/位置数不一致的片段），不能猜一个位置去画框——
                    // 如实记为"这次命中没能画框"，避免出现"看起来已脱敏、实则未覆盖"的假阳性。
                    log.warn("PDF脱敏：第{}页命中{}但命中区间内存在无法映射坐标的字符，跳过画框（原文可能未被遮盖，请人工核查）",
                            currentPdfPageIndex + 1, "敏感信息");
                    throw new IllegalArgumentException(LangText.of("PDF 文字坐标无法可靠定位，请改用文本或 DOCX 处理", "PDF text coordinates cannot be reliably located; please use text or DOCX instead"));
                }
                if (tp.getDir() != 0f) throw new IllegalArgumentException(LangText.of("PDF 命中旋转文字，无法可靠遮蔽，请转为 DOCX/文本后处理", "PDF contains rotated text that cannot be reliably masked; please convert to DOCX/text first"));
                float y = tp.getYDirAdj();
                if (lineY == null) {
                    lineY = y;
                } else if (Math.abs(y - lineY) > LINE_TOLERANCE) {
                    segmentStarts.add(segStart);
                    segmentEnds.add(k);
                    segStart = k;
                    lineY = y;
                }
            }
            if (segStart < end) {
                segmentStarts.add(segStart);
                segmentEnds.add(end);
            }

            for (int s = 0; s < segmentStarts.size(); s++) {
                addSingleLineArea(segmentStarts.get(s), segmentEnds.get(s));
            }
        }

        /** 同一行内的一段命中字符 -> 一个黑框。 */
        private void addSingleLineArea(int start, int end) {
            // TextPosition.getYDirAdj() 是从页面顶部往下算的基线 Y，PDPageContentStream 画矩形要用
            // PDF 用户空间（从底部往上）的坐标，所以要用 pageHeight 翻转过来。
            float minX = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE;
            float maxY = -Float.MAX_VALUE;
            for (int k = start; k < end; k++) {
                TextPosition tp = pagePositions.get(k);
                float x = tp.getXDirAdj();
                float w = tp.getWidthDirAdj();
                float yBottom = tp.getPageHeight() - tp.getYDirAdj(); // 翻转为 PDF 底部起算坐标
                float ascent = tp.getHeightDir();
                float descent = 0;
                var descriptor = tp.getFont() == null ? null : tp.getFont().getFontDescriptor();
                if (descriptor != null) {
                    float scale = tp.getTextMatrix().getScalingFactorY() / 1000f;
                    ascent = Math.max(ascent, descriptor.getAscent() * scale);
                    descent = Math.min(0, descriptor.getDescent() * scale);
                }
                if (x < minX) minX = x;
                if (x + w > maxX) maxX = x + w;
                if (yBottom + descent < minY) minY = yBottom + descent;
                if (yBottom + ascent > maxY) maxY = yBottom + ascent;
            }
            // 用真实的包围盒（minX~maxX）而不是"逐字宽度求和"：同一行内命中区间可能跨越词间距，
            // 求和会得到与实际视觉跨度对不上的宽度，导致黑框覆盖不全。
            // Include descenders below the baseline and a half-point antialiasing fringe.
            // Keep the margin small so one line does not cover its neighbours.
            float padding = 0.5f;
            redactionAreas.add(new RedactionArea(currentPdfPageIndex, minX, minY - padding,
                    maxX - minX, maxY - minY + 2 * padding));
        }
    }

    String replaceSensitiveData(String content, String strategyCode) {
        if (StrUtil.isEmpty(content)) return content;
        SensitiveTextEngine engine = new SensitiveTextEngine(List.of(strategyCode), false, List.of(), List.of());
        engine.learn(content);
        return engine.apply(content);
    }
}
