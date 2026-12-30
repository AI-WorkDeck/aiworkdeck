// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.LocalProjectFileChangeService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectPresence;
import com.checkba.service.ai.AiDocxExportService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 把一次交办的结果存成项目里的新 docx：「AI Assistant Files/交办/&lt;标题&gt; &lt;yyyy-MM-dd HHmm&gt;.docx」。
 * 同名自动编号（RENAME），从不覆盖；引擎不碰任何已有文件。调用方须已建好界面语言作用域。
 */
@Component
class AssignmentOutputs {

    /** AI 写入的行用的占位作者（同 FileTools.AGENT_USER_ID）；新文件扫描据此排除。 */
    static final Long AGENT_USER_ID = 10001L;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm");
    private static final DateTimeFormatter TIME_ONLY = DateTimeFormatter.ofPattern("HHmm");
    private static final DateTimeFormatter SHORT_STAMP = DateTimeFormatter.ofPattern("MMdd-HHmm");
    private static final int MAX_BASE_TITLE_CHARS = 22;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ProjectFileService files;
    private final ProjectFileRepository fileRepository;
    private final AiDocxExportService docx;
    private final ProjectStorageResolver storage;
    private final LocalProjectFileChangeService localChanges;
    private final WorkSessionService workSessionService;

    AssignmentOutputs(ProjectFileService files, ProjectFileRepository fileRepository, AiDocxExportService docx,
                      ProjectStorageResolver storage, LocalProjectFileChangeService localChanges) {
        this(files, fileRepository, docx, storage, localChanges, null);
    }

    @Autowired
    AssignmentOutputs(ProjectFileService files, ProjectFileRepository fileRepository, AiDocxExportService docx,
                      ProjectStorageResolver storage, LocalProjectFileChangeService localChanges,
                      @Nullable WorkSessionService workSessionService) {
        this.files = files;
        this.fileRepository = fileRepository;
        this.docx = docx;
        this.storage = storage;
        this.localChanges = localChanges;
        this.workSessionService = workSessionService;
    }

    private ProjectPresence presence;

    @Autowired(required = false)
    void setPresence(ProjectPresence presence) {
        this.presence = presence;
    }

    /** 存进文件夹的那一份；written=false 表示沿用这次运行早先存好的。 */
    private record Stored(ProjectFile file, boolean written) {}

    /** 案卷已删时什么都不建，返回 null（dev-board#3032）。版本留存要等版本库的锁，必须放在案卷锁之外。 */
    ProjectFile save(AssistantAssignment assignment, AssistantAssignmentRun run, AssignmentPrompt.Entry entry, LocalDateTime now) {
        Long projectId = run.getProjectId();
        Stored stored = presence == null ? store(assignment, run, entry, now)
                : presence.write(projectId, null, () -> store(assignment, run, entry, now));
        if (stored == null) return null;
        if (!stored.written()) return stored.file();
        try {
            if (storage.hasLocalRoot(projectId)) localChanges.filesChanged(projectId);
        } catch (RuntimeException ignored) {
            // 刷新文件树只是提示，失败不影响已经存好的文件
        }
        // Round-6 P1 #2: 交办草稿落盘后立刻以 AI 身份留存版本，避免两分钟后的防抖自动存档在律师只读打开/接受时
        // 错记成律师「修改了《…》」。
        if (workSessionService != null) {
            try {
                workSessionService.commitAiRound(projectId, run.getUserId(), false);
            } catch (RuntimeException ignored) {
                // 版本记录异常绝不阻断交办产出交付
            }
        }
        return stored.file();
    }

