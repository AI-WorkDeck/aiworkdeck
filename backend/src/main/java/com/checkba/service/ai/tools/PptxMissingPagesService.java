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
        // 补全过的再补一次不叠后缀：「汇报 (补全) (1)」→「汇报」
        base = base.replaceAll("( \\((补全|completed)\\)( \\(\\d+\\))?)+$", "");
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
        String taskId = null;
        Path temp = null;
        try {
            try {
                projectFileService.requireCloudSpaceForNewFile(projectId);
            } catch (Exception e) {
                if (NewFileFailure.outOfSpace(e)) {
                    return NewFileFailure.error(e);
                }
                throw e;
            }
            taskId = conversationId == null ? null
                    : backgroundTaskService.registerTask(conversationId, userId, TaskInfo.TaskType.PPTX_GENERATE, 10 * 60);
            PptxServiceClient.ModelConfig config = pptxTools.buildModelConfig(null);
            String name = completedName(original.getName());
            // 临时文件放在目标文件夹里：定名是原子改名，不能跨盘
            temp = pptxTools.tempNextTo(projectId, original.getParentId(), name);
            final String finalTaskId = taskId;
            PptxServiceClient.PptxGenerationResult result = pptxServiceClient.regenerateMissingPages(serviceProjectId,
                    language, temp.toString(), config, exportEditable, (progress, stage, message) -> {
                        if (finalTaskId != null) backgroundTaskService.updateProgress(finalTaskId, progress, message, stage);
                    });
            if (!result.isSuccess()) {
                // 出图失败带原因码（不含内容）；其他错误的原文可能带服务器路径，换成通用的话
                String error = result.getError() != null && result.getError().startsWith("Image generation failed")
                        ? result.getError() : "missing-slide retry failed";
                if (result.getError() != null && !result.getError().equals(error)) {
                    log.warn("Missing-slide retry failed: {}", LogSafe.chars(result.getError()));
                }
                if (taskId != null) backgroundTaskService.failTask(taskId, error);
                return "错误：PPTX 生成失败: " + error;
            }
            ProjectFile file;
            try {
                pptxTools.labelRegeneratedDeck(original, temp, userId, conversationId);
                file = pptxTools.saveRegeneratedDeck(temp, projectId, original.getParentId(), name, serviceProjectId, language);
            } catch (Exception e) {
                // 异常文字里有服务器路径，不回给用户（#2649 同款）
                log.warn("Completed PPTX could not be saved in project {}", projectId, LogSafe.trace(e));
                if (NewFileFailure.outOfSpace(e)) {
                    String reason = NewFileFailure.error(e);
                    if (taskId != null) backgroundTaskService.failTask(taskId, reason);
                    return reason;
                }
                String reason = com.checkba.service.LangText.of("PPT 已生成，但补好的文件没能存进项目文件夹，原文件没有改动。请再试一次。",
                        "The presentation was generated, but the completed file could not be saved to the project folder. The original file was not changed. Try again.");
                if (taskId != null) backgroundTaskService.failTask(taskId, reason);
                return com.checkba.service.LangText.of("错误：", "Error: ") + reason;
            }
            // 本次请求的会话刷新文件列表：这里在后台线程上，不能从线程取会话（#2649 同款）；
            // 登记已成功，通知前端失败不得把成功说成失败（dev-board#2706）
            try {
                editorBridgeService.sendClientAction("refresh_files", conversationId, null);
            } catch (Exception e) {
                log.warn("Completed PPTX saved (id={}), but file list refresh failed", file.getId(), LogSafe.trace(e));
            }
            if (taskId != null) {
                try {
                    backgroundTaskService.completeTask(taskId, serviceProjectId);
                } catch (Exception e) {
                    log.warn("Completed PPTX saved (id={}), but completeTask failed", file.getId(), LogSafe.trace(e));
                }
            }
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
            // 异常文字可能带服务器路径：只在日志里，回给用户的是一句通用的话
            String reason = com.checkba.service.LangText.of("补页时出错，原文件没有改动。请再试一次。",
                    "Something went wrong while adding the missing slides. The original file was not changed. Try again.");
            if (taskId != null) backgroundTaskService.failTask(taskId, reason);
            return com.checkba.service.LangText.of("错误：", "Error: ") + reason;
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (Exception ignored) { }
            }
        }
    }
}
