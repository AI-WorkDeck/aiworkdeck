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
 * Regenerates only the slides of a generated deck that have no picture, then saves the whole deck over the same
 * project file (a version entry keeps the earlier one). Pages that already have a picture are not drawn again.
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
        ProjectFile file = fileId == null ? null : projectFileService.findFile(fileId).orElse(null);
        if (file == null || projectId == null || !projectId.equals(file.getProjectId())
                || Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())
                || file.getMetaJson() == null || file.getMetaJson().isBlank()) return null;
        try {
            String id = JSONUtil.parseObj(file.getMetaJson()).getStr(PptxTools.SERVICE_PROJECT_META);
            return id != null && id.matches("[A-Za-z0-9_-]{1,64}") ? id : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Runs the retry; returns the tool-style outcome text read by {@link com.checkba.service.ai.PptOutcome}.
     * The caller has checked write access and that {@link #serviceProjectOf} is not null.
     */
    public String retry(Long projectId, Long fileId, String conversationId, Long userId, boolean exportEditable,
                        String language) {
        String serviceProjectId = serviceProjectOf(projectId, fileId);
        if (serviceProjectId == null) return "错误：PPTX 已生成但找不到这份演示文稿的生成记录";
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
            ProjectFile file = projectFileService.overwriteBinaryContent(projectId, fileId, Files.readAllBytes(temp), userId);
            if (conversationId != null) {
                editorBridgeService.setCurrentConversationId(conversationId);
                try {
                    editorBridgeService.sendReloadFileAction(file);
                } finally {
                    editorBridgeService.clearCurrentConversationId();
                }
            }
            editorBridgeService.sendRefreshFilesAction();
            if (taskId != null) backgroundTaskService.completeTask(taskId, serviceProjectId);
            StringBuilder out = new StringBuilder(com.checkba.service.ai.PptOutcome.partialHeader(result));
            if (result.getMissingPages().isEmpty()) out.append("PPTX 生成成功！缺的页已补上。\n");
            out.append("- 文件名: ").append(file.getName()).append("\n")
               .append("- 页数: ").append(result.getPagesCount()).append("\n")
               .append("- 文件 ID: ").append(file.getId()).append("\n")
               .append("- PPTX服务项目ID: ").append(serviceProjectId).append("\n");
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