    private Stored store(AssistantAssignment assignment, AssistantAssignmentRun run, AssignmentPrompt.Entry entry, LocalDateTime now) {
        Long projectId = run.getProjectId();
        ProjectFile folder = files.ensureFolderPath(projectId, AGENT_USER_ID,
                List.of(AiAssistantFiles.FOLDER_NAME, AssignmentTexts.folderName()));
        String rawTitle = safeName(withoutDates(entry.title() == null || entry.title().isBlank() ? assignment.getTitle() : entry.title()));
        String baseTitle = withDraftTag(compactTitle(rawTitle));
        // 文件名的时间取这次运行开跑的时刻，不取收尾的时刻（走查 W3）；
        // dev-board#2509 Round-2 P1: 默认用简短干净的草稿名（不拼冗长的 2026-12-19 2159），仅在同名冲突时追加短时间后缀。
        LocalDateTime stamp = run.getStartedAt() != null ? run.getStartedAt() : now;
        String defaultName = baseTitle + ".docx";
        String legacyName = rawTitle + " " + stamp.format(STAMP) + ".docx";
        // Round-5 P1 #4(a): 居中粗体 H1 标题居首，紧随其后为柔和灰字浅底的 AI 未经审核与依据文件元数据块，再接正文
        String markdown = buildDraftMarkdown(rawTitle, entry);
        // 同一次运行已经存过一份（kill matrix row 51 / 走查 W3）：
        //   元数据里记着这次运行 → 新流程一次建成、内容完整，直接沿用；
        //   同名（默认名或旧流程的带时间戳名）、在交办文件夹里、没有任何运行号 → 是这次运行自己没写完的那份
        //   （旧流程的空白模板、或文件夹监听抢先收进来的同一文件，谁建的行都一样），用完整内容整篇覆盖并补上元数据。
        //   别的文件（带别的运行号、名字不同）一概不碰。
        List<ProjectFile> siblings = fileRepository.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(projectId, folder.getId());
        ProjectFile row = null;
        java.util.Set<String> existingNames = new java.util.HashSet<>();
        for (ProjectFile existing : siblings) {
            if (!Boolean.TRUE.equals(existing.getIsFolder()) && existing.getName() != null) {
                existingNames.add(existing.getName());
            }
            if (isOutputOf(existing.getMetaJson(), run.getId())) return new Stored(existing, false);
            if (row == null && !Boolean.TRUE.equals(existing.getIsFolder()) && !hasRunId(existing.getMetaJson())
                    && (defaultName.equals(existing.getName()) || legacyName.equals(existing.getName()))) {
                row = existing;
            }
        }
        String name = resolveNonCollidingName(baseTitle, stamp, existingNames);
        if (row != null) {
            ProjectFile full = docx.overwriteMarkdownDocx(projectId, row.getId(), AGENT_USER_ID, markdown,
                    run.getUserId(), run.getConversationId());
            ProjectFile fresh = fileRepository.findById(full.getId()).orElse(full);
            fresh.setMetaJson(mergedMeta(fresh.getMetaJson(), assignment.getId(), run.getId()));
            row = fileRepository.save(fresh);
        } else {
            // 先生成完整内容，再一次建好文件行（带元数据）和磁盘文件：文件夹里不出现空白那一刻
            row = docx.exportMarkdownToDocxComplete(projectId, folder.getId(), AGENT_USER_ID, name, markdown,
                    mergedMeta(null, assignment.getId(), run.getId()), run.getUserId(), run.getConversationId());
        }
        return new Stored(row, true);
    }

    private static final java.util.regex.Pattern LEADING_H1 =
            java.util.regex.Pattern.compile("(?s)^[ \\t]*(#[ \\t]+\\S[^\\r\\n]*)(?:\\r?\\n(.*))?$");

    /**
     * 拼出交办草稿的 Markdown：居中粗体一级标题置顶，紧接柔和样式的 AI 未审提示与依据文件元数据块，
     * 首页无需滚动即可看到未审声明，同时版面达到律所合伙人阅读标准（Round-5 P1 #4a）。
     */
    static String buildDraftMarkdown(String fallbackTitle, AssignmentPrompt.Entry entry) {
        String body = entry == null || entry.body() == null ? "" : entry.body().stripLeading();
        String headingLine;
        String restBody;
        java.util.regex.Matcher m = LEADING_H1.matcher(body);
        if (m.matches()) {
            headingLine = m.group(1).strip();
            restBody = m.group(2) == null ? "" : m.group(2).stripLeading();
        } else {
            String title = fallbackTitle == null || fallbackTitle.isBlank() ? AssignmentTexts.sourceName() : fallbackTitle.strip();
            headingLine = "# " + title;
            restBody = body;
        }
        StringBuilder notice = new StringBuilder(AssignmentTexts.documentNote());
        if (entry != null && entry.basis() != null && !entry.basis().isBlank()) {
            notice.append("\n\n").append(entry.basis().strip());
        }
        StringBuilder out = new StringBuilder();
        out.append(headingLine)
                .append("\n\n")
                .append(AiDocxExportService.NOTICE_BLOCK_START).append('\n')
                .append(notice).append('\n')
                .append(AiDocxExportService.NOTICE_BLOCK_END);
        if (!restBody.isEmpty()) {
            out.append("\n\n").append(restBody);
        }
        return out.toString();
    }

