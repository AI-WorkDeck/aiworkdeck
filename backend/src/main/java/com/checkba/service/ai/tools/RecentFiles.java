// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.LangText;
import com.checkba.service.assistant.AssistantPrompt;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 日程类工具末尾的一段（dev-board#2588）：不论日程里有没有东西，都写明文件里可能还有别的日期，并点名最近进来的文件。
 * 律师看得到的只有文件名与日期；文件 ID、用哪个工具看、「没读就不能说没有别的期限」只写给模型看（{@link ToolContext#noteToModel}）。
 * 真实模型复验：日程里有一条时模型就不再看文件，漏掉第二天的举证截止与后天的开庭。
 */
@Slf4j
final class RecentFiles {

    static final int DAYS = 14;
    static final int MAX = 8;

    private RecentFiles() {
    }

    /** 这一段只是附带的：查不出来就不附，不让日程查询跟着失败。日志只写异常类名，异常文字里可能有文件名。 */
    static String orNone(Long projectId, Supplier<String> note) {
        try {
            return note.get();
        } catch (RuntimeException e) {
            log.warn("Recent files of project {} not listed: {}", projectId, e.getClass().getName());
            return "";
        }
    }

    /**
     * 以换行开头。写给模型的那一份里，每行的写法与 list_matter_files 一致（DateSources 据此认）；名字像传票、通知的在前，其余最近的在前。
     *
     * @param readable 本人能不能看到这份文件；看不到的不列也不计数
     * @param seeRest  没列出的去哪里看（当前对话里真有的工具），只写给模型
     * @param zone     用户的时区：哪一天进来的按它算
     */
    static String note(Long projectId, ProjectFileRepository files, Predicate<ProjectFile> readable, String seeRest, LocalDateTime now,
                       java.time.ZoneId zone) {
        List<ProjectFile> all = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId);
        Set<Long> aiFiles = AiAssistantFiles.subtreeIds(projectId, files);
        Map<Long, ProjectFile> byId = new HashMap<>();
        all.forEach(f -> byId.put(f.getId(), f));
        LocalDateTime since = now.minusDays(DAYS);
        List<ProjectFile> recent = all.stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !"folder".equalsIgnoreCase(f.getFileType()))
                .filter(f -> !SensitiveRecoveryKit.isRecoveryFile(f.getName()) && !SensitiveRecoveryKit.isRecoveryFile(f.getFilePath()))
                .filter(f -> !aiFiles.contains(f.getId()))
                .filter(readable)
                .filter(f -> lastTouched(f) != null && !lastTouched(f).isBefore(since))
                .sorted(Comparator.comparing((ProjectFile f) -> AssistantPrompt.looksLikeNotice(f.getName()))
                        .thenComparing(RecentFiles::lastTouched).thenComparing(ProjectFile::getId).reversed())
                .toList();
        String may = LangText.of("\n这个案件的文件里可能还有日程以外的日期。", "\nThis matter's files may contain dates that are not on the schedule. ");
        if (recent.isEmpty()) {
            return may + LangText.of("最近 " + DAYS + " 天没有新进或更新的文件，更早的没有列出。",
                    "No files came in or changed in the last " + DAYS + " days; older ones are not listed.");
        }
        int shown = Math.min(MAX, recent.size());
        StringBuilder sb = new StringBuilder(may).append(LangText.of(
                "最近 " + DAYS + " 天进来或更新的文件（共 " + recent.size() + " 份" + (recent.size() > shown ? "，列出其中 " + shown + " 份" : "") + "）：\n",
                "Files that came in or changed in the last " + DAYS + " days (" + recent.size() + (recent.size() > shown ? ", " + shown + " listed" : "") + "):\n"));
        StringBuilder note = new StringBuilder(LangText.of("\n\n—— 系统说明，只给你看 ——\n上面这些文件：\n", "\n\n— Note from the system, for you only —\nThe files above:\n"));
        recent.subList(0, shown).forEach(f -> {
            String row = AssistantPrompt.oneLine(FileTools.relativeProjectPath(f, byId), 200)
                    + LangText.of("，进来或更新于 ", ", came in or updated ") + day(lastTouched(f), zone) + '\n';
            sb.append("- ").append(row);
            note.append("- fileId=").append(f.getId()).append(LangText.of("，", ", ")).append(row);
        });
        int more = recent.size() - shown;
        ToolContext.noteToModel(note.append(LangText.of("问到日期时，这些文件还没读就不能说没有别的期限" + (more > 0 ? "；没有列出的 " + more + " 份也算在内，" + seeRest : "") + "。",
                "When asked about dates, do not say there are no other deadlines until these files have been read."
                        + (more > 0 ? " That includes the " + more + " not listed; " + seeRest + "." : ""))).toString());
        return sb.toString();
    }

    /** 库里的时间是这台机器的当地时间，换成用户的日子（服务器按站点时区）。 */
    static java.time.LocalDate day(LocalDateTime at, java.time.ZoneId zone) {
        return at.atZone(java.time.ZoneId.systemDefault()).withZoneSameInstant(zone).toLocalDate();
    }

    /** 进来或更新的时间，取较晚的：导入的文件可能带着原来的更新时间。 */
    static LocalDateTime lastTouched(ProjectFile f) {
        LocalDateTime created = f.getCreatedAt(), updated = f.getUpdatedAt();
        return created == null || updated != null && updated.isAfter(created) ? updated : created;
    }
}
