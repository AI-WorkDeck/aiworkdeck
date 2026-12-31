// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 「开始核查」用的是用户挂的那份材料，不是底稿夹里碰巧同名的旧文件（dev-board#3131）。
 * 真库、真事务、真磁盘；cloud=true 是官方云，false 是自托管与桌面。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CloudStorageQuotaService.class, ProjectFileService.class,
        ShareholderMeetingService.class, ObjectMapper.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:meeting-material-copy;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "storage.subscription-quota.enabled=true"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ShareholderMeetingMaterialCopyTest {

    @TempDir Path dir;
    @Autowired ProjectFileService service;
    @Autowired ShareholderMeetingService meetings;
    @Autowired CloudStorageQuotaService quotaService;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;
    @Autowired PlatformTransactionManager transactions;
    @MockBean MobileBillingService billing;
    @MockBean StorageServiceFactory storages;
    @MockBean CninfoAnnouncementService cninfo;
    @MockBean com.checkba.service.ProjectMemberService members;
    @MockBean com.checkba.service.ai.ProjectRagService rag;
    @MockBean com.checkba.version.WorkSessionService sessions;
    @MockBean com.checkba.service.UserService userService;
    @MockBean com.checkba.service.telemetry.TelemetryService telemetry;
    @MockBean com.checkba.service.evidence.EvidenceLinkService evidence;

    private LocalFileStorageService storage;
    private Long user;
    private Long project;
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(props, null);
        storage = spy(new LocalFileStorageService(resolver));
        when(storages.getStorageService()).thenReturn(storage);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        when(billing.balance(anyLong())).thenReturn(new MobileBillingClient.BalanceResult(0, "CNY", "paid", Map.of("active", true,
                "expiresAt", Instant.now().plusSeconds(3600).toString(), "cloudStorageBytes", CloudStorageQuotaService.PRO_BYTES)));

        User owner = new User();
        owner.setUsername("meeting-" + UUID.randomUUID());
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
    }

    @AfterEach
    void tearDown() {
        cloud(true);
        LangText.reset();
        files.deleteAll();
    }

    private void cloud(boolean on) {
        ReflectionTestUtils.setField((Object) AopTestUtils.getTargetObject(quotaService), "enabled", on);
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

    private Long meeting() {
        return meetings.create(project, "测试公司", "000001", "2026年第一次临时股东会", LocalDate.of(2026, 6, 1), user).getId();
    }

    private Long file(Long folder, String name, String text) {
        return service.createFileWithContent(project, folder, name, "pdf", user,
                ProjectFileService.ConflictPolicy.FAIL, text.getBytes(StandardCharsets.UTF_8), null).getId();
    }

    private Long folder(String name) {
        return service.createFolder(project, null, name, user).getId();
    }

    private String text(Long id) throws Exception {
        return new String(service.getFileBytes(id), StandardCharsets.UTF_8);
    }

    private String name(Long id) {
        return files.findById(id).orElseThrow().getName();
    }

    /** 开始核查，取出发给 AI 的材料清单里这一类材料的文件编号。 */
    private List<Long> start(Long check, String label) {
        String prompt = (String) meetings.start(check, user).get("prompt");
        return Pattern.compile("- " + label + "：fileId=(\\d+)《").matcher(prompt).results()
                .map(m -> Long.valueOf(m.group(1))).toList();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("开始核查过一次，用户改正了自己那份再开始：用改正后的，上次的副本不动；再点一次不多存")
    void aCorrectedMaterialIsUsedNextTime(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        Long mine = file(folder("客户来件"), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, mine);
        Long first = start(check, "投票结果").get(0);
        assertEquals("同意 100 股", text(first));

        storage.save(files.findById(mine).orElseThrow().getFilePath(),
                new ByteArrayInputStream("同意 900 股".getBytes(StandardCharsets.UTF_8)));
        List<Long> second = start(check, "投票结果");
        assertEquals(1, second.size());
        assertEquals("同意 900 股", text(second.get(0)), "核查用成了底稿夹里的旧文件");
        assertEquals("投票结果 (1).pdf", name(second.get(0)));
        assertEquals("同意 100 股", text(first));
        long before = files.count();
        assertEquals(second, start(check, "投票结果"));
        assertEquals(before, files.count());
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("通知与决议：底稿夹里已有同名的另一份，用户改挂自己的更正版，用的是更正版")
    void theAttachedNoticeAndResolutionWin(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        Map<String, Long> folders = meetings.ensureWorkpaperFolders(meetings.get(check), user);
        Long oldNotice = file(folders.get(ShareholderMeetingService.FOLDER_NOTICE), "通知.pdf", "旧通知");
        Long oldResolution = file(folders.get(ShareholderMeetingService.FOLDER_RESOLUTION), "决议.pdf", "旧决议");
        Long mine = folder("更正版");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_NOTICE, file(mine, "通知.pdf", "新通知"));
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_RESOLUTION, file(mine, "决议.pdf", "新决议"));

        assertEquals("新通知", text(start(check, "股东大会通知").get(0)), "核查用成了底稿夹里的旧文件");
        assertEquals("新决议", text(start(check, "董事会决议公告").get(0)), "核查用成了底稿夹里的旧文件");
        assertEquals("旧通知", text(oldNotice));
        assertEquals("旧决议", text(oldResolution));
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("内容完全一样才复用底稿夹里的同名文件，不多存一份")
    void anIdenticalCopyIsReused(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        Long inFolder = file(meetings.ensureWorkpaperFolders(meetings.get(check), user)
                .get(ShareholderMeetingService.FOLDER_VOTE), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT,
                file(folder("客户来件"), "投票结果.pdf", "同意 100 股"));
        long before = files.count();
        assertEquals(List.of(inFolder), start(check, "投票结果"));
        assertEquals(before, files.count());
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("一次挂两份同名、内容不同的投票结果：两份都进清单，再点一次不多存")
    void twoMaterialsWithOneNameAreBothUsed(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, file(folder("现场"), "投票结果.pdf", "现场票"));
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, file(folder("网络"), "投票结果.pdf", "网络票"));
        List<Long> used = start(check, "投票结果");
        assertEquals(2, used.size());
        assertEquals("现场票", text(used.get(0)));
        assertEquals("网络票", text(used.get(1)));
        long before = files.count();
        assertEquals(used, start(check, "投票结果"));
        assertEquals(before, files.count());
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("用户后来把自己那份设为不给 AI 看：不能复用底稿夹里还能看的旧副本")
    void aCopyTheAiMayReadDoesNotStandInForABlockedFile(boolean cloud) {
        cloud(cloud);
        Long check = meeting();
        Long mine = file(folder("客户来件"), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, mine);
        assertNotEquals(Boolean.TRUE, files.findById(start(check, "投票结果").get(0)).orElseThrow().getAiBlocked());

        ProjectFile blocked = files.findById(mine).orElseThrow();
        blocked.setAiBlocked(true);
        ProjectFileAccessService.storeAiBlock(blocked, files);
        List<Long> used = start(check, "投票结果");
        assertEquals(Boolean.TRUE, files.findById(used.get(0)).orElseThrow().getAiBlocked());
        assertEquals(used, start(check, "投票结果"));
    }

    /** 开始核查要停下、说清是哪份文件；不多登记、不留半份文件，状态不变成 READY。 */
    private void assertStops(Long check, String fileName) {
        long before = files.count();
        String status = meetings.get(check).getStatus();
        // 只有这一类异常的文案会原样给用户看，别的只显示「服务器内部错误」（GlobalExceptionHandler）
        RuntimeException e = assertThrows(IllegalArgumentException.class, () -> meetings.start(check, user));
        assertTrue(e.getMessage().contains(fileName), "没说清是哪份文件：" + e.getMessage());
        assertEquals(before, files.count(), "多出了没有文件的登记");
        assertEquals(status, meetings.get(check).getStatus());
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("挂的那份在磁盘上已读不到，底稿夹里有旧副本：停下说清楚，不拿旧副本顶替，也不多登记")
    void anUnreadableMaterialIsNotReplacedByTheOldCopy(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        Long mine = file(folder("客户来件"), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, mine);
        Long copy = start(check, "投票结果").get(0);
        storage.delete(files.findById(mine).orElseThrow().getFilePath());
        assertStops(check, "投票结果.pdf");
        assertEquals("同意 100 股", text(copy));
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("第一次开始核查，挂的那份在磁盘上已读不到：停下说清楚，不登记没有文件的副本")
    void anUnreadableMaterialStopsTheFirstCheck(boolean cloud) {
        cloud(cloud);
        Long check = meeting();
        meetings.ensureWorkpaperFolders(meetings.get(check), user);
        Long mine = file(folder("客户来件"), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, mine);
        storage.delete(files.findById(mine).orElseThrow().getFilePath());
        assertStops(check, "投票结果.pdf");
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("挂的那份本来就在底稿夹里、磁盘上已读不到：同样停下")
    void anUnreadableMaterialInsideTheFolderStopsTheCheck(boolean cloud) {
        cloud(cloud);
        Long check = meeting();
        Long inFolder = file(meetings.ensureWorkpaperFolders(meetings.get(check), user)
                .get(ShareholderMeetingService.FOLDER_VOTE), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT, inFolder);
        storage.delete(files.findById(inFolder).orElseThrow().getFilePath());
        assertStops(check, "投票结果.pdf");
    }

    @ParameterizedTest(name = "官方云={0}，写到一半={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("复制时写盘失败：停下说清楚，登记与文件都不留，旧副本不动；磁盘好了再点就用新的")
    void aFailedCopyStopsTheCheck(boolean cloud, boolean halfWritten) throws Exception {
        cloud(cloud);
        Long check = meeting();
        Long old = file(meetings.ensureWorkpaperFolders(meetings.get(check), user)
                .get(ShareholderMeetingService.FOLDER_VOTE), "投票结果.pdf", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT,
                file(folder("客户来件"), "投票结果.pdf", "同意 900 股"));
        doAnswer(call -> {
            if (halfWritten) {
                InputStream whole = call.getArgument(1);
                call.getArguments()[1] = new SequenceInputStream(new ByteArrayInputStream(whole.readNBytes(3)), new InputStream() {
                    @Override public int read() throws IOException { throw new IOException("disk full"); }
                });
                return call.callRealMethod();
            }
            throw new StorageException("disk full");
        }).when(storage).save(anyString(), any());
        assertStops(check, "投票结果.pdf");
        doCallRealMethod().when(storage).save(anyString(), any());
        assertEquals("同意 100 股", text(old));
        assertEveryRowHasItsOwnFile();

        assertEquals("同意 900 股", text(start(check, "投票结果").get(0)));
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("文件复制好了、登记却没提交成：复制出来的文件也清掉")
    void aCopyThatIsRolledBackLeavesNoFile(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        meetings.ensureWorkpaperFolders(meetings.get(check), user);
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT,
                file(folder("客户来件"), "投票结果.pdf", "同意 100 股"));
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            meetings.start(check, user);
            tx.setRollbackOnly();
        });
        assertEveryRowHasItsOwnFile();
    }

    @ParameterizedTest(name = "官方云={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("文件名以点号结尾：再点一次不多存")
    void aNameEndingInADotIsReused(boolean cloud) throws Exception {
        cloud(cloud);
        Long check = meeting();
        file(meetings.ensureWorkpaperFolders(meetings.get(check), user)
                .get(ShareholderMeetingService.FOLDER_VOTE), "投票结果.", "同意 100 股");
        meetings.attachMaterial(check, ShareholderMeetingService.SLOT_VOTE_RESULT,
                file(folder("客户来件"), "投票结果.", "同意 900 股"));
        List<Long> used = start(check, "投票结果");
        assertEquals("同意 900 股", text(used.get(0)));
        long before = files.count();
        assertEquals(used, start(check, "投票结果"));
        assertEquals(before, files.count());
        assertEveryRowHasItsOwnFile();
    }
}
