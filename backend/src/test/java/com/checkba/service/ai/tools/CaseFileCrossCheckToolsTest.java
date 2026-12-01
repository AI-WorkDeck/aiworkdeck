// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.config.AiContextProperties;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectFileTextCache;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectFileTextCacheRepository;
import com.checkba.service.DocumentTextService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.context.FileContentExtractorService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.file.ProjectFileTextCacheService;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** casefile_crosscheck 工具面（dev-board#1891）：读卷宗、OCR 缓存命中、回执形状。 */
class CaseFileCrossCheckToolsTest {

    private final ObjectMapper om = new ObjectMapper();
    private final ProjectFileRepository files = mock(ProjectFileRepository.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final DocumentTextService documentText = mock(DocumentTextService.class);
    private final FileContentExtractorService ocr = mock(FileContentExtractorService.class);
    private final ProjectFileService fileService = mock(ProjectFileService.class);
    private final List<ProjectFileTextCache> rows = new ArrayList<>();
    private CaseFileCrossCheckTools tools;

    @BeforeEach
    void setUp() throws Exception {
        ProjectContextHolder.setProjectId("1");
        ProjectContextHolder.setUserId(9L);
        when(members.hasReadPermission(1L, 9L)).thenReturn(true);

        ProjectFile complaint = file(10L, "起诉状.docx", "docx");
        ProjectFile photo = file(11L, "银行流水.jpg", "jpg");
        ProjectFile audio = file(12L, "庭审录音.mp3", "mp3");
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(1L)).thenReturn(List.of(complaint, photo, audio));

        when(documentText.stampOf(any())).thenAnswer(inv -> new DocumentTextService.FileStamp(1000L, 4096L));
        when(documentText.extractText(complaint)).thenReturn(
                "原告诉称：\n原告于3月5日通过银行转账向被告张三支付借款人民币50,000元。");
        when(ocr.isOcrSupported("银行流水.jpg")).thenReturn(true);
        when(fileService.getFileBytes(11L)).thenReturn(new byte[]{1, 2, 3});
        when(ocr.extractTextWithOcr(any(File.class), any(), any())).thenReturn(
                "交易日期 摘要 金额 对方户名\n2026-03-15 转账 50,000.00 张三\n");

        ProjectFileTextCacheRepository repo = mock(ProjectFileTextCacheRepository.class);
        when(repo.findByFileId(anyLong())).thenAnswer(inv -> rows.stream()
                .filter(r -> r.getFileId().equals(inv.getArgument(0))).findFirst());
        when(repo.save(any(ProjectFileTextCache.class))).thenAnswer(inv -> {
            ProjectFileTextCache row = inv.getArgument(0);
            if (row.getId() == null) {
                row.setId((long) rows.size() + 1);
                rows.add(row);
            }
            return row;
        });
        ProjectFileTextCacheService cache = new ProjectFileTextCacheService(repo, new AiContextProperties());
        ProjectFileTextExtractor extractor = new ProjectFileTextExtractor(documentText, ocr, fileService, cache, null);
        tools = new CaseFileCrossCheckTools(files, extractor, members);
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
        ToolContextHolder.clear();
    }

    private static ProjectFile file(long id, String name, String type) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(1L);
        f.setName(name);
        f.setFileType(type);
        f.setFilePath("p/" + name);
        f.setFileSize(1024L);
        f.setIsFolder(false);
        return f;
    }

    @Test
    @DisplayName("报出那一处日期冲突，带两边原文、证据文件与位置、修订建议；音频不参与")
    void reportsConflict() throws Exception {
        JsonNode j = om.readTree(tools.casefile_crosscheck(10L));

        assertEquals("起诉状.docx", j.at("/document/name").asText());
        assertEquals(1, j.get("checkedFiles").size());
        assertEquals("银行流水.jpg", j.at("/checkedFiles/0").asText());
        assertEquals(1, j.get("conflicts").size(), j.toString());
        JsonNode c = j.at("/conflicts/0");
        assertEquals("date", c.get("kind").asText());
        assertEquals("3月5日", c.at("/document/value").asText());
        assertEquals("2026-03-15", c.at("/evidence/value").asText());
        assertEquals("银行流水.jpg", c.at("/evidence/file").asText());
        assertEquals(11L, c.at("/evidence/fileId").asLong());
        assertEquals("第2行", c.at("/evidence/locator").asText());
        assertEquals("3月5日", c.at("/suggestedRevision/find").asText());
        assertEquals("3月15日", c.at("/suggestedRevision/replace").asText());
        assertTrue(j.get("instructions").asText().contains("修订"));
    }

    @Test
    @DisplayName("再核一次命中 OCR 缓存：图片只识别一次（不重复计费）")
    void secondRunHitsOcrCache() throws Exception {
        String first = tools.casefile_crosscheck(10L);
        String second = tools.casefile_crosscheck(10L);

        assertEquals(first, second);
        verify(ocr, times(1)).extractTextWithOcr(any(File.class), any(), any());
        assertTrue(rows.stream().anyMatch(r -> r.getFileId().equals(11L)
                && ProjectFileTextCache.SOURCE_OCR.equals(r.getSource())));
    }

    @Test
    @DisplayName("不传 docFileId 时用当前打开的文档；都没有就说清楚")
    void defaultsToActiveDocument() throws Exception {
        assertTrue(tools.casefile_crosscheck(null).startsWith("Error:"));

        ToolContextHolder.set(new ToolContext(1L, "c1", 9L, null, null, null, null, null, null, null, 10L));
        JsonNode j = om.readTree(tools.casefile_crosscheck(null));
        assertEquals(10L, j.at("/document/fileId").asLong());
        assertEquals(1, j.get("conflicts").size());
    }

    @Test
    @DisplayName("无读权限不读任何文件")
    void requiresReadPermission() {
        when(members.hasReadPermission(1L, 9L)).thenReturn(false);
        assertTrue(tools.casefile_crosscheck(10L).startsWith("Error:"));
        verifyNoInteractions(files, documentText, ocr);
    }
}
