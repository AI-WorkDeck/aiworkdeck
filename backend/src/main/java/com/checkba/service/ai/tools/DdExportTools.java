// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.repository.EvidenceLinkRepository;
import com.checkba.service.DdExportService;
import com.checkba.service.LangText;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 尽调交付件导出（dev-board#100 P2）的 AI 工具入口。核心逻辑全在 {@link DdExportService}，
 * 这里只做 docFileId 缺省时的自动定位与面向模型的摘要文案。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class DdExportTools implements AgentToolComponent {

    /** 交付件的默认名都不带编号，结尾出现「 (n)」就是名字被占着、另存了一份。 */
    private static final Pattern NUMBERED = Pattern.compile(" \\(\\d+\\)\\.\\w+$");

    private final DdExportService ddExportService;
    private final EvidenceLinkRepository evidenceLinkRepository;

    @ToolMeta(displayName = "导出尽调交付件", category = "document", fileEffect = "ADDED")
    @Tool("导出尽调报告的交付件到项目 _交付件/ 文件夹（不覆盖同名旧件，另存带编号的一份）。kind=docket 底稿目录（按章节列出每份被引底稿及其反向引用的段落）、" +
          "verify-plan 查验计划（按查验方式 written_review/written_statement/web_check/third_party/interview 归类文件与对应段落）、" +
          "gaps 缺口清单（正文里的【待补：…】占位符 + 项目里状态为 orphan 的证据链接）。数据源是既有的 EvidenceLink 关联表与项目文件，" +
          "不需要安装尽调插件。")
    public String dd_export(
            @P("导出种类：docket / verify-plan / gaps") String kind,
            @P(value = "导出格式：docx 或 xlsx，缺省 docx", required = false) String format,
            @P(value = "报告所在的项目文件 ID；缺省时若项目里只有一份带底稿关联的文档会自动使用它，" +
                    "否则会报错并列出候选，需要你显式指定", required = false) Long docFileId,
            Long projectId,
            Long userId
    ) {
        log.info("Tool: dd_export called kind={}, format={}, docFileId={}", LogSafe.choice(kind), LogSafe.choice(format), docFileId);
        try {
            Long resolvedDocFileId = docFileId != null ? docFileId : resolveSoleDocFileId(projectId);
            DdExportService.ExportResult r = ddExportService.export(userId, projectId, resolvedDocFileId, kind, format);
            String message = String.format(LangText.of("已生成交付件：%s（文件ID: %d，共 %d 条）。可用 extract_file_text 或 doc_open_file 查看。",
                    "Deliverable created: %s (file ID: %d, %d rows). View it with extract_file_text or doc_open_file."),
                    r.path(), r.fileId(), r.rows());
            if (NUMBERED.matcher(r.path()).find()) {
                message += LangText.of("同名的旧文件没有改动，这次另存为带编号的新文件；请把实际文件名告诉用户。",
                        " The existing file with the same name was not changed; this export was saved as a new numbered file. "
                                + "Tell the user the actual file name.");
            }
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                    java.util.Map.of("status", "success", "db_id", r.fileId(), "message", message));
        } catch (Exception e) {
            log.error("dd_export failed", e);
            return NewFileFailure.outOfSpace(e) ? NewFileFailure.error(e) : "Error: " + NewFileFailure.detail(e);
        }
    }

    /** 项目里恰好只有一份带底稿关联的文档时才能自动定位，否则要求模型显式指定。 */
    private Long resolveSoleDocFileId(Long projectId) {
        List<Long> candidates = evidenceLinkRepository.findDistinctDocFileIdsByProjectId(projectId);
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("项目里还没有任何证据链接（EvidenceLink），无法自动确定报告文件，请显式传 docFileId。");
        }
        if (candidates.size() > 1) {
            throw new IllegalArgumentException("项目里有多份带底稿关联的文档，请显式指定 docFileId，候选：" + candidates);
        }
        return candidates.get(0);
    }
}
