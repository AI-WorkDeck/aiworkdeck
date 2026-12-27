// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.mobile.CloudNoSpaceException;
import com.checkba.service.mobile.CloudQuotaFullException;
import com.checkba.util.LogSafe;

import java.util.regex.Pattern;

/**
 * AI 工具没能在项目里建成新文件时回给模型的话：一律以 {@code Error} 开头（ToolResult 据此判失败），
 * 不带服务器路径，空间问题说清是「还没有云端空间」还是「用满了」。
 */
final class NewFileFailure {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(NewFileFailure.class);

    /**
     * 绝对路径：Unix 至少两级，Windows 盘符或 UNC；网址与相对路径不算。目录名可以带空格，所以一直取到
     * 「: 」「 -> 」、最后一个「 (原因)」、双引号或行尾——宁可多去掉半句，不漏出后半段路径。
     */
    private static final Pattern ABSOLUTE_PATH = Pattern.compile(
            "(?:(?<![\\p{L}\\p{N}/.])/[^\\s/:\"]+/|(?<![A-Za-z0-9./])/(?:Users|home|root|srv|var|opt|tmp|private|Volumes|data|app|mnt|usr|etc)/"
                    + "|(?<![A-Za-z0-9])[A-Za-z]:[\\\\/]|\\\\\\\\[^\\s\\\\]+\\\\)"
                    + "(?:(?!: |:$| -> | \\([^/\\\\\\n]*(?:\\n|$))[^\\n\"])*");

    private NewFileFailure() {}

    static String error(Throwable e) {
        return LangText.of("Error: 没有生成新文件：", "Error: No new file was created: ")
                + (noSpace(e) ? LangText.of("这个账户还没有云端空间。", "this account has no cloud storage yet.") : detail(e));
    }

    /** 同上，用于 AI 自己写内容的工具：没有云端空间、又确知有打开的文档时，告诉它可以改写进那份文档。 */
    static String writingError(Throwable e) {
        return error(e) + (noSpace(e) && inOfficeTaskPane() ? LangText.of("可以改为直接写进当前打开的文档。",
                " The content can be written directly into the currently open document instead.") : "");
    }

    /** 是不是云端空间不够（没有空间或用满）：这类失败重试、换工具都没有用。 */
    static boolean outOfSpace(Throwable e) {
        return noSpace(e) || find(e, CloudQuotaFullException.class) != null;
    }

    private static boolean noSpace(Throwable e) {
        return find(e, CloudNoSpaceException.class) != null;
    }

    /** 行已登记、内容却没写成：连行带占位文件一起彻底删掉。只用于本次调用自己刚建的那一份；删不掉只记日志。 */
    static void discard(ProjectFileService files, ProjectFile created, Long userId) {
        try {
            files.permDelete(created.getId(), userId);
        } catch (Exception e) {
            log.warn("Could not discard the unfinished file {}", created.getId(), LogSafe.trace(e));
        }
    }

    static String withoutPaths(String text) {
        return text == null ? null : ABSOLUTE_PATH.matcher(text).replaceAll("…");
    }

    /** 失败原因，去掉绝对路径；没有说明时给异常类名，免得回一句 null。 */
    static String detail(Throwable e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) return e.getClass().getSimpleName();
        return withoutPaths(message);
    }

    /**
     * 当前对话是不是 Office / WPS 任务窗格：只有它的候选工具里有 office_*，而任务窗格总开在一份文档里。
     * 工作台对话判断不出有没有打开文档，不提这个建议。
     */
    private static boolean inOfficeTaskPane() {
        ToolContext ctx = ToolContextHolder.get();
        return ctx != null && ctx.sessionTools().stream().anyMatch(t -> t.name().startsWith("office_"));
    }

    private static <T extends Throwable> T find(Throwable e, Class<T> type) {
        for (int depth = 0; e != null && depth < 10; e = e.getCause(), depth++) {
            if (type.isInstance(e)) return type.cast(e);
        }
        return null;
    }
}
