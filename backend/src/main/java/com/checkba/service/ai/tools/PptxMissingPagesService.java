// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import cn.hutool.json.JSONUtil;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.ai.TaskInfo;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.util.LogSafe;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Regenerates only the slides of a generated deck that have no picture and saves the completed deck as a NEW project
 * file next to the original (free name, e.g. 「汇报 (补全).pptx」). The original is never overwritten: it may have been
 * edited since it was generated, or have unsaved changes open in the editor. Pages that already have a picture are
 * not drawn again; an editable export runs over the whole deck again (that part does call the image model).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PptxMissingPagesService {

    private final PptxTools pptxTools;
    private final PptxServiceClient pptxServiceClient;
    private final ProjectFileService projectFileService;
    private final BackgroundTaskService backgroundTaskService;
    private final EditorBridgeService editorBridgeService;

    /** The deck's PPT service project id, or null when the file is not a generated deck of this project. */
    public String serviceProjectOf(Long projectId, Long fileId) {
        String id = meta(projectId, fileId, PptxTools.SERVICE_PROJECT_META);
        return id != null && id.matches("[A-Za-z0-9_-]{1,64}") ? id : null;
    }

    /** Output language recorded when the deck was generated (zh/en/ja); null for decks made before 0.99.0. */
    String languageOf(Long projectId, Long fileId) {
        String lang = meta(projectId, fileId, PptxTools.LANGUAGE_META);
        return lang != null && lang.matches("[A-Za-z-]{2,10}") ? lang : null;
    }

    private String meta(Long projectId, Long fileId, String key) {
        ProjectFile file = fileId == null ? null : projectFileService.findFile(fileId).orElse(null);
        if (file == null || projectId == null || !projectId.equals(file.getProjectId())
                || Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())
                || file.getMetaJson() == null || file.getMetaJson().isBlank()) return null;
        try {
            return JSONUtil.parseObj(file.getMetaJson()).getStr(key);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 「汇报.pptx」 → 「汇报 (补全).pptx」 / "deck.pptx" → "deck (completed).pptx"; the free-name rule adds (n) if taken. */
    static String completedName(String original) {
        String base = original == null || original.isBlank() ? "presentation" : original.replaceAll("(?i)\\.pptx$", "");
        return base + com.checkba.service.LangText.of(" (补全)", " (completed)") + ".pptx";
    }

    /**
     * Runs the retry; returns the tool-style outcome text read by {@link com.checkba.service.ai.PptOutcome}.
     * The caller has checked write access and that {@link #serviceProjectOf} is not null. {@code requestedLanguage}
     * is only used for decks that have no recorded language.
     */
    public String retry(Long projectId, Long fileId, String conversationId, Long userId, boolean exportEditable,
                        String requestedLanguage) {
        String serviceProjectId = serviceProjectOf(projectId, fileId);
        if (serviceProjectId == null) return "错误：PPTX 已生成但找不到这份演示文稿的生成记录";
        ProjectFile original = projectFileService.findFile(fileId).orElse(null);
        if (original == null) return "错误：PPTX 已生成但找不到这份演示文稿的生成记录";
        String recorded = languageOf(projectId, fileId);
        String language = recorded != null ? recorded : requestedLanguage != null && !requestedLanguage.isBlank() ? requestedLanguage : "zh";
        String taskId = conversationId == null ? null
                : backgroundTaskService.registerTask(conversationId, userId, TaskInfo.TaskType.PPTX_GENERATE, 10 * 60);
        Path temp = null;
        try {
            PptxServiceClient.ModelConfig config = pptxTools.buildModelConfig(null);
            temp = Files.createTempFile("awd-ppt-retry-", ".pptx");
            final String finalTaskId = taskId;
            PptxServiceClient.PptxGenerationResult result = pptxServiceClient.regenerateMissingPages(serviceProjectId,
                    language, temp.toString(), config, exportEditable, (progress, stage, message) -> {
                        if (finalTaskId != null) backgroundTaskService.updateProgress(finalTaskId, progress, message, stage);
                    });
            if (!result.isSuccess()) {
                if (taskId != null) backgroundTaskService.failTask(taskId, result.getError());
                return "错误：PPTX 生成失败: " + result.getError();
            }
            ProjectFile file = pptxTools.saveRegeneratedDeck(temp, projectId, original.getParentId(),
                    completedName(original.getName()), serviceProjectId, language);
            // 本次请求的会话刷新文件列表：这里在后台线程上，不能从线程取会话（#2649 同款）
            editorBridgeService.sendClientAction("refresh_files", conversationId, null);
            if (taskId != null) backgroundTaskService.completeTask(taskId, serviceProjectId);
            StringBuilder out = new StringBuilder(com.checkba.service.ai.PptOutcome.partialHeader(result));
            if (!result.isPartial()) out.append("PPTX 生成成功！缺的页已补上。\n");
            out.append("- 文件名: ").append(file.getName()).append("\n")
               .append("- 页数: ").append(result.getPagesCount()).append("\n")
               .append("- 文件 ID: ").append(file.getId()).append("\n")
               .append("- PPTX服务项目ID: ").append(serviceProjectId).append("\n")
               .append(com.checkba.service.ai.PptOutcome.SAVED_AS_NEW_LINE).append(original.getName()).append("\n");
            return out.toString();
        } catch (com.checkba.service.account.AccountException e) {
            if (taskId != null) backgroundTaskService.failTask(taskId, e.getMessage());
            throw e;
        } catch (com.checkba.exception.FeatureNotConfiguredException e) {
            if (taskId != null) backgroundTaskService.failTask(taskId, e.getMessage());
            return com.checkba.service.ai.PptOutcome.notStarted(e.getFeature(), e.getMessage());
        } catch (Exception e) {
            log.error("Missing-page retry failed", LogSafe.trace(e));
            if (taskId != null) backgroundTaskService.failTask(taskId, e.getMessage());
            return "错误：PPTX 生成过程中出错: " + e.getMessage();
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (Exception ignored) { }
            }
        }
    }
}
