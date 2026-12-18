// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一次交办运行交给编排器的那条消息，以及从最终回答里读出回报。
 * 调用方须已建好界面语言作用域（交办记录的 appLanguage）。
 */
public final class AssignmentPrompt {
    private AssignmentPrompt() {}

    public record FileRef(Long id, String name, String updated) {}

    public record Entry(String title, String did, String needs, String body) {}

    static final int MAX_TITLE = 30;
    private static final Pattern ENTRY = Pattern.compile("(?is)<entry>(.*?)</entry>");
    private static final Pattern BLOCKS = Pattern.compile(
            "(?is)<(process|tool_output|tool_code|thinking|reasoning|think)\\b[^>]*>.*?</\\1>");
    private static final Pattern FINAL_TAG = Pattern.compile("(?i)</?final>");

    /** triggered = 本次触发的文件；projectFiles = 定时运行时附上的项目文件清单（可空）。 */
    public static String build(AssistantAssignment a, List<FileRef> triggered, String scheduledFor, List<FileRef> projectFiles) {
        boolean zh = !LangText.isEnglish();
        StringBuilder sb = new StringBuilder();
        if (zh) {
            sb.append("这是一项交办，由律师事先设定，现在自动运行。律师此刻不在，没人能回答问题。\n\n");
            sb.append("交办内容：").append(a.getInstruction().strip()).append("\n\n");
            if (triggered != null && !triggered.isEmpty()) {
                sb.append("这次运行的原因：项目里进来了新文件。\n");
                for (FileRef f : triggered) sb.append("- 《").append(f.name()).append("》（文件 ID：").append(f.id()).append("）\n");
            } else {
                sb.append("这次运行的原因：按计划运行（").append(AssignmentTexts.when(a)).append("），本次计划时间 ")
                        .append(scheduledFor).append("。\n");
                if (projectFiles != null && !projectFiles.isEmpty()) {
                    sb.append("项目里的文件（按最近修改排序）：\n");
                    for (FileRef f : projectFiles) sb.append("- 《").append(f.name()).append("》（文件 ID：").append(f.id())
                            .append("，修改于 ").append(f.updated()).append("）\n");
                }
            }
            sb.append("\n要求：\n");
            sb.append("1. 不要提问，也不要等确认。信息不够时用现有材料尽量完成，并写明缺了什么。\n");
            sb.append("2. 只读取，不修改、不移动、不删除任何文件。结果会自动存成新文件。\n");
            sb.append("3. 用文件 ID 调 extract_file_text 读取全文；文件多时用 review_files。\n");
            sb.append("4. 每个要点都注明出处：来源文件名和位置（页码、条款号或段落）。\n\n");
            sb.append("回答必须是这个格式：先写 <entry> 块，再写正文。\n");
            sb.append("<entry>\n<title>不超过 30 字的标题</title>\n<did>一两句话，说明这次做了什么</did>\n")
                    .append("<needs>一句话，说明律师接下来要做什么</needs>\n</entry>\n");
            sb.append("然后用 Markdown 写正文，正文会原样存成 Word 文件。");
        } else {
            sb.append("This is a standing instruction the lawyer set up earlier. It is running automatically now. ")
                    .append("The lawyer is not here, so nobody can answer questions.\n\n");
            sb.append("Standing instruction: ").append(a.getInstruction().strip()).append("\n\n");
            if (triggered != null && !triggered.isEmpty()) {
                sb.append("Why this run started: new files entered the project.\n");
                for (FileRef f : triggered) sb.append("- \"").append(f.name()).append("\" (file ID: ").append(f.id()).append(")\n");
            } else {
                sb.append("Why this run started: it is scheduled (").append(AssignmentTexts.when(a))
                        .append("). This run was due at ").append(scheduledFor).append(".\n");
                if (projectFiles != null && !projectFiles.isEmpty()) {
                    sb.append("Files in the project (most recently changed first):\n");
                    for (FileRef f : projectFiles) sb.append("- \"").append(f.name()).append("\" (file ID: ").append(f.id())
                            .append(", changed ").append(f.updated()).append(")\n");
                }
            }
            sb.append("\nRules:\n");
            sb.append("1. Do not ask questions or wait for confirmation. If information is missing, do what you can with ")
                    .append("the material and say what is missing.\n");
            sb.append("2. Only read. Do not change, move or delete any file. The result is saved as a new file automatically.\n");
            sb.append("3. Read full text with extract_file_text using the file ID; use review_files for many files.\n");
            sb.append("4. For every point, cite the source file name and the location (page, clause number or paragraph).\n\n");
            sb.append("Your answer must have this shape: the <entry> block first, then the document body.\n");
            sb.append("<entry>\n<title>a title of at most 30 characters</title>\n<did>one or two sentences on what you did</did>\n")
                    .append("<needs>one sentence on what the lawyer should do next</needs>\n</entry>\n");
            sb.append("Then write the body in Markdown. It is saved as a Word file as it is.");
        }
        return sb.toString();
    }

    /** 去掉执行日志与思考块，只留模型写给人的那段话。 */
    public static String visibleAnswer(String stored) {
        if (stored == null) return "";
        String s = BLOCKS.matcher(stored).replaceAll("");
        s = FINAL_TAG.matcher(s).replaceAll("");
        return s.strip();
    }

    /** 宽松解析：缺 entry 块时 did 用固定句子，整段当正文。 */
    public static Entry parse(String answer, String fallbackTitle) {
        String text = answer == null ? "" : answer.strip();
        Matcher m = ENTRY.matcher(text);
        if (!m.find()) {
            return new Entry(cutTitle(fallbackTitle), AssignmentTexts.didFallback(), null, text);
        }
        String block = m.group(1);
        String title = tag(block, "title");
        String did = tag(block, "did");
        String needs = tag(block, "needs");
        String body = (text.substring(0, m.start()) + text.substring(m.end())).strip();
        return new Entry(cutTitle(title == null || title.isBlank() ? fallbackTitle : title),
                did == null || did.isBlank() ? AssignmentTexts.didFallback() : cut(did, 1000),
                needs == null || needs.isBlank() ? null : cut(needs, 1000), body);
    }

    private static String tag(String block, String name) {
        Matcher m = Pattern.compile("(?is)<" + name + ">(.*?)</" + name + ">").matcher(block);
        return m.find() ? m.group(1).replaceAll("\\s+", " ").strip() : null;
    }

    private static String cutTitle(String s) {
        return s == null ? "" : cut(s.replaceAll("\\s+", " ").strip(), MAX_TITLE);
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
