// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.ProjectRepoService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/** 归档不带「打开文件 / 打开网页」的时长记录：真库查询 + 真导出 + Java 与独立 Node 两套核验。 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:archive-activity-scope-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class MatterArchiveActivityScopeTest {

    private static final long PROJECT_ID = 42L;
    private static final List<String> EXCLUDED =
            List.of("OPEN_FILE", "OPEN_URL", "CLOSE_FILE", "CLOSE_URL", "PAGE_VIEW", "WORK");
    private static final String SCOPE_NOTE =
            "操作记录不含打开文件和网页的时长记录，且仅含系统保留期内的操作记录 / "
            + "The event list excludes time records of opened files and web pages and contains only events within the system retention period";

    @TempDir
    Path tempDir;

    @Autowired
    private UserActivityLogRepository repository;
    @Autowired
    private JdbcTemplate jdbc;

    private final ObjectMapper mapper = new ObjectMapper();
    private MatterArchiveExportService exportService;
    private MatterArchiveVerifyService verifyService;

    @BeforeEach
    void setUp() {
        // 实体上 action_type 是 NOT NULL；放开它，才能摆出老库里可能有的 null 行。DDL 先于插入（H2 的 DDL 会提交事务）。
        jdbc.execute("alter table user_activity_log alter column action_type drop not null");

        ProjectRepository projects = Mockito.mock(ProjectRepository.class);
        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUid("matter-uid-42");
        project.setName("Scope Matter");
        when(projects.findById(PROJECT_ID)).thenReturn(Optional.of(project));
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(tempDir.resolve("data").toString());
        props.getLocal().setTemplatePath(tempDir.resolve("template.docx").toString());
        ProjectStorageResolver storage = new ProjectStorageResolver(props, projects);
        ArchiveSigningKeyService keys = new ArchiveSigningKeyService(storage, "");
        exportService = new MatterArchiveExportService(
                projects, Mockito.mock(ProjectFileRepository.class), storage, new ProjectRepoService(storage), keys);
        exportService.setActivityLogRepositoryForTest(repository);
        verifyService = new MatterArchiveVerifyService(keys);
    }

    // 相对当前时间：导出只取保留期内的行，写死日期的话测试半年后会自己变红。
    private static final LocalDateTime BASE = LocalDateTime.now().minusDays(1).withNano(0);
    private static final LocalDateTime SINCE = BASE.minusDays(1);

    private void insert(long projectId, String type, String target, int minute, Long duration, String meta) {
        insertAt(projectId, type, target, BASE.plusMinutes(minute), duration, meta);
    }

    private void insertAt(long projectId, String type, String target, LocalDateTime at, Long duration, String meta) {
        jdbc.update("insert into user_activity_log (user_id, project_id, action_type, target_name, timestamp, duration, meta_info)"
                        + " values (7, ?, ?, ?, ?, ?, ?)",
                projectId, type, target, at, duration, meta);
    }

    /** 六种排除类型各一条，中间夹三条要保留的（ai_tool 两条、类型为 null 一条），外加别的项目一条。 */
    private void insertMixedRows() {
        insert(PROJECT_ID, "OPEN_FILE", "opened-secret-draft.docx", 1, 987_654_321_001L, "{\"path\":\"opened-secret-draft.docx\"}");
        insert(PROJECT_ID, "ai_tool", "doc_replace_text", 2, 1_234L, "{\"ok\":true}");
        insert(PROJECT_ID, "OPEN_URL", "https://visited.example/page", 3, 987_654_321_002L, "{\"url\":\"https://visited.example/page\"}");
        insert(PROJECT_ID, "CLOSE_FILE", "closed-file.docx", 4, 987_654_321_003L, null);
        insert(PROJECT_ID, null, "untyped-row", 5, null, null);
        insert(PROJECT_ID, "CLOSE_URL", "https://closed.example/", 6, 987_654_321_004L, null);
        insert(PROJECT_ID, "PAGE_VIEW", "viewed-page", 7, 987_654_321_005L, null);
        insert(PROJECT_ID, "WORK", "work-session-row", 8, 987_654_321_006L, null);
        insert(PROJECT_ID, "ai_tool", "doc_insert_text", 9, 5L, null);
        insert(43L, "ai_tool", "other-matter-tool", 1, 5L, null);
    }

    @Test
    void archiveQueriesFilterInTheDatabaseAndKeepUntypedRows() {
        insertMixedRows();

        Page<UserActivityLog> first = repository.findForArchive(PROJECT_ID, SINCE, EXCLUDED, PageRequest.of(0, 2));
        Page<UserActivityLog> second = repository.findForArchive(PROJECT_ID, SINCE, EXCLUDED, PageRequest.of(1, 2));

        assertEquals(List.of("doc_replace_text", "untyped-row"),
                first.getContent().stream().map(UserActivityLog::getTargetName).toList());
        assertEquals(List.of("doc_insert_text"),
                second.getContent().stream().map(UserActivityLog::getTargetName).toList());
        assertNull(first.getContent().get(1).getActionType());
        assertEquals(3, first.getTotalElements());
        assertTrue(first.hasNext());
        assertFalse(second.hasNext());
        assertEquals(3, repository.countForArchive(PROJECT_ID, SINCE, EXCLUDED));
    }

    /** 同一时刻的行按 id 排，跨页才不重不漏。索引让同刻的行天然按 id 倒序读出，去掉查询里的 id 排序这里就会红。 */
    @Test
    void rowsAtTheSameInstantAreOrderedByIdAcrossPages() {
        jdbc.execute("create index if not exists same_instant_idx on user_activity_log (project_id, timestamp, id desc)");
        insert(PROJECT_ID, "ai_tool", "first", 1, null, null);
        insert(PROJECT_ID, "ai_tool", "second", 1, null, null);

        List<String> names = new ArrayList<>();
        for (int page = 0; page < 2; page++) {
            repository.findForArchive(PROJECT_ID, SINCE, EXCLUDED, PageRequest.of(page, 1))
                    .forEach(row -> names.add(row.getTargetName()));
        }
        assertEquals(List.of("first", "second"), names);
    }

    @Test
    void exportLeavesOutOpenedFileAndUrlRecordsAndSaysSo() throws Exception {
        insertMixedRows();
        // 上限恰好等于范围内的条数：被排除的行若计入总数，这里会误报截断。
        exportService.setTrailCapsForTest(100, 3, 100);

        byte[] zip = export();
        Map<String, byte[]> entries = unzip(zip);
        assertEquals(java.util.Set.of("manifest.json", "VERIFY.txt"), entries.keySet());
        String manifestText = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
        for (String leaked : List.of("opened-secret-draft", "visited.example", "closed-file", "closed.example",
                "viewed-page", "work-session-row", "987654321001", "987654321002", "987654321003", "987654321004", "987654321005", "987654321006", "other-matter-tool")) {
            assertFalse(manifestText.contains(leaked), "must not be in the manifest: " + leaked);
        }

        Map<String, Object> manifest = mapper.readValue(manifestText, new TypeReference<>() {});
        assertEquals("awd-matter-manifest-v1", manifest.get("schemaVersion"));
        Map<String, Object> trail = child(manifest, "activityTrail");
        List<Map<String, Object>> events = events(trail);
        assertEquals(3, events.size());
        Map<String, Object> tool = events.get(0);
        assertEquals("ai_tool", tool.get("actionType"));
        assertEquals("doc_replace_text", tool.get("targetName"));
        assertEquals(1234, tool.get("durationMs"));
        assertEquals("{\"ok\":true}", tool.get("metaInfo"));
        assertNull(events.get(1).get("actionType"));
        assertEquals("untyped-row", events.get(1).get("targetName"));
        assertEquals("doc_insert_text", events.get(2).get("targetName"));

        assertEquals(3, trail.get("exportedEventCount"));
        assertEquals(3, trail.get("totalEventCount"));
        assertEquals(Boolean.FALSE, trail.get("eventsComplete"));
        assertEquals(Boolean.FALSE, trail.get("eventsTruncated"));
        assertEquals(EXCLUDED, trail.get("excludedEventTypes"));
        assertEquals(SCOPE_NOTE, trail.get("eventsScopeNote"));
        Map<String, Object> summary = child(manifest, "summary");
        assertEquals(3, summary.get("activityEventCount"));
        assertEquals(3, summary.get("totalActivityEventCount"));
        assertEquals(Boolean.FALSE, summary.get("activityTruncated"));

        String verifyTxt = new String(entries.get("VERIFY.txt"), StandardCharsets.UTF_8);
        assertTrue(verifyTxt.contains(SCOPE_NOTE));
        assertFalse(verifyTxt.contains("Trail safety cap reached"));

        assertBothVerifiersAccept(zip, 3);
    }

    /** 清理任务还没跑到时，库里会有超过保留期的行；导出自己按保留期取，不靠清理。 */
    @Test
    void rowsPastTheRetentionPeriodAreLeftOutEvenWhenStillStored() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        insertAt(PROJECT_ID, "ai_tool", "expired-tool", now.minusDays(181), 5L, null);
        insertAt(PROJECT_ID, "ai_tool", "kept-tool", now.minusDays(179), 5L, null);
        // 上限等于应导出的条数：计数若没用同一个下限，这里会误报截断。
        exportService.setTrailCapsForTest(100, 1, 100);

        byte[] zip = export();
        String manifestText = new String(unzip(zip).get("manifest.json"), StandardCharsets.UTF_8);
        assertFalse(manifestText.contains("expired-tool"), "row past the retention period must not be exported");
        assertTrue(manifestText.contains("kept-tool"));
        Map<String, Object> manifest = mapper.readValue(manifestText, new TypeReference<>() {});
        Map<String, Object> trail = child(manifest, "activityTrail");
        assertEquals(1, trail.get("exportedEventCount"));
        assertEquals(1, trail.get("totalEventCount"));
        assertEquals(Boolean.FALSE, trail.get("eventsTruncated"));
        assertEquals(1, child(manifest, "summary").get("totalActivityEventCount"));
        assertBothVerifiersAccept(zip, 1);
    }

    /** 范围外的行再多也不算截断；范围说明在没有任何活动时也照写。 */
    @Test
    void scopeNoteIsWrittenEvenWhenNothingIsInScope() throws Exception {
        insert(PROJECT_ID, "OPEN_FILE", "only-opened.docx", 1, 1L, null);

        byte[] zip = export();
        Map<String, byte[]> entries = unzip(zip);
        Map<String, Object> trail = child(
                mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {}), "activityTrail");
        assertEquals(List.of(), trail.get("events"));
        assertEquals(0, trail.get("totalEventCount"));
        assertEquals(Boolean.FALSE, trail.get("eventsComplete"));
        assertEquals(Boolean.FALSE, trail.get("eventsTruncated"));
        assertEquals(SCOPE_NOTE, trail.get("eventsScopeNote"));
        assertTrue(new String(entries.get("VERIFY.txt"), StandardCharsets.UTF_8).contains(SCOPE_NOTE));
        assertBothVerifiersAccept(zip, 0);
    }

    /** 以前导出的归档（带打开文件记录、没有范围字段、eventsComplete=true）仍要通过核验。 */
    @Test
    void olderArchiveWithOpenedFileRecordsStillVerifies() throws Exception {
        insert(PROJECT_ID, "ai_tool", "doc_replace_text", 2, 5L, null);
        Map<String, byte[]> entries = unzip(export());
        Map<String, Object> manifest = mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {});
        Map<String, Object> trail = child(manifest, "activityTrail");
        trail.remove("excludedEventTypes");
        trail.remove("eventsScopeNote");
        trail.put("eventsComplete", true);
        List<Map<String, Object>> events = new ArrayList<>(events(trail));
        Map<String, Object> opened = new LinkedHashMap<>(events.get(0));
        opened.put("id", 999);
        opened.put("actionType", "OPEN_FILE");
        opened.put("targetName", "older.docx");
        opened.put("durationMs", 60_000);
        events.add(opened);
        trail.put("events", events);
        trail.put("exportedEventCount", 2);
        trail.put("totalEventCount", 2);
        child(manifest, "summary").put("activityEventCount", 2);
        child(manifest, "summary").put("totalActivityEventCount", 2);
        child(manifest, "digest").put("value", CanonicalJson.manifestDigest(manifest));
        entries.put("manifest.json", mapper.writeValueAsBytes(manifest));
        entries.put("VERIFY.txt", "AI WorkDeck Tamper-Evident Matter Archive\n".getBytes(StandardCharsets.UTF_8));

        assertBothVerifiersAccept(zip(entries), 2);
    }

    private void assertBothVerifiersAccept(byte[] zip, int eventCount) throws Exception {
        MatterArchiveVerifyService.VerificationReport report =
                verifyService.verify(new ByteArrayInputStream(zip), null);
        assertEquals(MatterArchiveVerifyService.STATUS_UNSIGNED_HASHES_OK, report.status());
        assertTrue(report.valid());
        assertTrue(report.issues().isEmpty());
        assertEquals(eventCount, report.activityEventCount());
        assertFalse(report.activityTruncated());

        Path cli = Path.of("../scripts/verify-matter-export.mjs");
        assertTrue(Files.isRegularFile(cli), "standalone verifier not found");
        Path file = tempDir.resolve("archive.zip");
        Files.write(file, zip);
        String node = System.getenv("AWD_NODE_BIN");
        Process proc = null;
        try {
            proc = new ProcessBuilder(node == null || node.isBlank() ? "node" : node,
                    cli.toAbsolutePath().normalize().toString(), file.toString(), "--json")
                    .redirectErrorStream(true).start();
        } catch (IOException nodeNotInstalled) {
            Assumptions.abort("node is not installed; the standalone verifier was not run");
        }
        String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), stdout);
        Map<String, Object> cliReport = mapper.readValue(stdout, new TypeReference<>() {});
        assertEquals("unsigned-hashes-ok", cliReport.get("status"));
        assertEquals(Boolean.TRUE, cliReport.get("valid"));
        assertEquals(List.of(), cliReport.get("issues"));
    }

    private byte[] export() throws Exception {
        Path file = exportService.exportToTempFile(PROJECT_ID, false).archiveFile();
        try {
            return Files.readAllBytes(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> child(Map<String, Object> map, String key) {
        return (Map<String, Object>) map.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(Map<String, Object> trail) {
        return (List<Map<String, Object>>) trail.get("events");
    }

    private static Map<String, byte[]> unzip(byte[] zip) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e = in.getNextEntry(); e != null; e = in.getNextEntry()) out.put(e.getName(), in.readAllBytes());
        }
        return out;
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
