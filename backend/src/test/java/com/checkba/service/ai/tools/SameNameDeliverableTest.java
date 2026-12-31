// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.EvidenceLinkRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.CninfoAnnouncementService;
import com.checkba.service.DdExportService;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ShareholderMeetingService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 尽调交付件再导出、股东大会 PDF 再拉取：用户改过的那一份逐字节不动，新的另存带编号的一份，
 * 回执与材料槽都指向新的（dev-board#3129）。真库、真事务、真磁盘；cloud=true 是官方云，false 是自托管与桌面。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CloudStorageQuotaService.class, ProjectFileService.class, DdExportService.class,
        ShareholderMeetingService.class, ObjectMapper.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:same-name-deliverable;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "storage.subscription-quota.enabled=true"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SameNameDeliverableTest {

    private static final byte[] EDITED = "用户手工改过的内容".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FIRST_PDF = "%PDF first".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SECOND_PDF = "%PDF second".getBytes(StandardCharsets.UTF_8);

    @TempDir Path dir;
    @Autowired ProjectFileService service;
    @Autowired DdExportService deliverables;
    @Autowired ShareholderMeetingService meetings;
    @Autowired CloudStorageQuotaService quotaService;
    @Autowired EvidenceLinkRepository links;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;
    @MockBean MobileBillingService billing;
    @MockBean StorageServiceFactory storages;
    @MockBean CninfoAnnouncementService cninfo;
    @MockBean com.checkba.service.DocumentTextService texts;
    @MockBean com.checkba.service.ProjectMemberService members;
    @MockBean com.checkba.service.ai.ProjectRagService rag;
    @MockBean com.checkba.version.WorkSessionService sessions;
    @MockBean com.checkba.service.UserService userService;
    @MockBean com.checkba.service.telemetry.TelemetryService telemetry;
    @MockBean com.checkba.service.evidence.EvidenceLinkService evidence;
    @MockBean com.checkba.service.ai.StyleProfileResolver styles;

    private LocalFileStorageService storage;
    private Long user;
    private Long project;
    private Long report;
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(props, null);
        storage = spy(new LocalFileStorageService(resolver));
        when(storages.getStorageService()).thenReturn(storage);
        when(styles.resolve(any(), any())).thenReturn(com.checkba.util.style.StyleProfiles.houseDefault());
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        when(evidence.listByDoc(any(), any(), any(), any(), any())).thenReturn(List.of());
        when(texts.extractText(any())).thenReturn("【待补：营业执照】");
        when(texts.extractTextForUser(any())).thenReturn("【待补：营业执照】");
        when(billing.balance(anyLong())).thenReturn(new MobileBillingClient.BalanceResult(0, "CNY", "paid", Map.of("active", true,
                "expiresAt", Instant.now().plusSeconds(3600).toString(), "cloudStorageBytes", CloudStorageQuotaService.PRO_BYTES)));

        User owner = new User();
        owner.setUsername("deliverable-" + UUID.randomUUID());
        owner.setDisplayName("Test");
        owner.setPassword("test-only");
        owner.setRole("LAWYER");
        user = users.saveAndFlush(owner).getId();
        Project p = new Project();
        p.setName("案件");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(user);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        project = projects.saveAndFlush(p).getId();
        root = resolver.projectRoot(project);
        report = service.createFileWithContent(project, null, "尽调报告.docx", "docx", user,
                ProjectFileService.ConflictPolicy.FAIL, new byte[]{1}, null).getId();
    }

    @AfterEach
    void tearDown() {
        cloud(true);
        LangText.reset();
        links.deleteAll();
        files.deleteAll();
    }

    private void cloud(boolean on) {
        ReflectionTestUtils.setField((Object) AopTestUtils.getTargetObject(quotaService), "enabled", on);
    }

    /** 用户在编辑器里改过并保存：同一行登记、同一个文件，内容换掉。 */
    private void userEdits(Long fileId) {
        storage.save(files.findById(fileId).orElseThrow().getFilePath(), new ByteArrayInputStream(EDITED));
    }

    private ProjectFile row(Long fileId) {
        return files.findById(fileId).orElseThrow();
    }

    /** 每行登记各有自己的文件，磁盘上也没有多出来的。 */
    private void assertEveryRowHasItsOwnFile() throws Exception {
        var paths = files.findAll().stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).map(ProjectFile::getFilePath).toList();
        assertEquals(paths.size(), new java.util.HashSet<>(paths).size(), "两行登记指向同一个文件：" + paths);
        for (String path : paths) assertTrue(storage.exists(path), "登记了却没有文件：" + path);
        try (var walk = Files.walk(root)) {
            assertEquals(paths.size(), walk.filter(Files::isRegularFile).count());
        }
    }

    @ParameterizedTest(name = "{0}.{1} 官方云={3}")
    @CsvSource({"docket,docx,底稿目录,true", "docket,docx,底稿目录,false", "docket,xlsx,底稿目录,true", "docket,xlsx,底稿目录,false",
            "verify-plan,docx,查验计划,true", "verify-plan,xlsx,查验计划,false", "gaps,docx,缺口清单,false", "gaps,xlsx,缺口清单,true"})
    @DisplayName("尽调交付件再导出：手工改过的那份逐字节不动，新的另存带编号的一份，回执指向新的")
    void exportingAgainKeepsTheEditedDeliverable(String kind, String format, String name, boolean cloud) throws Exception {
        cloud(cloud);
        var first = deliverables.export(user, project, report, kind, format);
        assertEquals("_交付件/" + name + "." + format, first.path());
        userEdits(first.fileId());

        var second = deliverables.export(user, project, report, kind, format);
        assertArrayEquals(EDITED, service.getFileBytes(first.fileId()), "用户改过的那份被盖掉了");
        assertEquals(name + "." + format, row(first.fileId()).getName());
        assertNotEquals(first.fileId(), second.fileId());
        assertEquals("_交付件/" + name + " (1)." + format, second.path());
        assertEquals(row(first.fileId()).getParentId(), row(second.fileId()).getParentId());
        byte[] fresh = service.getFileBytes(second.fileId());
        assertEquals("PK", new String(fresh, 0, 2, StandardCharsets.US_ASCII), "新的那份是这次生成的内容");
        assertEquals(fresh.length, row(second.fileId()).getFileSize());

        var third = deliverables.export(user, project, report, kind, format);
        assertEquals("_交付件/" + name + " (2)." + format, third.path());
        assertArrayEquals(fresh, service.getFileBytes(second.fileId()));
        assertArrayEquals(EDITED, service.getFileBytes(first.fileId()));
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("dd_export 回执：名字没变不多说；加了编号就说清旧的没动、实际叫什么，中英文都是，编号是新的那份")
    void theReceiptNamesTheNewDeliverable(boolean cloud) throws Exception {
        cloud(cloud);
        DdExportTools tool = new DdExportTools(deliverables, links);
        JsonNode first = json(tool.dd_export("docket", null, report, project, user));
        assertTrue(first.path("message").asText().contains("_交付件/底稿目录.docx"), first.toString());
        assertFalse(first.path("message").asText().contains("没有改动"), first.toString());
        userEdits(first.path("db_id").asLong());

        JsonNode second = json(tool.dd_export(" docket ", "DOCX", report, project, user));
        String said = second.path("message").asText();
        assertNotEquals(first.path("db_id").asLong(), second.path("db_id").asLong());
        assertEquals("底稿目录 (1).docx", row(second.path("db_id").asLong()).getName());
        assertTrue(said.contains("底稿目录 (1).docx") && said.contains("没有改动"), said);

        JsonNode third = json(AppLanguageScope.call("en-US", () -> tool.dd_export("docket", "docx", report, project, user)));
        said = third.path("message").asText();
        assertTrue(said.contains("底稿目录 (2).docx") && said.contains("was not changed"), said);
        assertArrayEquals(EDITED, service.getFileBytes(first.path("db_id").asLong()));
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("再导出时写盘失败：如实报错，旧的不动，不多登记也不多留文件")
    void aFailedExportLeavesTheOldOneAlone(boolean cloud) throws Exception {
        cloud(cloud);
        var first = deliverables.export(user, project, report, "docket", "docx");
        userEdits(first.fileId());
        long before = files.count();
        doThrow(new StorageException("disk")).when(storage).save(anyString(), any());
        assertThrows(RuntimeException.class, () -> deliverables.export(user, project, report, "docket", "docx"));
        doCallRealMethod().when(storage).save(anyString(), any());
        assertEquals(before, files.count());
        assertArrayEquals(EDITED, service.getFileBytes(first.fileId()));
        assertEveryRowHasItsOwnFile();
    }

    private Long meeting() throws Exception {
        var fetched = new CninfoAnnouncementService.FetchResult();
        fetched.notice = new CninfoAnnouncementService.Announcement("股东大会通知", 1L, "a1", "o1", "/finalpage/n.pdf", "000001");
        fetched.resolution = new CninfoAnnouncementService.Announcement("董事会决议", 1L, "a2", "o1", "/finalpage/r.pdf", "000001");
        when(cninfo.fetchForMeeting(anyString(), anyString(), any())).thenReturn(fetched);
        when(cninfo.downloadPdf(anyString())).thenReturn(FIRST_PDF);
        return meetings.create(project, "测试公司", "000001", "2026年第一次临时股东会", LocalDate.of(2026, 6, 1), user).getId();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("股东大会 PDF 再拉一次：改过的那份逐字节不动，新的另存带编号的一份，材料槽与开始核查都用新的")
    void fetchingAgainKeepsTheEditedPdf(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        meetings.fetchFromCninfo(check, null, user);
        Long notice = meetings.get(check).getNoticeFileId(), resolution = meetings.get(check).getResolutionFileId();
        assertEquals("股东大会通知.pdf", row(notice).getName());
        userEdits(notice);
        userEdits(resolution);

        when(cninfo.downloadPdf(anyString())).thenReturn(SECOND_PDF);
        Map<String, Object> result = meetings.fetchFromCninfo(check, null, user);
        assertEquals(List.of(), result.get("errors"));
        assertArrayEquals(EDITED, service.getFileBytes(notice), "用户改过的那份被盖掉了");
        assertArrayEquals(EDITED, service.getFileBytes(resolution), "用户改过的那份被盖掉了");
        Long newNotice = meetings.get(check).getNoticeFileId(), newResolution = meetings.get(check).getResolutionFileId();
        assertNotEquals(notice, newNotice);
        assertNotEquals(resolution, newResolution);
        assertEquals("股东大会通知 (1).pdf", row(newNotice).getName());
        assertEquals("董事会决议 (1).pdf", row(newResolution).getName());
        assertArrayEquals(SECOND_PDF, service.getFileBytes(newNotice));
        assertArrayEquals(SECOND_PDF, service.getFileBytes(newResolution));
        Map<?, ?> said = (Map<?, ?>) result.get("notice");
        assertEquals(newNotice, said.get("fileId"));
        assertEquals("股东大会通知 (1).pdf", said.get("fileName"));

        String prompt = (String) meetings.start(check, user).get("prompt");
        assertTrue(prompt.contains("fileId=" + newNotice + "《") && prompt.contains("fileId=" + newResolution + "《"), prompt);
        assertFalse(prompt.contains("fileId=" + notice + "《") || prompt.contains("fileId=" + resolution + "《"), prompt);
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("股东大会 PDF 写盘失败：报在 errors 里，不留登记也不留文件；再拉时旧的不动、材料槽仍指着旧的")
    void aFailedFetchLeavesNothingBehind(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        doThrow(new StorageException("disk")).when(storage).save(anyString(), any());
        Map<String, Object> result = meetings.fetchFromCninfo(check, null, user);
        doCallRealMethod().when(storage).save(anyString(), any());
        assertEquals(2, ((List<?>) result.get("errors")).size());
        assertNull(meetings.get(check).getNoticeFileId());
        assertEveryRowHasItsOwnFile();

        meetings.fetchFromCninfo(check, null, user);
        Long notice = meetings.get(check).getNoticeFileId();
        userEdits(notice);
        long before = files.count();
        doThrow(new StorageException("disk")).when(storage).save(anyString(), any());
        meetings.fetchFromCninfo(check, null, user);
        doCallRealMethod().when(storage).save(anyString(), any());
        assertEquals(before, files.count());
        assertEquals(notice, meetings.get(check).getNoticeFileId());
        assertArrayEquals(EDITED, service.getFileBytes(notice));
        assertEveryRowHasItsOwnFile();
    }

    private static JsonNode json(String receipt) throws Exception {
        return new ObjectMapper().readTree(receipt);
    }
}
