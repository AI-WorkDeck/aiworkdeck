// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.*;
import com.checkba.repository.MeetingTranscriptAttemptRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.meeting.TranscriptSources;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 重复登记并成一条：标记、设置怎么合，引用改指到哪里（dev-board#3044）。 */
@DataJpaTest
@Import(DuplicateFileRows.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:duplicate-rows;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class DuplicateFileRowsTest {
    private static final LocalDateTime EARLY = LocalDateTime.of(2026, 5, 1, 9, 0);
    private static final LocalDateTime LATE = LocalDateTime.of(2026, 6, 1, 9, 0);

    @Autowired ProjectFileRepository files;
    @Autowired DuplicateFileRows duplicates;
    @Autowired EntityManager em;
    @Autowired MeetingTranscriptAttemptRepository attempts;

    private ProjectFile file(java.util.function.Consumer<ProjectFile> with) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(7L);
        f.setUserId(1L);
        f.setIsFolder(false);
        f.setIsDeleted(false);
        f.setName("合同.txt");
        f.setFilePath("projects/7/合同.txt");
        f.setSortOrder(0);
        with.accept(f);
        return files.saveAndFlush(f);
    }

    private static java.util.function.Consumer<ProjectFile> marked(LocalDateTime at, Long copy, Boolean guessed) {
        return f -> { f.setAiBlocked(true); f.setAiBlockedAt(at); f.setAiRedactedFileId(copy); f.setAiBlockGuessed(guessed); };
    }

    private ProjectFile merged(ProjectFile kept, ProjectFile... dropped) {
        DuplicateFileRows.mergeFields(files, kept, List.of(dropped));
        em.flush();
        em.clear();
        return files.findById(kept.getId()).orElseThrow();
    }

    /** 实体里每个像是存文件编号的字段都要登记：改指，或写明为什么不改。 */
    @Test void everyFieldThatHoldsAFileIdIsAccountedFor() {
        Set<String> known = new TreeSet<>(DuplicateFileRows.LEFT.keySet());
        known.addAll(DuplicateFileRows.BY_ID);
        known.addAll(DuplicateFileRows.BY_UID);
        known.addAll(DuplicateFileRows.ONE_PER_FILE.keySet());
        known.addAll(DuplicateFileRows.ID_LISTS);
        known.remove("ProjectFile.parentId");
        Set<String> found = new TreeSet<>();
        for (var entity : em.getMetamodel().getEntities()) {
            for (var field : entity.getAttributes()) {
                if (field.getJavaType() != Long.class && field.getJavaType() != long.class && field.getJavaType() != String.class) continue;
                if (field.getName().matches("(?i).*(file_?(id|uid)s?(json)?|folderid|transcriptRecordings)")) found.add(entity.getName() + "." + field.getName());
            }
        }
        assertEquals(known, found);
    }

    @Test void aMarkOnAnyRowWinsAndCountsFromNowWhenTheAiCouldStillReadOne() {
        ProjectFile kept = file(f -> { });
        LocalDateTime before = LocalDateTime.now().minusSeconds(1);
        ProjectFile now = merged(kept, file(marked(EARLY, null, true)), file(marked(LATE, 99L, null)));
        assertEquals(true, now.getAiBlocked());
        assertNull(now.getAiBlockGuessed(), "a lawyer's mark outweighs a guess");
        assertEquals(99L, now.getAiRedactedFileId());
        assertTrue(now.getAiBlockedAt().isAfter(before));
    }

    @Test void whenEveryRowWasMarkedTheLatestTimeStays() {
        ProjectFile now = merged(file(marked(LATE, null, true)), file(marked(EARLY, 99L, null)));
        assertEquals(LATE, now.getAiBlockedAt());
        assertNull(now.getAiBlockGuessed());
        assertEquals(99L, now.getAiRedactedFileId());
    }

    @Test void settingsComeAlongAndOwnOnesStay() {
        ProjectFile kept = file(f -> f.setMetaJson("{\"own\":1}"));
        ProjectFile now = merged(kept, file(f -> {
            f.setMetaJson("{\"other\":1}");
            f.setClientVisible(true);
            f.setSensitiveRecoveryFileId(55L);
            f.setWpsFileId("wps-2");
            f.setAiBlocked(false);
        }));
        assertEquals("{\"own\":1}", now.getMetaJson());
        assertEquals(false, now.getClientVisible(), "the kept row was not shared with the client");
        assertEquals(55L, now.getSensitiveRecoveryFileId());
        assertEquals("wps-2", now.getWpsFileId());
        assertEquals(false, now.getAiBlocked(), "a lawyer had decided the AI may read it");
    }

    /** 有一条不可见，就可能是律师撤回过：不替律师重新开给客户（dev-board#3044 复核）。 */
    @Test void theClientSeesItOnlyWhenEveryRowWasShared() {
        java.util.function.Consumer<ProjectFile> shared = f -> f.setClientVisible(true), hidden = f -> f.setClientVisible(false);
        assertEquals(false, merged(file(shared), file(hidden)).getClientVisible(), "the dropped row was not shared");
        assertEquals(false, merged(file(hidden), file(shared)).getClientVisible(), "the kept row was not shared");
        assertEquals(false, merged(file(shared), file(shared), file(hidden)).getClientVisible());
        assertEquals(true, merged(file(shared), file(shared)).getClientVisible());
        assertEquals(false, merged(file(hidden), file(hidden)).getClientVisible());
    }

    @Test void referencesPointToTheKeptRowWithoutBreakingOnePerFile() {
        ProjectFile kept = file(f -> { }), middle = file(f -> { }), dropped = file(f -> { });
        ProjectFile original = file(f -> { f.setName("原件.txt"); f.setAiRedactedFileId(dropped.getId()); f.setSensitiveRecoveryFileId(dropped.getId()); });
        FileTag both1 = tag(kept, 1), both2 = tag(dropped, 1), only = tag(dropped, 2);
        ExtractionCell plain = cell(kept, "c1", false), checked = cell(dropped, "c1", true), alone = cell(dropped, "c2", false);
        em.flush();

        // 先并给 middle，middle 又并给 kept
        duplicates.repoint(List.of(new DuplicateFileRows.Joined(middle, dropped), new DuplicateFileRows.Joined(kept, middle)));
        em.clear();

        assertNotNull(em.find(FileTag.class, both1.getId()));
        assertNull(em.find(FileTag.class, both2.getId()));
        assertEquals(kept.getId(), em.find(FileTag.class, only.getId()).getFileId());
        assertNull(em.find(ExtractionCell.class, plain.getId()), "a cell a lawyer has checked is not given up for an unchecked one");
        assertEquals(kept.getId(), em.find(ExtractionCell.class, checked.getId()).getFileId());
        assertEquals(kept.getId(), em.find(ExtractionCell.class, alone.getId()).getFileId());
        ProjectFile after = files.findById(original.getId()).orElseThrow();
        assertEquals(kept.getId(), after.getAiRedactedFileId());
        assertEquals(kept.getId(), after.getSensitiveRecoveryFileId());
    }

    private FileTag tag(ProjectFile f, long tag) {
        FileTag t = new FileTag();
        t.setFileId(f.getId());
        t.setTagId(tag);
        t.setCreatedBy(1L);
        t.setCreatedAt(EARLY);
        em.persist(t);
        return t;
    }

    private ExtractionCell cell(ProjectFile f, String column, boolean verified) {
        ExtractionCell c = new ExtractionCell();
        c.setPluginId("tabular-review");
        c.setProjectId(7L);
        c.setTableRef("t1");
        c.setFileId(f.getId());
        c.setColumnId(column);
        c.setVerified(verified);
        c.setUpdatedAt(EARLY);
        em.persist(c);
        return c;
    }

    @Test void aReviewTableKeepsItsRowsAndTheLawyersCells() {
        ProjectFile kept = file(f -> { }), dropped = file(f -> { });
        long k = kept.getId(), d = dropped.getId();
        PluginDoc doc = new PluginDoc();
        doc.setId("T1");
        doc.setPluginId("tabular-review");
        doc.setProjectId(7L);
        doc.setKind("table");
        doc.setName("表");
        doc.setCreatedAt(EARLY);
        doc.setUpdatedAt(EARLY);
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("row:" + k, "{\"order\":1}");
        entries.put("row:" + d, "{\"order\":2}");
        entries.put("rv:" + d + ":c1", "{\"v\":\"改过\"}");
        entries.put("row:900", "{\"groupFileIds\":[\"900\",\"" + d + "\",\"" + k + "\"]}");
        entries.put("col:c1", "{\"playbookFileId\":" + d + "}");
        doc.setEntryCount(entries.size());
        doc.setSizeChars(entries.entrySet().stream().mapToLong(e -> e.getKey().length() + e.getValue().length()).sum());
        em.persist(doc);
        entries.forEach((key, value) -> {
            PluginDocEntry e = new PluginDocEntry();
            e.setDocId("T1");
            e.setEntryKey(key);
            e.setEntryValue(value);
            e.setVersion(1);
            e.setUpdatedAt(EARLY);
            em.persist(e);
        });

        duplicates.repoint(List.of(new DuplicateFileRows.Joined(kept, dropped)));
        em.clear();

        Map<String, String> after = new HashMap<>();
        for (PluginDocEntry e : em.createQuery("select e from PluginDocEntry e", PluginDocEntry.class).getResultList()) after.put(e.getEntryKey(), e.getEntryValue());
        assertEquals(Map.of("row:" + k, "{\"order\":1}", "rv:" + k + ":c1", "{\"v\":\"改过\"}",
                "row:900", "{\"groupFileIds\":[\"900\",\"" + k + "\"]}", "col:c1", "{\"playbookFileId\":" + k + "}"), after);
        PluginDoc now = em.find(PluginDoc.class, "T1");
        assertEquals(4, now.getEntryCount());
        assertEquals(after.entrySet().stream().mapToLong(e -> e.getKey().length() + e.getValue().length()).sum(), now.getSizeChars());
    }

    @Test void aMentionedFileAndAnUndoPointToTheKeptRow() {
        ProjectFile kept = file(f -> { }), dropped = file(f -> { });
        long k = kept.getId(), d = dropped.getId();
        long inside = mention("{\"source\":\"project\",\"fileId\":" + d + ",\"fileName\":\"合同.txt\"}").getId();
        long other = mention("{\"source\":\"project\",\"fileId\":" + d + "0,\"fileName\":\"别的.txt\"}").getId();
        TabularBatchSnapshot undo = new TabularBatchSnapshot();
        undo.setId("S1");
        undo.setPluginId("tabular-review");
        undo.setProjectId(7L);
        undo.setTableId("T1");
        undo.setOperation("flag");
        undo.setCreatedAt(EARLY);
        undo.setBeforeJson("{\"rv:" + d + ":c1\":{\"v\":\"旧\"},\"rv:" + d + ":c2\":null,\"rv:" + d + ":c3\":{\"v\":\"去掉的\"},\"rv:" + k
                + ":c3\":{\"v\":\"留下的\"},\"rv:900:c1\":null}");
        em.persist(undo);

        duplicates.repoint(List.of(new DuplicateFileRows.Joined(kept, dropped)));
        em.clear();

        assertEquals("{\"source\":\"project\",\"fileId\":" + k + ",\"fileName\":\"合同.txt\"}", em.find(DocInsightEntity.class, inside).getRetrievalJson());
        assertEquals("{\"source\":\"project\",\"fileId\":" + d + "0,\"fileName\":\"别的.txt\"}", em.find(DocInsightEntity.class, other).getRetrievalJson());
        assertEquals("{\"rv:" + k + ":c1\":{\"v\":\"旧\"},\"rv:" + k + ":c2\":null,\"rv:" + k + ":c3\":{\"v\":\"留下的\"},\"rv:900:c1\":null}",
                em.find(TabularBatchSnapshot.class, "S1").getBeforeJson());
    }

    /** 由录音写成的文件（dev-board#484）：并掉的是它自己、那段录音，或转写时取过名字的材料，都不能让它变成可读或再也不可读。 */
    @Test void aTranscriptStillKnowsItsRecordingAndMaterials() {
        ProjectFile material = file(f -> f.setName("名单.docx")), material2 = file(f -> f.setName("名单.docx"));
        ProjectFile audio = file(f -> f.setName("会议.m4a")), audio2 = file(f -> f.setName("会议.m4a"));
        MeetingRecording meeting = new MeetingRecording();
        meeting.setProjectId(7L);
        meeting.setId(1L);
        MeetingTranscriptAttempt attempt = MeetingTranscriptAttempt.start(meeting, "platform", null);
        ReflectionTestUtils.setField(attempt, "delivery", MeetingTranscriptAttempt.ACCEPTED);
        ReflectionTestUtils.setField(attempt, "termsJson", "[{\"id\":\"t\",\"text\":\"林青\",\"source\":\"MATERIAL\",\"fileId\":" + material2.getId()
                + ",\"sourceVersion\":\"v\",\"start\":0,\"end\":2,\"enteredBy\":1,\"excluded\":false},"
                + "{\"id\":\"m\",\"text\":\"手填\",\"source\":\"MANUAL\",\"fileId\":null,\"start\":-1,\"end\":-1,\"enteredBy\":1,\"excluded\":false}]");
        em.persist(attempt);
        ProjectFile export = file(f -> f.setTranscriptSources("a-old"));
        ProjectFile export2 = file(f -> { f.setTranscriptSources(attempt.getAttemptId()); f.setTranscriptRecordings("5," + audio2.getId()); });
        List<ProjectFile> loaded = new ArrayList<>(List.of(export));

        DuplicateFileRows.mergeFields(files, export, List.of(export2));
        List<DuplicateFileRows.Joined> joined = List.of(new DuplicateFileRows.Joined(export, export2),
                new DuplicateFileRows.Joined(material, material2), new DuplicateFileRows.Joined(audio, audio2));
        duplicates.repoint(joined);
        DuplicateFileRows.repointLoaded(loaded, joined);
        em.flush();
        em.clear();

        ProjectFile now = files.findById(export.getId()).orElseThrow();
        assertEquals("a-old," + attempt.getAttemptId(), now.getTranscriptSources());
        assertEquals("5," + audio.getId(), now.getTranscriptRecordings());
        assertEquals("5," + audio.getId(), loaded.get(0).getTranscriptRecordings());
        assertEquals(Optional.of(Set.of(new TranscriptSources.Material(7L, material.getId()))),
                new TranscriptSources(attempts, null, new ObjectMapper()).materials(7L, List.of(attempt.getAttemptId())));
    }

    private DocInsightEntity mention(String retrieval) {
        DocInsightEntity e = new DocInsightEntity();
        e.setRunId(1L);
        e.setProjectId(7L);
        e.setDocFileId(900L);
        e.setKind(DocInsightEntity.KIND_DOC);
        e.setName("合同");
        e.setNormKey("合同");
        e.setRetrievalStatus(DocInsightEntity.RETRIEVAL_OK);
        e.setRetrievalJson(retrieval);
        em.persist(e);
        return e;
    }

    @Test void idListsKeepTheirForm() {
        Map<Long, Long> to = Map.of(12L, 3L);
        assertEquals("[3,120]", DuplicateFileRows.mapIds("[12, 3, 120]", to));
        assertEquals("3,120", DuplicateFileRows.mapIds("3,120,12", to));
        assertEquals("[1, 120]", DuplicateFileRows.mapIds("[1, 120]", to));
        assertEquals("", DuplicateFileRows.mapIds("", to));
    }
}
