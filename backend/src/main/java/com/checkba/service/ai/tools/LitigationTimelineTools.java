// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.LitigationVisualService;
import com.checkba.service.file.ProjectFileTextExtractor;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xwpf.usermodel.ParagraphAlignment;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 时间轴大师（mqc-timeline-master，vendor 见 litviz/UPSTREAM.md）的工具面。
 *
 * <p>与 {@link LitigationVisualTools}（重画引擎）的分工沿用上游：**重画吃现成的
 * 语义地图，时间轴大师直接吃原始材料**。这条管线是分段的、以工作目录为状态的：
 * 代码步读写 state.json，模型步产出四份 JSON（verdicts/parts/skeleton/items），
 * 中间穿插最多五轮用户勾选（材料/时间段/风格/取材/标红）。
 *
 * <p>三条不许绕的结构约束：
 * <ul>
 * <li><b>一个会话一个工作目录。</b>管线全部状态文件是 cwd 下的固定文件名，
 *     并发共用一个目录就是互相踩踏。目录由本类管理（LRU 封顶，挤出即删），
 *     模型看不到路径、也不需要看到。</li>
 * <li><b>模型产出一律走 modelFilesJson 参数提交</b>，由本类写进工作目录。
 *     不要让模型用 write_file 落项目文件——与 v1 语义地图同一条教训。</li>
 * <li><b>材料先由 Java 侧转成 UTF-8 文本。</b>上游 read_source 只认 UTF-8 文本与
 *     python-docx（打包运行时没有），Tika 抽取是我们已有的能力；扫描件让模型先走
 *     OCR 工具出文字版再进管线——正合上游 ADR 0002「转写稿作为材料」。</li>
 * </ul>
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class LitigationTimelineTools implements AgentToolComponent {

    /** 企业洁净版不含诉讼可视化（litviz 为 AGPL-3.0-only）：整组不下发给模型（dev-board#1941）。 */
    @Override
    public boolean isAvailable() {
        return !com.checkba.service.pack.BuildProfile.excludesPlugin("litigation-visual");
    }

    // 文档 Generator 元数据（可溯源性设计规范附录 B4）：只写 docProps/app.xml 的
    // Application，不含任何用户身份。required = false 是给手工 new 出来的单测留的口子。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.document.DocumentGeneratorSettings documentGeneratorSettings;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LitigationTimelineTools.class);

    /** 模型可提交的文件名白名单——管线认识的那几份，别的名字一律拒收。 */
    private static final Set<String> MODEL_FILES = Set.of(
            "verdicts.json", "parts.json", "skeleton.json", "items.json",
            "lane_labels.json", "lane_sides.json", "lane_relations.json", "image_docs.json");

    /** litigation_timeline_step 可驱动的阶段。read/render 各有专职工具，不在此列。 */
    private static final Set<String> STEP_STAGES = Set.of(
            "pick", "span", "style", "formats", "scope", "offer", "budget", "capacity",
            "title", "mark", "ack", "next", "steps", "shape");

    /**
     * 句子清单的总字符上限。verdicts 要求逐句判定、一句不漏，所以句子必须全量
     * 给到模型；超过这个量的材料在一轮上下文里也判不好，不如明确要求缩小范围。
     */
    private static final int MAX_SENTENCE_CHARS = 80_000;

    /** 一次时间轴会话：工作目录 + 渲染序号 + 幂等指纹。 */
    static final class Session {
        Path workdir;
        int renderSeq;
        String lastRenderFingerprint;
        String lastRenderNote;
    }

    /**
     * conversationId → 会话。LRU 封顶：工作目录是真实磁盘占用，被挤出去的连目录
     * 一起删。32 个并发时间轴会话已远超真实使用。
     */
    private static final Map<String, Session> SESSIONS = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                    if (size() > 32) {
                        deleteTreeQuietly(eldest.getValue().workdir);
                        return true;
                    }
                    return false;
                }
            });

    private final LitigationVisualService litviz;
    private final com.checkba.service.ai.LitigationPngService pngService;
    /**
     * 统一抽取器（dev-board#1065 T-24）：与 extract_file_text 同一条路由——图片与扫描件自动 OCR、
     * 结果落库缓存。此前这里直接用 DocumentTextService，扫描件一律抽不出字，只能把模型指去
     * pdf_to_word 自己转（那是桌面端专属工具，别的会话里根本看不见）。
     */
    private final ProjectFileTextExtractor textExtractor;
    private final ProjectFileRepository projectFileRepository;
    private final ProjectFileService projectFileService;
    private final EditorBridgeService editorBridgeService;
    private final LitigationVisualTools visualTools;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    // ==================== 开始：读材料 ====================

    // 管线前置步骤跟随收尾工具声明 LOWA（dev-board#1065 T-10）：这条管线的交付物由
    // litigation_timeline_render 产出，而它声明了 requiresHost = LOWA；前置步骤在 Office / none 会话里
    // 可见的话，模型会陪用户走完几轮确认，走到最后一步才发现出不了图。
    @ToolMeta(displayName = "读入时间轴材料", category = "litigation-visual",
            requiresHost = ToolMeta.Host.LOWA)
    @Tool("Start the timeline-master pipeline: turn raw case materials (judgment, complaint, "
            + "defence, contracts, evidence lists, bank statements, chat logs...) into a faithful "
            + "case timeline. Pass the project file IDs of the materials (comma separated; a folder "
            + "ID expands to its direct children). This tool extracts their text, feeds the "
            + "deterministic pipeline, and returns the NUMBERED sentence list you will later judge "
            + "sentence by sentence. Images and scanned PDFs are OCR'd automatically; files that still "
            + "yield no text are reported back with the reason. Use this ONLY when the "
            + "user wants a timeline built FROM materials; for redrawing an existing figure or the "
            + "other six layouts use litigation_render.")
    public String litigation_timeline_start(
            @P("Project ID") Long projectId,
            @P("Comma-separated project file IDs of the case materials") String materialFileIds
    ) {
        if (projectId == null) return "Error: projectId is required.";
        String why = litviz.timelineUnavailableReason();
        if (why != null) return "Error: 诉讼可视化不可用：" + why;
        if (materialFileIds == null || materialFileIds.isBlank()) {
            return "Error: materialFileIds is required（用 doc_list_project_files / list_files 拿文件 ID）。";
        }

        try {
            // 重新 start = 新开一张图：旧目录整个换掉，不让上一张图的状态渗进来。
            // 先删旧的再建新的：工作目录按会话固定（见 stableWorkdir），新旧可能是同一个路径。
            String key = sessionKey();
            Session old = SESSIONS.remove(key);
            if (old != null) deleteTreeQuietly(old.workdir);
            Session s = new Session();
            s.workdir = freshWorkdir(key);
            SESSIONS.put(key, s);

            Path materialsDir = s.workdir.resolve("materials");
            Files.createDirectories(materialsDir);

            List<String> relPaths = new ArrayList<>();
            List<String> unreadable = new ArrayList<>();
            List<String> sourceIds = new ArrayList<>();
            int idx = 0;
            for (ProjectFile pf : resolveMaterials(materialFileIds)) {
                String kept = ToolFileGuard.rejectIfAiBlocked(pf, fileAccess);
                if (kept != null) {
                    unreadable.add("fileId=" + pf.getId() + "（" + kept + "）");
                    continue;
                }
                String text;
                try {
                    text = textExtractor.extractText(pf);
                } catch (ProjectFileTextExtractor.AudioNotTranscribedException e) {
                    // 音频/视频的正文是转写稿，message 本身就是可行动的下一步（dev-board#814）
                    unreadable.add(pf.getName() + "（" + e.getMessage() + "）");
                    continue;
                } catch (ProjectFileTextExtractor.OcrConsentRequiredException e) {
                    unreadable.add(pf.getName() + "（未识别：" + e.getMessage() + "）");
                    continue;
                } catch (ProjectFileTextExtractor.OcrFailedException e) {
                    unreadable.add(pf.getName() + "（文字识别失败：" + e.getMessage() + "）");
                    continue;
                } catch (Exception e) {
                    unreadable.add(pf.getName() + "（抽取失败：" + e.getMessage() + "）");
                    continue;
                }
                if (text == null || text.isBlank()) {
                    unreadable.add(pf.getName() + "（没有读出任何文字；图片与扫描件已自动做过文字识别）");
                    continue;
                }
                idx++;
                // 保留原名（律师认材料靠名字，pick 清单与溯源索引都会显示它），
                // 前缀序号防同名，统一 .txt 后缀表明这是转出的文字版。
                String safe = LitigationVisualTools.sanitize(pf.getName(), "材料" + idx);
                Path dst = materialsDir.resolve(String.format("%02d-%s.txt", idx, safe));
                // 待处理修订按接受后的文本进管线：⟦增:…⟧ 等标记会出现在第一轮清单与句子编号里（dev-board#1965）。
                Files.writeString(dst, normalizeChineseDates(com.checkba.service.DocxPendingRevisionText.stripMarkers(text)),
                        StandardCharsets.UTF_8);
                relPaths.add("materials/" + dst.getFileName());
                sourceIds.add(String.valueOf(pf.getId()));
            }
            if (relPaths.isEmpty()) {
                SESSIONS.remove(sessionKey());
                deleteTreeQuietly(s.workdir);
                return "错误：没有一份材料能读出文本。" + String.join("；", unreadable)
                        + "\n请按上面列出的原因处理，或换用其他材料后重新开始。";
            }

            Files.write(s.workdir.resolve(SOURCES), sourceIds, StandardCharsets.UTF_8);
            LitigationVisualService.Result r = litviz.timeline(s.workdir, "read", relPaths, null);
            if (!r.ok()) {
                return "Error: 读入材料失败：" + errorOf(r);
            }

            String sentenceList = numberedSentences(s.workdir);
            if (sentenceList == null) {
                return "错误：读入材料失败：管线没有落下 state.json。" + tailStderr(r);
            }
            if (sentenceList.length() > MAX_SENTENCE_CHARS) {
                SESSIONS.remove(sessionKey());
                deleteTreeQuietly(s.workdir);
                return "材料过大（句子清单超过 " + (MAX_SENTENCE_CHARS / 1000) + "K 字符）。"
                        + "请缩小材料范围（挑与这张图直接相关的几份），或分几张图来画。";
            }

            StringBuilder sb = new StringBuilder();
            sb.append(ChartsUiLanguage.stripRoundOrdinals(r.raw().getStr("text", ""))).append("\n\n");
            if (!unreadable.isEmpty()) {
                sb.append("以下材料本轮没有读入：").append(String.join("；", unreadable))
                  .append("\n需要它们的话，按上面列出的原因处理后再重新 litigation_timeline_start。\n\n");
            }
            sb.append("── 句子清单（后面所有判定都按这些编号对账）──\n").append(sentenceList);
            sb.append(START_GUIDANCE).append(ChartsUiLanguage.askInUiLanguageNote());
            return sb.toString();
        } catch (Exception e) {
            log.error("litigation_timeline_start failed", e);
            return "错误：读入材料失败：" + e.getMessage();
        }
    }

    // ==================== 中段：勾选与模型产出 ====================

    @ToolMeta(displayName = "推进时间轴管线", category = "litigation-visual",
            requiresHost = ToolMeta.Host.LOWA)
    @Tool("Advance the timeline-master pipeline by ONE stage. Stages: pick (round 1, which "
            + "materials, answer like '1,2' or '全部'), span (round 2, time span), style (round 3: "
            + "1 奇川风 / 2 歸藏风 / 3 白描 — NEVER leave empty, default to '1'), formats (optional, "
            + "output formats the user picked, e.g. '1,3' or '全部'), scope (lists the in-scope "
            + "sentences to judge), offer (submit "
            + "verdicts.json + parts.json via modelFilesJson first), budget (round 4, which parts), "
            + "capacity (submit skeleton.json first), title (the figure title as answer), mark "
            + "(round 5, crimson accent: event id or '0' for none; set emphasisSource honestly), "
            + "ack (after render, ONLY once the user has confirmed the listed omitted restrictive "
            + "wording), next/steps (where am I). The pipeline text it returns contains the exact question to "
            + "relay to the user via <question>/<option> and the instructions for your next move. "
            + "Model-produced JSON files are ALWAYS submitted through modelFilesJson — never via "
            + "write_file.")
    public String litigation_timeline_step(
            @P("Pipeline stage name") String stage,
            @P(value = "The answer / positional argument for this stage (e.g. '1,2', '全部', '3', a title)",
                    required = false) String answer,
            @P(value = "JSON object mapping file name to its JSON content, e.g. "
                    + "{\"verdicts.json\": [...], \"parts.json\": [...]}", required = false) String modelFilesJson,
            @P(value = "mark stage only — who chose the crimson accent: user / model / none",
                    required = false) String emphasisSource
    ) {
        String st = stage == null ? "" : stage.trim().toLowerCase();
        if (!STEP_STAGES.contains(st)) {
            return "未知阶段『" + stage + "』。可用：" + String.join("、", STEP_STAGES.stream().sorted().toList())
                    + "（读材料用 litigation_timeline_start，出图用 litigation_timeline_render）。";
        }
        Session s = session();
        if (s == null || !Files.isDirectory(s.workdir)) {
            return "时间轴会话不存在或已过期。先调 litigation_timeline_start 读入材料。";
        }
        String kept = materialKeptFromAi(s);
        if (kept != null) return kept;
        try {
            String fileErr = writeModelFiles(s.workdir, modelFilesJson);
            if (fileErr != null) return fileErr;

            List<String> args = new ArrayList<>();
            String a = normalizeAnswer(st, answer);
            if (a == null) {
                return "风格『" + answer + "』认不出来。stage=style 的 answer 只认编号："
                        + "1 奇川风 / 2 歸藏风 / 3 白描（用户没选就传 1）。按用户的原选择换成编号后重试。";
            }
            if (!a.isEmpty()) args.add(a);

            LitigationVisualService.Result r = litviz.timeline(
                    s.workdir, st, args, "mark".equals(st) ? emphasisSource : null);
            String text = r.raw() == null ? "" : r.raw().getStr("text", "");
            if (!r.ok()) {
                return "阶段 " + st + " 未通过：\n" + (text.isBlank() ? errorOf(r) : text)
                        + "\n\n──给你（AI）──按上面指名的问题修正后重试本阶段；"
                        + "改模型产出就把修正后的整份 JSON 重新经 modelFilesJson 提交。";
            }
            // 先去轮次序号再嵌句子：句子是原文，不能被改写（items.json 的 head 要逐字回查）
            return inlineScopeSentences(s.workdir, ChartsUiLanguage.stripRoundOrdinals(text))
                    + optionLines(st, text) + STEP_GUIDANCE + ChartsUiLanguage.askInUiLanguageNote();
        } catch (Exception e) {
            log.error("litigation_timeline_step failed: stage={}", st, e);
            return "错误：阶段 " + st + " 执行失败：" + e.getMessage();
        }
    }

    private static final Pattern BRACKET_ITEM = Pattern.compile("(?m)^  \\[(\\d+|全部)\\] (.+)$");
    private static final Pattern PART_ITEM = Pattern.compile("(?m)^  (\\d+)\\. (.+?)　（");
    private static final Pattern OPTION_NO = Pattern.compile("(\\d+)\\s*·");

    /**
     * 勾选清单的选项由代码列好，模型原样搬（dev-board#2130）：模型自己写选项时，第一轮只剩
     * 「1」到「17」，卡片和对话里都看不到材料名。选项写成「编号 · 名称」，答复由
     * {@link #normalizeAnswer} 取回编号。只认 pick/span（材料、时间段、风格清单）与 offer（部分清单），
     * offer 输出里另有「[句号] 原句」的边界句列表，不是选项，所以 offer 只认「N. 名称　（」行。
     */
    static String optionLines(String stage, String text) {
        if (text == null) return "";
        List<String> opts = new ArrayList<>();
        if ("pick".equals(stage) || "span".equals(stage)) {
            Matcher m = BRACKET_ITEM.matcher(text);
            while (m.find()) opts.add("全部".equals(m.group(1)) ? m.group(2).trim() : m.group(1) + " · " + m.group(2).trim());
        } else if ("offer".equals(stage)) {
            Matcher m = PART_ITEM.matcher(text);
            while (m.find()) opts.add(m.group(1) + " · " + m.group(2).trim());
            if (!opts.isEmpty()) { opts.add("全部"); opts.add("你替我定"); }
        }
        if (opts.isEmpty()) return "";
        StringBuilder b = new StringBuilder("\n\n──给你（AI）──问上面这份清单时，选项就是下面这几行，按顺序逐行原样放进 <option>"
                + "（「编号 · 名称」整行照抄，名称是材料原文，不删不改；非中文界面只翻译不是材料原文的说明字）：\n");
        for (String o : opts) b.append("<option>").append(o).append("</option>\n");
        return b.toString();
    }

    private static final Pattern ALL_ANSWER = Pattern.compile(
            "all|everything|全选|都要|全都要|整份|(?:全部|所有)(?:材料|时间|时间段|部分|段落|内容)?(?:都要)?");
    private static final Pattern NUMBER_LIST = Pattern.compile("\\d+(?:[\\s,，、;；]+\\d+)*");
    private static final Pattern LEADING_STYLE_NO = Pattern.compile("^[\\[【(（]?\\s*([1-4])(?!\\d)");

    /**
     * 把模型转述的用户答复规范成上游 CLI 认的形状（dev-board#1713）。上游各阶段只认很窄的写法：
     * budget 只认 {@code all}，「全部」会落进 {@code int("全部")} 抛错，用户就被反复带回第四轮；
     * style 只认编号，风格名会 ValueError，且上游提示里的编号曾与真实编号对不上。
     * 返回 null 表示 style 的答复认不出来。
     */
    static String normalizeAnswer(String stage, String answer) {
        String a = answer == null ? "" : answer.trim();
        switch (stage) {
            case "pick", "span", "budget" -> {
                String picked = optionNumbers(a);
                if (picked != null) return picked;
                String bare = a.replaceAll("[\\s\\[\\]【】「」『』\"'“”‘’。.!！]", "").toLowerCase(java.util.Locale.ROOT);
                if (ALL_ANSWER.matcher(bare).matches()) return "all";
                if (NUMBER_LIST.matcher(a).matches()) return String.join(",", a.split("[\\s,，、;；]+"));
                return a;
            }
            case "style" -> {
                // 上游 CLI 裸跑 style 的默认值是 2（歸藏风），与它自己文档承诺的
                // 「不回 = 奇川风」相悖（契约盘点第 9 节）。这里把默认钉回 1。
                if (a.isEmpty()) return "1";
                // 风格名优先于编号：用户点的是名字，旧提示「1 法官白描」那类错号标签里的数字不可信。
                if (a.contains("奇川")) return "1";
                if (a.contains("歸藏") || a.contains("归藏")) return "2";
                if (a.contains("白描")) return "3";
                Matcher m = LEADING_STYLE_NO.matcher(a);
                if (m.find()) return m.group(1);
                if (a.contains("你定") || a.contains("AI 定") || a.contains("AI定") || a.contains("默认")) return "4";
                return null;
            }
            case "mark" -> {
                String picked = optionNumbers(a);
                return a.isEmpty() ? "0" : picked != null ? picked : a;
            }
            default -> {
                return a;
            }
        }
    }

    /** 「1 · 合同.docx, 3 · 答辩状」这类整行选项答复里取回编号；没有「编号 ·」形状时返回 null。 */
    private static String optionNumbers(String a) {
        Matcher m = OPTION_NO.matcher(a);
        List<String> nums = new ArrayList<>();
        while (m.find()) nums.add(m.group(1));
        return nums.isEmpty() ? null : String.join(",", nums);
    }

    private static final String CN_DIGITS = "〇零○一二三四五六七八九";
    private static final Pattern CN_DATE = Pattern.compile(
            "([〇零○一二三四五六七八九]{4}|(?<!\\d)\\d{4})\\s*年\\s*"
            + "(十[一二]?|[一二三四五六七八九]|\\d{1,2})\\s*月"
            + "(?:\\s*([一二三]?十[一二三四五六七八九]?|[一二三四五六七八九]|\\d{1,2})\\s*([日号]))?");

    /**
     * 把材料里的中文数字日期（二〇二六年二月二十日）改写成阿拉伯数字（2026年2月20日）再交给管线
     * （dev-board#1713）。上游 pick.py 的 {@code _DATE} 只认阿拉伯数字，合同、判决书落款这种写法
     * 会被整份判成「0 句带日期」。只改日期本身，纯阿拉伯数字的日期原样不动。
     * 忠实性：管线的子序列校验与溯源索引都以这份改写后的文字版为准（它不回头比对原件），
     * 所以图上与索引里出现的是阿拉伯数字写法，其余文字逐字不变。
     */
    static String normalizeChineseDates(String text) {
        if (text == null || text.isEmpty()) return text;
        Matcher m = CN_DATE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String y = m.group(1), mo = m.group(2), d = m.group(3);
            boolean chinese = !y.chars().allMatch(Character::isDigit) || !mo.chars().allMatch(Character::isDigit)
                    || (d != null && !d.chars().allMatch(Character::isDigit));
            if (!chinese) {
                m.appendReplacement(out, Matcher.quoteReplacement(m.group()));
                continue;
            }
            StringBuilder year = new StringBuilder();
            for (char c : y.toCharArray()) {
                int i = CN_DIGITS.indexOf(c);
                year.append(i < 0 ? c : (char) ('0' + Math.max(0, i - 2)));
            }
            String rep = year + "年" + cnNumber(mo) + "月" + (d == null ? "" : cnNumber(d) + m.group(4));
            m.appendReplacement(out, Matcher.quoteReplacement(rep));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** 1–31 的中文小写数字（含「十」「二十三」）转阿拉伯数字；已是数字的原样返回。 */
    private static int cnNumber(String s) {
        if (s.chars().allMatch(Character::isDigit)) return Integer.parseInt(s);
        int ten = s.indexOf('十');
        if (ten < 0) return CN_DIGITS.indexOf(s.charAt(0)) - 2;
        int tens = ten == 0 ? 1 : CN_DIGITS.indexOf(s.charAt(0)) - 2;
        int ones = ten == s.length() - 1 ? 0 : CN_DIGITS.indexOf(s.charAt(ten + 1)) - 2;
        return tens * 10 + ones;
    }

    // ==================== 出图 ====================

    // 与 litigation_render 同一条收尾（sendRefreshFilesAction + sendOpenFileAction），
    // 同一个理由标 LOWA。
    @ToolMeta(displayName = "生成案件时间轴", category = "litigation-visual", fileEffect = "ADDED",
            fileArg = "diagramName", refreshFiles = true, requiresHost = ToolMeta.Host.LOWA)
    @Tool("Render the timeline and save it into the project. Requires the pipeline to have reached "
            + "the items stage (items.json submitted here via modelFilesJson or in a previous step). "
            + "Every head text must be a pure-deletion subsequence of its source sentences — the "
            + "pipeline rejects any rewording before drawing. Delivers svg/png/pptx/vsdx/drawio "
            + "plus a traceability index (Word) into one folder named after the figure. Call ONCE; "
            + "if it rejects (over capacity / fidelity), fix items.json and call again.")
    public String litigation_timeline_render(
            @P("Project ID") Long projectId,
            @P("Figure name, used for the folder and file names (e.g. '催告与还款经过时间轴')") String diagramName,
            @P(value = "Target folder ID (optional; omit to use the shared litigation-visual folder at project root)",
                    required = false) Long parentFolderId,
            @P(value = "JSON object with items.json (and other pipeline files) to submit before "
                    + "rendering", required = false) String modelFilesJson
    ) {
        if (projectId == null) return "Error: projectId is required.";
        Session s = session();
        if (s == null || !Files.isDirectory(s.workdir)) {
            return "时间轴会话不存在或已过期。先调 litigation_timeline_start 读入材料。";
        }
        String kept = materialKeptFromAi(s);
        if (kept != null) return kept;
        try {
            String fileErr = writeModelFiles(s.workdir, modelFilesJson);
            if (fileErr != null) return fileErr;

            Path itemsFile = s.workdir.resolve("items.json");
            if (!Files.isRegularFile(itemsFile)) {
                return "还没有 items.json——先按 capacity 给出的容量写好每个事项的 head，"
                        + "经 modelFilesJson 提交（键名 items.json）。";
            }

            String safeName = LitigationVisualTools.sanitize(diagramName, "案件时间轴");
            String fingerprint = Integer.toHexString(
                    (Files.readString(itemsFile, StandardCharsets.UTF_8) + "|" + safeName + "|" + parentFolderId)
                            .hashCode());
            if (fingerprint.equals(s.lastRenderFingerprint) && s.lastRenderNote != null) {
                return com.checkba.service.ai.ToolRegistry.ToolResult.UNCHANGED_PREFIX + s.lastRenderNote
                        + "\n\n[本次调用没有重新出图] 同一份 items 刚出过图，文件都在上面那个文件夹里。"
                        + "直接把交付说明讲给用户即可。" + ChartsUiLanguage.replyInUiLanguageNote();
            }

            s.renderSeq++;
            String outRel = "out-" + s.renderSeq + "/" + safeName + ".svg";
            LitigationVisualService.Result r = litviz.timeline(s.workdir, "render", List.of(outRel), null);
            String text = r.raw() == null ? "" : r.raw().getStr("text", "");
            if (!r.ok()) {
                return "出图被拦下：\n" + (text.isBlank() ? errorOf(r) : text)
                        + "\n\n──给你（AI）──按指名的事项改 items.json（超容量就删字、忠实性不过就只删不改），"
                        + "重新经 modelFilesJson 提交并再调一次本工具。" + ChartsUiLanguage.replyInUiLanguageNote();
            }

            JSONArray files = r.raw().getJSONArray("files");
            if (files == null || files.isEmpty()) return "错误：出图失败：管线没有报出任何产物。";

            List<Path> paths = new ArrayList<>();
            Path traceJson = null;
            for (int i = 0; i < files.size(); i++) {
                Path p = Path.of(files.getJSONObject(i).getStr("path"));
                if (p.getFileName().toString().endsWith("-trace.json")) {
                    traceJson = p;
                } else {
                    paths.add(p);
                }
            }
            // 引擎侧 PNG 依赖外部光栅器（用户机器多半没有），Batik 兜底——没有位图，
            // 图就插不进正在写的文书（doc_insert_image 只收位图）。
            paths.addAll(pngService.ensurePngFor(new ArrayList<>(paths)));
            // 溯源索引：管线里那条 node 路线在桌面端不可用（不随包分发 node/docx 包），
            // 由服务端按 trace.json 用 POI 出同一份 Word 三线表。已有 docx 时不重复出。
            if (traceJson != null && paths.stream().noneMatch(p -> p.getFileName().toString().endsWith(".docx"))) {
                Path docx = buildTraceDocx(traceJson, safeName,
                        com.checkba.util.DocumentGeneratorStamp.enabled(documentGeneratorSettings));
                if (docx != null) paths.add(docx);
            }

            // 同名文件夹里已有同名产物（律师之前出过同名的图）时另起「名称 (2)」，与 litigation_render 同口径：
            // 硬塞会让每个文件都登记失败、整次「产物未能写入项目」（dev-board#2130）。
            ProjectFile folder = visualTools.diagramFolder(
                    projectId, visualTools.outputParentId(projectId, parentFolderId), safeName,
                    paths.stream().map(p -> p.getFileName().toString()).toList());
            List<String> registered = new ArrayList<>();
            List<ProjectFile> deliveredFiles = new ArrayList<>();
            ProjectFile svg = null;
            ProjectFile drawio = null;
            for (Path p : paths.stream().sorted(Comparator.comparing(x -> x.getFileName().toString())).toList()) {
                ProjectFile pf = visualTools.registerArtifact(
                        projectId, folder.getId(), p, LitigationVisualTools.MARKER_ARTIFACT);
                if (pf == null) continue;
                registered.add(pf.getName());
                deliveredFiles.add(pf);
                if (svg == null && pf.getName().endsWith(".svg") && !pf.getName().endsWith(".drawio.svg")) svg = pf;
                if (drawio == null && pf.getName().endsWith(".drawio")) drawio = pf;
            }
            if (registered.isEmpty()) return "错误：出图失败：产物未能写入项目。";

            editorBridgeService.sendRefreshFilesAction();
            ProjectFile openTarget = drawio != null ? drawio : svg;
            if (openTarget != null) editorBridgeService.sendOpenFileAction(openTarget);

            String note = buildDeliveryNote(text, folder.getName(), folder.getId(), registered);
            s.lastRenderFingerprint = fingerprint;
            s.lastRenderNote = note;
            return GeneratedFileLocation.createdResults(deliveredFiles, note + ChartsUiLanguage.replyInUiLanguageNote());
        } catch (Exception e) {
            log.error("litigation_timeline_render failed", e);
            return "错误：出图失败：" + e.getMessage();
        }
    }

    // ==================== 辅助 ====================

    /**
     * 管线自己的光栅器没出 PNG 时，「可编辑格式」清单里会有一行「PNG （未生成） 未生成：…」；
     * 随后服务端用 Batik 补出了 .png。交付说明照抄那行，模型就对用户说「PNG 没生成」，
     * 而文件夹里明明有（dev-board#2114 QA）。已交付 .png 时去掉这一行。
     */
    static String withoutPipelinePngMiss(String pipelineText) {
        return PIPELINE_PNG_MISS.matcher(pipelineText).replaceAll("");
    }

    private static final java.util.regex.Pattern PIPELINE_PNG_MISS =
            java.util.regex.Pattern.compile("(?m)^[ \\t]*PNG[ \\t]+[^\\n]*未生成[^\\n]*(?:\\r?\\n|$)");

    private String buildDeliveryNote(String pipelineText, String folderName, Long folderId,
                                     List<String> registered) {
        StringBuilder sb = new StringBuilder();
        sb.append("已生成案件时间轴，放在文件夹『").append(folderName)
          .append("』（folderId=").append(folderId).append("）。\n");
        sb.append("交付文件：").append(String.join("、", registered)).append("\n");
        boolean editable = registered.stream().anyMatch(n -> n.endsWith(".drawio"));
        sb.append(editable
                ? "其中 .drawio 是可以接着改的源文件，已在编辑器里打开；.svg 是母版，看和打印用。\n"
                : "其中 .svg 是母版（已在编辑器打开）。\n");
        if (registered.stream().anyMatch(n -> n.endsWith(".png"))) {
            sb.append("要把图放进正在写的文书，用 doc_insert_image 插那张 .png（它只收位图）。\n");
        } else {
            sb.append("没有 .png：这台机器上的光栅化没成功，.svg 母版照常可看可打印。\n");
        }
        if (registered.stream().anyMatch(n -> n.contains("溯源索引"))) {
            sb.append("溯源索引（Word 三线表）也在文件夹里：图上每个元素出自材料的哪一份、哪一句，"
                    + "打印出来可夹在卷宗里逐项核对。\n");
        }
        if (pipelineText != null && !pipelineText.isBlank()) {
            String quoted = registered.stream().anyMatch(n -> n.endsWith(".png"))
                    ? withoutPipelinePngMiss(pipelineText) : pipelineText;
            sb.append("\n管线交付说明：\n").append(LitigationVisualTools.tail(quoted, 900)).append("\n");
        }
        sb.append("\n[本图已交付] 不要再调用 litigation_timeline_render（除非用户要求改内容）。"
                + "向用户交付时说清楚：图种与泳道是算出来的、深红标在哪一处（或未标、是谁定的）、"
                + "哪些事项出自读图需要用户回原件复核。")
          .append(LitigationVisualTools.DELIVERY_ENDS_THE_TURN);
        return sb.toString();
    }

    /** 解析材料 ID 清单；文件夹展开一层直接子文件。 */
    private List<ProjectFile> resolveMaterials(String ids) {
        List<ProjectFile> out = new ArrayList<>();
        for (String tok : ids.split("[,，、\\s]+")) {
            if (tok.isBlank()) continue;
            long id;
            try {
                id = Long.parseLong(tok.trim());
            } catch (NumberFormatException e) {
                continue;
            }
            ProjectFile pf = projectFileRepository.findById(id).orElse(null);
            if (pf == null) continue;
            if (ToolFileGuard.rejectIfOutsideProject(pf) != null) continue;
            if (Boolean.TRUE.equals(pf.getIsFolder()) || "folder".equalsIgnoreCase(pf.getFileType())) {
                for (ProjectFile child : projectFileRepository
                        .findByProjectIdAndParentIdOrderBySortOrderAsc(pf.getProjectId(), pf.getId())) {
                    if (!Boolean.TRUE.equals(child.getIsFolder())
                            && ToolFileGuard.rejectIfOutsideProject(child) == null) {
                        out.add(child);
                    }
                }
            } else {
                out.add(pf);
            }
        }
        return out;
    }

    /** 把模型经参数提交的 JSON 文件写进工作目录。返回错误消息，或 null 表示成功/无事可做。 */
    private static String writeModelFiles(Path workdir, String modelFilesJson) {
        if (modelFilesJson == null || modelFilesJson.isBlank()) return null;
        JSONObject obj;
        try {
            obj = JSONUtil.parseObj(modelFilesJson.trim());
        } catch (Exception e) {
            return "modelFilesJson 不是合法 JSON 对象：" + e.getMessage();
        }
        for (String name : obj.keySet()) {
            if (!MODEL_FILES.contains(name)) {
                return "不认识的文件名『" + name + "』。可提交：" + String.join("、", MODEL_FILES.stream().sorted().toList());
            }
        }
        try {
            for (String name : obj.keySet()) {
                Files.writeString(workdir.resolve(name),
                        JSONUtil.toJsonStr(obj.get(name)), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return "错误：写入模型产出失败：" + e.getMessage();
        }
        return null;
    }

    /** 从 state.json 取逐句编号清单（管线只报句数，模型判定要看原句）。 */
    /**
     * The scope stage (run by style, or on its own) writes the in-scope sentences to scope.txt in the pipeline's
     * temp working folder and prints only "读 scope.txt 逐句判定". The upstream pipeline was written for an agent
     * that reads files; the AWD model cannot read that folder. It went looking for scope.txt, rebuilt the numbering
     * itself and the chart never finished (QA N19, dev-board#2114). The sentences go into the step result instead,
     * where the line pointing at the file was. Bounded: scope is a subset of the start list (MAX_SENTENCE_CHARS).
     */
    static String inlineScopeSentences(Path workdir, String text) {
        if (text == null || !text.contains("scope.txt")) return text;
        Path scope = workdir.resolve("scope.txt");
        String sentences;
        try {
            if (!Files.isRegularFile(scope)) return text;
            sentences = Files.readString(scope, StandardCharsets.UTF_8).strip();
        } catch (Exception e) {
            log.warn("scope.txt unreadable in {}", LogSafe.chars(workdir), e);
            return text;
        }
        if (sentences.isEmpty() || sentences.length() > MAX_SENTENCE_CHARS) return text;
        StringBuilder out = new StringBuilder(text.length() + sentences.length() + 64);
        boolean placed = false;
        for (String line : text.split("\n", -1)) {
            if (line.contains("scope.txt")) {
                if (!placed) {
                    out.append("── 范围内句子（逐句判定只判这些，句号用这里的原句号）──\n").append(sentences).append('\n');
                    placed = true;
                }
                continue;
            }
            out.append(line).append('\n');
        }
        return out.substring(0, out.length() - 1);
    }

    private static String numberedSentences(Path workdir) {
        try {
            Path state = workdir.resolve("state.json");
            if (!Files.isRegularFile(state)) return null;
            JSONObject st = JSONUtil.parseObj(Files.readString(state, StandardCharsets.UTF_8));
            JSONArray sentences = st.getJSONArray("sentences");
            if (sentences == null) return null;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < sentences.size(); i++) {
                sb.append(i).append(": ").append(sentences.getStr(i)).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 按管线落的 trace.json 出溯源索引 Word（三线表）。payload 形状由上游
     * pipeline._trace 固定：title/note/foot/rows[{no,head,file,locator,quote}]。
     * 出不来只损失这一份附件，绝不拖垮整次交付。
     */
    static Path buildTraceDocx(Path traceJson, String figureName) {
        return buildTraceDocx(traceJson, figureName, true);
    }

    /** {@code stampEnabled}：文档 Generator 元数据开关（B4）。静态方法拿不到注入字段，由调用方求值传入。 */
    static Path buildTraceDocx(Path traceJson, String figureName, boolean stampEnabled) {
        try {
            JSONObject payload = JSONUtil.parseObj(Files.readString(traceJson, StandardCharsets.UTF_8));
            JSONArray rows = payload.getJSONArray("rows");
            if (rows == null || rows.isEmpty()) return null;

            try (XWPFDocument doc = com.checkba.util.DocxDefaults.apply(new XWPFDocument())) {
                XWPFParagraph title = doc.createParagraph();
                title.setAlignment(ParagraphAlignment.CENTER);
                XWPFRun tr = title.createRun();
                tr.setText(payload.getStr("title", figureName + " · 溯源索引"));
                tr.setBold(true);
                tr.setFontSize(14);

                String note = payload.getStr("note", "");
                if (!note.isBlank()) {
                    XWPFRun nr = doc.createParagraph().createRun();
                    nr.setText(note);
                    nr.setFontSize(9);
                }

                XWPFTable table = doc.createTable(rows.size() + 1, 5);
                String[] heads = {"序号", "图上的元素", "出自材料", "位置", "核验方式"};
                XWPFTableRow head = table.getRow(0);
                for (int c = 0; c < heads.length; c++) {
                    setCellText(head.getCell(c), heads[c], true);
                }
                String[] keys = {"no", "head", "file", "locator", "quote"};
                for (int i = 0; i < rows.size(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    XWPFTableRow trow = table.getRow(i + 1);
                    for (int c = 0; c < keys.length; c++) {
                        setCellText(trow.getCell(c), row.getStr(keys[c], ""), false);
                    }
                }
                threeLineBorders(table);

                String foot = payload.getStr("foot", "");
                if (!foot.isBlank()) {
                    XWPFRun fr = doc.createParagraph().createRun();
                    fr.setText(foot);
                    fr.setFontSize(9);
                }

                Path out = traceJson.getParent().resolve(figureName + "-溯源索引.docx");
                com.checkba.util.DocumentGeneratorStamp.apply(doc, stampEnabled);
                try (OutputStream os = Files.newOutputStream(out)) {
                    doc.write(os);
                }
                return out;
            }
        } catch (Exception e) {
            log.warn("溯源索引 docx 生成失败（不影响出图交付）: {}", LogSafe.chars(traceJson), e);
            return null;
        }
    }

    private static void setCellText(XWPFTableCell cell, String text, boolean bold) {
        XWPFParagraph p = cell.getParagraphs().isEmpty() ? cell.addParagraph() : cell.getParagraphs().get(0);
        XWPFRun r = p.createRun();
        r.setText(text == null ? "" : text);
        r.setFontSize(9);
        r.setBold(bold);
    }

    /** 三线表：只留顶线、表头下线、底线，竖线与其余横线全部去掉。 */
    private static void threeLineBorders(XWPFTable table) {
        var borders = table.getCTTbl().getTblPr().isSetTblBorders()
                ? table.getCTTbl().getTblPr().getTblBorders()
                : table.getCTTbl().getTblPr().addNewTblBorders();
        var none = org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder.NONE;
        var single = org.openxmlformats.schemas.wordprocessingml.x2006.main.STBorder.SINGLE;
        borders.addNewTop().setVal(single);
        borders.addNewBottom().setVal(single);
        borders.addNewLeft().setVal(none);
        borders.addNewRight().setVal(none);
        borders.addNewInsideV().setVal(none);
        borders.addNewInsideH().setVal(none);
        // 表头下线：给第一行每个格子单独描 bottom
        XWPFTableRow head = table.getRow(0);
        for (XWPFTableCell cell : head.getTableCells()) {
            var tcPr = cell.getCTTc().isSetTcPr() ? cell.getCTTc().getTcPr() : cell.getCTTc().addNewTcPr();
            var tcBorders = tcPr.isSetTcBorders() ? tcPr.getTcBorders() : tcPr.addNewTcBorders();
            tcBorders.addNewBottom().setVal(single);
        }
    }

    /**
     * 本会话的时间轴工作目录固定在临时目录下、按会话 ID 取名（dev-board#2130）：
     * 会话表只在内存里，应用重启后清空；目录若是随机名就再也找不回来，模型只能从第一轮重问。
     * 管线把每一轮的回答都记在 state.json，按固定路径找回目录就能接着上次那一轮往下走。
     */
    static Path stableWorkdir(String key) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return Path.of(System.getProperty("java.io.tmpdir"), "litviz-timeline",
                    java.util.HexFormat.of().formatHex(h, 0, 16));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Path freshWorkdir(String key) throws java.io.IOException {
        if ("-".equals(key)) return Files.createTempDirectory("litviz-timeline-");
        Path dir = stableWorkdir(key);
        deleteTreeQuietly(dir);
        Files.createDirectories(dir);
        return dir;
    }

    /** 内存里有就用；重启后按固定目录找回（有 state.json 才算一次进行中的时间轴）。 */
    static Session session() {
        String key = sessionKey();
        Session s = SESSIONS.get(key);
        if (s != null || "-".equals(key)) return s;
        Path dir = stableWorkdir(key);
        if (!Files.isRegularFile(dir.resolve("state.json"))) return null;
        s = new Session();
        s.workdir = dir;
        // 渲染序号接着磁盘上已有的 out-N 往下编，不覆盖重启前那一版
        try (var children = Files.list(dir)) {
            s.renderSeq = (int) children.filter(c -> c.getFileName().toString().startsWith("out-")).count();
        } catch (java.io.IOException e) {
            s.renderSeq = 0;
        }
        SESSIONS.put(key, s);
        log.info("litigation timeline session restored from {}", LogSafe.chars(dir));
        return s;
    }

    /** File IDs whose text lies in the work folder, one per line. */
    private static final String SOURCES = "sources.txt";

    /**
     * The later steps quote the materials from the work folder. A material kept from the AI since start ends the run
     * and removes that text (dev-board#2801); so does one whose record, or a folder whose list, cannot be found.
     */
    private String materialKeptFromAi(Session s) {
        String kept = null;
        try {
            for (String id : Files.readAllLines(s.workdir.resolve(SOURCES), StandardCharsets.UTF_8)) {
                ProjectFile file = projectFileRepository.findById(Long.parseLong(id)).orElse(null);
                kept = file == null ? "Error: " + com.checkba.service.ProjectFileAccessService.noRecordNotice()
                        : ToolFileGuard.rejectIfAiBlocked(file, fileAccess);
                if (kept != null) break;
            }
        } catch (java.io.IOException | NumberFormatException e) {
            kept = "Error: " + com.checkba.service.ProjectFileAccessService.noRecordNotice();
        }
        if (kept == null) return null;
        SESSIONS.remove(sessionKey());
        deleteTreeQuietly(s.workdir);
        return kept + "\n" + com.checkba.service.LangText.of(
                "这条时间轴读过这份材料，不能接着做。请换用其他材料，重新调 litigation_timeline_start。",
                "This timeline was built from that material and cannot continue. Call litigation_timeline_start again with other materials.");
    }

    private static String sessionKey() {
        String cid = com.checkba.service.ai.context.ProjectContextHolder.getConversationId();
        return cid == null || cid.isBlank() ? "-" : cid;
    }

    private static String errorOf(LitigationVisualService.Result r) {
        String err = r.error();
        if (err != null && !err.isBlank()) return err.contains("stderr") ? err : err + tailStderr(r);
        return "（无输出）" + tailStderr(r);
    }

    private static String tailStderr(LitigationVisualService.Result r) {
        return LitigationVisualService.diagnosticSummary(r.stderr());
    }

    private static void deleteTreeQuietly(Path dir) {
        if (dir == null) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    /**
     * start 之后的执行指引。挂在工具返回文本里而不是只写 prompt——skill 注入是按轮的，
     * 用户的勾选答复里没有触发词，指引必须随工具结果留在对话历史里（与 v1 的
     * CHECKPOINT_NEXT_STEPS 同一条经验）。{@code LitigationTimelineFlowTest} 钉住关键句。
     */
    static final String START_GUIDANCE = """


            ────────── 以下是给你（AI）的执行指引，不要发给用户 ──────────
            这是时间轴大师管线：材料已读入，句子清单在上面。**后面每一步的判定都按这些编号对账。**
            管线一步一问，每步调一次 litigation_timeline_step：
            1. stage=pick：把它返回的材料清单用 <question>+<option> 原样问用户，答案（如「1,2」或「全部」）传 answer。只有一份材料时它自动跳过。
            2. stage=span：时间段勾选，同上；它判定不值得问时会自动跳过。
            3. stage=style：问用户这张图呈报给谁——开庭/交法院 → 3（白描），当面讲/交当事人 → 1（奇川风），讲课/对外传播 → 2（歸藏风）。用户不选就传 "1"，**不许留空**。
            4. 然后是你的判定：逐句写 verdicts.json（每句一条 {i,is_event,why}，0..n-1 一句不漏；诉请/约定/主张/标题都不是事实）与 parts.json（划分部分），随 stage=offer 经 modelFilesJson 一并提交。
            5. 把 offer 返回的部分清单用 <question>+<option> 原样问用户（问题正文就是清单上方那句话，不要写进本指引的任何字），答案传 stage=budget。
            6. budget 后写 skeleton.json（只写骨架不写正文：certainty 按材料精度四档、raw 逐字可回句中查、kind 八选一、承诺与约定的时点不进主轴），随 stage=capacity 提交。
            7. capacity 给出每块容量；奇川风时还会列深红候选——用 <question> 问用户标哪一处（0=不标）。用户说「你定」就自己挑，stage=mark 时 emphasisSource 传 model，交付时说明是你挑的。
            8. stage=title 提交图名（不超它给的字数）。
            9. 按容量写 items.json（head 必须是原句删字后的子序列，不换词不调序不补字），调 litigation_timeline_render 出图。
            纪律：这些 JSON 一律经 modelFilesJson 参数提交，**不要用 write_file 落项目文件**；图种、层数、泳道、容量全是算出来的，不要替用户和管线做这些决定。""";

    /** 每个中段阶段的收尾提醒：管线自己的「下一步」提示是权威，这里只补协议一句。 */
    static final String STEP_GUIDANCE = """


            ──给你（AI）──上面若含要问用户的清单，用 <question>+<option> 原样转述后停下等回复；
            「下一步」提示是给你的，按它走。模型产出一律经 modelFilesJson 提交。
            写给用户的话只说进展，直接称「您」，不提阶段名、文件名（如 verdicts.json）、校验名（check_ 开头）、文件/文件夹 ID 或工具的字数限制和要求。""";
}