    static String mergedMeta(String existing, Long assignmentId, Long runId) {
        ObjectNode node;
        try {
            node = existing == null || existing.isBlank() ? JSON.createObjectNode()
                    : (JSON.readTree(existing) instanceof ObjectNode o ? o : JSON.createObjectNode());
        } catch (Exception e) {
            node = JSON.createObjectNode();
        }
        node.put("origin", "assignment");
        node.put("assignmentId", assignmentId);
        node.put("runId", runId);
        return node.toString();
    }

    static boolean hasRunId(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) return false;
        try {
            return JSON.readTree(metaJson).hasNonNull("runId");
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isOutputOf(String metaJson, Long runId) {
        if (metaJson == null || metaJson.isBlank() || runId == null) return false;
        try {
            var node = JSON.readTree(metaJson);
            return "assignment".equals(node.path("origin").asText("")) && node.path("runId").asLong(-1) == runId;
        } catch (Exception e) {
            return false;
        }
    }

    /** 文件名后面会接运行时间；标题里自带的日期去掉，免得「2026-12-18 本案进展简报 2026-12-18 0503.docx」。 */
    private static final java.util.regex.Pattern DATE_FRAGMENT = java.util.regex.Pattern.compile(
            "[（(\\[【]?\\s*(?:\\d{4}\\s*[-./年]\\s*\\d{1,2}\\s*[-./月]\\s*\\d{1,2}\\s*日?|\\d{4}\\s*年\\s*\\d{1,2}\\s*月"
                    + "|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日|\\d{8})\\s*[)）\\]】]?");

    static String withoutDates(String title) {
        if (title == null) return null;
        String s = DATE_FRAGMENT.matcher(title).replaceAll(" ");
        s = s.replaceAll("[（(\\[【]\\s*[)）\\]】]", " ").replaceAll("\\s+", " ").strip();
        s = s.replaceAll("^[\\s\\-–—_·:：,，]+|[\\s\\-–—_·:：,，]+$", "").strip();
        return s.isEmpty() ? title.strip() : s;
    }

    static String safeName(String title) {
        String s = title == null ? "" : title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").strip();
        s = s.replaceAll("^\\.+", "").strip();
        if (s.length() > AssignmentPrompt.MAX_TITLE) s = s.substring(0, AssignmentPrompt.MAX_TITLE).strip();
        return s.isEmpty() ? AssignmentTexts.sourceName() : s;
    }

    static String compactTitle(String title) {
        if (title == null) return AssignmentTexts.sourceName();
        String s = title.strip();
        if (s.length() <= MAX_BASE_TITLE_CHARS) return s;
        return s.substring(0, MAX_BASE_TITLE_CHARS).strip();
    }

    static String withDraftTag(String title) {
        if (title == null || title.isBlank()) return com.checkba.service.LangText.of("交办草稿", "Standing Instruction Draft");
        String lower = title.toLowerCase(java.util.Locale.ROOT);
        if (title.contains("草稿") || lower.contains("draft")) return title;
        return com.checkba.service.LangText.isEnglish() ? title + " (Draft)" : title + "（草稿）";
    }

    static String resolveNonCollidingName(String baseTitle, LocalDateTime stamp, java.util.Set<String> existingNames) {
        String plain = baseTitle + ".docx";
        if (existingNames == null || !existingNames.contains(plain)) return plain;
        String withTime = baseTitle + " " + stamp.format(TIME_ONLY) + ".docx";
        if (!existingNames.contains(withTime)) return withTime;
        return baseTitle + " " + stamp.format(SHORT_STAMP) + ".docx";
    }
}
