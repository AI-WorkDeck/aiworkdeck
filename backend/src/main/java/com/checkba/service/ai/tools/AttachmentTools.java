// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.repository.ProjectAiMessageAttachmentRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** Pages the persisted attachment manifest without expanding every filename into the model context. */
@Component
@RequiredArgsConstructor
public class AttachmentTools implements AgentToolComponent {
    private final ProjectAiMessageRepository messages;
    private final ProjectAiMessageAttachmentRepository attachments;
    private final com.checkba.service.ProjectMemberService projectMembers;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    @ToolMeta(displayName = "列出本轮附件", category = "file")
    @Tool("列出本会话某条用户消息的附件（最多 100 条引用，不含内容）。\n"
            + "messageId 取自附件清单；首页 afterId 传 0 或省略，之后按 nextAfterId 翻页。文件或文件夹的内容用 extract_file_text 读。")
    public String list_attached_files(
            @P("附件清单里的消息 ID") Long messageId,
            @P(value = "可选。上一页返回的 nextAfterId；首页省略或传 0", required = false) Long afterId,
            Long userId, Long projectId, String conversationId) {
        if (messageId == null || userId == null || projectId == null || conversationId == null) return denied();
        var message = messages.findById(messageId).orElse(null);
        if (message == null || !"USER".equals(message.getRole())
                || !Objects.equals(message.getUserId(), userId)
                || !Objects.equals(message.getProjectId(), projectId)
                || !Objects.equals(message.getConversationId(), conversationId)
                || !projectMembers.hasReadPermission(projectId, userId)) return denied();
        long cursor = afterId == null ? 0 : Math.max(0, afterId);
        var rows = attachments.findPageAfter(messageId, cursor, PageRequest.of(0, 101));
        if (rows.isEmpty() && cursor == 0) {
            return AttachmentMessages.error("manifestUnavailable");
        }
        StringBuilder result = new StringBuilder(AttachmentMessages.text("manifestHeader"));
        int shown = 0;
        long next = cursor;
        for (var row : rows) {
            String line = "[" + row.getKind() + "] fileId=" + row.getFileId() + " name="
                    + safeName(nameForAi(row)) + "\n";
            if (shown == 100 || (shown > 0 && result.length() + line.length() > 12000)) break;
            result.append(line);
            next = row.getId();
            shown++;
        }
        if (shown < rows.size()) {
            result.append("nextAfterId=").append(next).append("\n")
                    .append("list_attached_files(messageId=").append(messageId)
                    .append(", afterId=").append(next).append(")\n");
        } else {
            result.append(AttachmentMessages.text("manifestEnd"));
        }
        return result.toString();
    }

    /** A file the lawyer keeps from the AI is listed with the refusal, not with its name (dev-board#2801). */
    private String nameForAi(com.checkba.model.entity.ProjectAiMessageAttachment row) {
        String id = row.getFileId() == null ? "" : row.getFileId().trim();
        String refusal = !id.matches("[0-9]{1,18}") ? null
                : com.checkba.service.ProjectFileAccessService.aiRefusal(fileAccess, Long.valueOf(id));
        return refusal == null ? row.getName() : refusal;
    }

    private static String denied() {
        return AttachmentMessages.error("manifestDenied");
    }

    private static String safeName(String name) {
        if (name == null) return "";
        String clean = name.replace('\n', ' ').replace('\r', ' ');
        int end = clean.offsetByCodePoints(0, Math.min(300, clean.codePointCount(0, clean.length())));
        return end < clean.length() ? clean.substring(0, end) + "…" : clean;
    }
}
