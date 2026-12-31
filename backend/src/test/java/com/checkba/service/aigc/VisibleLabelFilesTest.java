// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** New files carry the visible label, the question comes afterwards, and only our own line is taken out (dev-board#3062). */
class VisibleLabelFilesTest {

    @TempDir Path dir;
    private final Map<Long, byte[]> disk = new TreeMap<>();
    private final List<ProjectFile> rows = new ArrayList<>();
    private AigcFileLabels labels;
    private VisibleLabelService service;
    private VisibleLabelFiles files;

    @BeforeEach
    void setUp() throws Exception { on(AigcTestLabels.mainland(dir, true)); }

    private void on(AigcFileLabels labels) throws Exception {
        this.labels = labels;
        AccountService account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("acct-a");
        service = new VisibleLabelService(labels, VisibleLabelServiceTest.settings(new HashMap<>()), account, mock(TokenUsageRepository.class));
        ProjectFileRepository repository = mock(ProjectFileRepository.class);
        when(repository.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndCreatedAtAfter(eq(1L), any())).thenReturn(rows);
        ProjectFileService store = mock(ProjectFileService.class);
        when(store.getFileBytes(anyLong(), anyInt())).thenAnswer(i -> disk.get(i.<Long>getArgument(0)));
        when(store.overwriteBinaryContent(eq(1L), anyLong(), any(), eq(7L))).thenAnswer(i -> { disk.put(i.getArgument(1), i.getArgument(2)); return null; });
        files = new VisibleLabelFiles(service, AigcTestLabels.ledger(dir), repository, store);
    }

    private byte[] make(long id, String ext, String conversation) {
        byte[] made = labels.stamp(AigcTestLabels.sample(ext), ext, "create-file", 7L, conversation);
        put(id, ext, made);
        return made;
    }

    private void put(long id, String ext, byte[] bytes) {
        ProjectFile row = new ProjectFile();
        row.setId(id);
        row.setName("f" + id + "." + ext);
        row.setFileType(ext);
        rows.add(row);
        disk.put(id, bytes);
    }

    @SuppressWarnings("unchecked")
    private List<Object> listed() {
        return ((List<Map<String, Object>>) files.made(1L, 7L).get("files")).stream().map(f -> f.get("id")).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx"})
    @DisplayName("默认两种标识都有；选不加后只剩隐藏标识；改回又有")
    void aNewFileFollowsTheAnswer(String ext) {
        service.rememberTerms("v1");
        for (Boolean off : Arrays.asList(null, true, false)) {
            if (off != null) assertTrue(service.answer(off, "v1"));
            boolean visible = !Boolean.TRUE.equals(off);
            byte[] made = labels.stamp(AigcTestLabels.sample(ext), ext, "create-file", 7L, "c1");
            assertEquals(visible, AigcVisibleMark.on(made, ext));
            assertEquals(visible, AigcTestLabels.entryOf(made, ext, dir, "create-file").visible());
            assertEquals(visible, labels.labelsNewFiles());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"pdf", "png"})
    @DisplayName("PDF 和图片只有隐藏标识，账本不写可见标识这一项")
    void otherFormatsAreAsBefore(String ext) {
        assertNull(AigcTestLabels.entryOf(labels.stamp(AigcTestLabels.sample(ext), ext, "create-file", 7L, "c1"), ext, dir, "create-file").visible());
    }

    @Test
    @DisplayName("国际版、服务器、自建、自己的密钥与本机模型：文件原样，不问")
    void nothingChangesElsewhere() throws Exception {
        for (AigcFileLabels other : List.of(AigcTestLabels.international(dir), AigcTestLabels.mainland(dir, false),
                AigcTestLabels.of(false, "https://www.aiworkdeck.com", "cn", dir, true),
                AigcTestLabels.of(true, "https://self-hosted.example", "cn", dir, true))) {
            on(other);
            byte[] plain = AigcTestLabels.sample("docx");
            assertSame(plain, labels.stamp(plain, "docx", "create-file", 7L, "c1"));
            assertFalse(labels.labelsNewFiles());
            assertEquals(false, files.made(1L, 7L).get("ask"));
            assertEquals(List.of(), listed());
        }
    }

    @Test
    @DisplayName("已有隐藏标识的文件补上可见标识，不写第二份、不另记账")
    void aFileWithARecordKeepsItsNumber() {
        byte[] again = labels.stamp(AigcTestLabels.marked("docx", "old"), "docx", "create-file", 7L, "c1");
        assertTrue(AigcVisibleMark.on(again, "docx"));
        assertEquals("old", AigcTestLabels.numberIn(again, "docx"));
        assertFalse(Files.exists(dir.resolve("aigc-labels")));
    }

    @Test
    @DisplayName("条款没生效不问；AI 生成了文件才问；选过一次就不再问，条款变了再问")
    void theQuestionComesAfterTheFiles() {
        service.rememberTerms("v1");
        assertEquals(false, files.made(1L, 7L).get("ask"), "nothing made yet");
        service.rememberTerms("");
        make(11, "docx", "c1");
        assertEquals(false, files.made(1L, 7L).get("ask"));
        service.rememberTerms("v1");
        assertEquals(true, files.made(1L, 7L).get("ask"));
        assertEquals(false, files.made(1L, 8L).get("ask"), "someone else's files");
        service.answer(false, "v1");
        assertEquals(false, files.made(1L, 7L).get("ask"));
        service.rememberTerms("v2");
        assertEquals(true, files.made(1L, 7L).get("ask"));
    }

    @Test
    @DisplayName("只去掉刚才那一批里、我们加的那一行；没选不加时一个也不动")
    void onlyTheLastBatchAndOnlyOurLine() throws Exception {
        service.rememberTerms("v1");
        make(10, "docx", "earlier");
        for (long id = 11; id <= 13; id++) make(id, List.of("docx", "pptx", "xlsx").get((int) id - 11), "c1");
        put(14, "docx", AigcVisibleMark.add(AigcTestLabels.sample("docx"), "docx"));
        put(15, "pdf", labels.stamp(AigcTestLabels.sample("pdf"), "pdf", "create-file", 7L, "c1"));
        byte[] edited = make(16, "docx", "c1");
        try (var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument(new java.io.ByteArrayInputStream(edited)); var out = new java.io.ByteArrayOutputStream()) {
            doc.getParagraphs().get(0).createRun().setText("（已核）");
            doc.write(out);
            disk.put(16L, out.toByteArray());
        }
        labels.exportAnswer(AigcTestLabels.sample("docx"), 7L, "later", true, true);
        Map<Long, byte[]> before = new TreeMap<>(disk);
        Set<Long> all = Set.copyOf(disk.keySet());

        assertEquals(List.of(), files.remove(1L, all, 7L));
        assertEquals(List.of(), listed());
        assertEquals(before, disk);

        service.answer(true, "v1");
        assertEquals(List.of(11L, 12L, 13L), listed());
        assertEquals(List.of(11L), files.remove(1L, Set.of(11L), 7L), "only what the user was shown");
        assertEquals(List.of(12L, 13L), files.remove(1L, all, 7L));
        assertEquals(List.of(), listed());
        for (long id = 11; id <= 13; id++) {
            String ext = List.of("docx", "pptx", "xlsx").get((int) id - 11);
            assertFalse(AigcVisibleMark.on(disk.get(id), ext));
            assertEquals(AigcTestLabels.numberIn(before.get(id), ext), AigcTestLabels.numberIn(disk.get(id), ext));
        }
        for (long id : new long[]{10, 14, 15, 16}) assertSame(before.get(id), disk.get(id), "file " + id);
    }

    @Test
    @DisplayName("一周前的文件不算刚才")
    void oldFilesAreLeftAlone() {
        make(11, "docx", "c1");
        AigcLabelLedger ledger = AigcTestLabels.ledger(dir);
        assertEquals(1, ledger.lastLabelledFiles(7L, Instant.now().minus(Duration.ofDays(7))).size());
        assertEquals(0, ledger.lastLabelledFiles(7L, Instant.now().plusSeconds(1)).size());
    }

    @Test
    @DisplayName("去标识时出错的那份留着标识，其余照做")
    void oneFailureDoesNotStopTheRest() {
        service.rememberTerms("v1");
        make(11, "docx", "c1");
        make(12, "docx", "c1");
        service.answer(true, "v1");
        disk.put(11L, new byte[]{1});
        assertEquals(List.of(12L), files.remove(1L, Set.of(11L, 12L), 7L));
    }
}
