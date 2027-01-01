// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.controller.ClosedAccountReportController;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.MobileProjectDir;
import com.checkba.model.entity.UserCrossBorderConsentRecord;
import com.checkba.model.entity.PlatformAiKey;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.UserCrossBorderConsentRecordRepository;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.BalanceResult;
import com.checkba.service.mobile.MobileBillingClient.DeleteAccountResult;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileBillingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * 两条注销路都删平台 AI 密钥、云端连接（及项目绑定）、活动记录，以及账号行、账户绑定、手机端设备心跳与目录镜像
 * （dev-board#2701）；只删本人的，内容安全检查记录与跨境同意留痕照留。只读报告列出官网已注销、本机还留着的账号。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:account-closure;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class AccountClosureTest {

    private static final AtomicLong SEQ = new AtomicLong();

    @Autowired AccountDeletionService deletion;
    @Autowired SignInChangeService changes;
    @Autowired ClosedAccountReport report;
    @Autowired ClosedAccountReportController reportEndpoint;
    @Autowired DeviceTokenService tokens;
    @Autowired UserActivityLogService activity;
    @Autowired SystemSettingService settings;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired PlatformAiKeyRepository aiKeys;
    @Autowired CloudConnectionRepository connections;
    @Autowired ProjectRemoteRepository remotes;
    @Autowired MobileDeviceStateRepository deviceStates;
    @Autowired MobileProjectDirRepository projectDirs;
    @Autowired UserCrossBorderConsentRecordRepository consentRecords;
    @Autowired JdbcTemplate jdbc;
    @Autowired MobileBillingService billing;
    @Autowired com.checkba.repository.DroppedAccountBindingRepository droppedBindings;
    @Autowired com.checkba.repository.ProjectRepository projects;
    @MockBean MobileBillingClient website;

    @TempDir static Path root;

    /** 官网那份清单。后台每 15 秒也会读一次，与用例自己的 poll 并发无妨。 */
    private final List<SignInChange> list = new CopyOnWriteArrayList<>();
    private volatile long last;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void website() {
        last = SEQ.get();
        when(website.signInChanges(anyLong())).thenAnswer(i -> new SignInChanges(
                list.stream().filter(c -> c.id() > (long) i.getArgument(0)).toList(), last));
        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
    }

    @Test
    void bothWaysOfClosingAnAccountDeleteKeysConnectionsAndActivityOfThatAccountOnly() {
        Person inApp = personWithEverything(), onWebsite = personWithEverything(), stays = personWithEverything();
        String token = tokens.issue(onWebsite.id, "phone").plaintext();

        deletion.deleteAccount(inApp.id);
        close(onWebsite);
        changes.poll();

        for (Person p : List.of(inApp, onWebsite)) {
            assertTrue(aiKeys.findByUserId(p.id).isEmpty());
            assertTrue(connections.findByUserId(p.id).isEmpty());
            assertTrue(remotes.findByConnectionId(p.connection).isEmpty());
            assertEquals(List.of("mobile_assistant_content"), activityOf(p));
        }
        assertTrue(aiKeys.findByUserId(stays.id).isPresent());
        assertEquals(1, connections.findByUserId(stays.id).size());
        assertEquals(1, remotes.findByConnectionId(stays.connection).size());
        assertEquals(List.of("OPEN_FILE", "ai_tool", "mobile_assistant_content"), activityOf(stays));

        assertNull(tokens.resolve(token));
    }

    // ---------- dev-board#2701：两条注销路都删这四张表里本人的行 ----------

    private record Closed(Person inApp, Person onWebsite, Person stays) {}

    private Closed closeOneEachWay() {
        Person inApp = personWithEverything(), onWebsite = personWithEverything(), stays = personWithEverything();
        deletion.deleteAccount(inApp.id);
        close(onWebsite);
        changes.poll();
        return new Closed(inApp, onWebsite, stays);
    }

    @Test
    void bothWaysOfClosingDeleteTheAccountRow() {
        Closed c = closeOneEachWay();
        assertFalse(users.existsById(c.inApp().id));
        assertFalse(users.existsById(c.onWebsite().id), "app_users row of an account closed on the website");
    }

    @Test
    void bothWaysOfClosingDeleteTheAccountBinding() {
        Closed c = closeOneEachWay();
        for (Person p : List.of(c.inApp(), c.onWebsite())) {
            assertTrue(bindings.findByUserId(p.id).isEmpty(), "account_binding by user");
            assertTrue(bindings.findByExternalAccountId(p.account).isEmpty(), "account_binding by website account");
        }
    }

    @Test
    void bothWaysOfClosingDeleteTheMobileDeviceState() {
        Closed c = closeOneEachWay();
        for (Person p : List.of(c.inApp(), c.onWebsite())) assertEquals(0, rows("mobile_device_state", p), "mobile_device_state");
    }

    @Test
    void bothWaysOfClosingDeleteTheMobileProjectDirectory() {
        Closed c = closeOneEachWay();
        for (Person p : List.of(c.inApp(), c.onWebsite())) assertEquals(0, rows("mobile_project_dir", p), "mobile_project_dir");
    }

    @Test
    void closingLeavesEveryoneElsesRowsInTheseTables() {
        Closed c = closeOneEachWay();
        Person p = c.stays();
        assertTrue(users.existsById(p.id));
        assertEquals(p.id, bindings.findByExternalAccountId(p.account).orElseThrow().getUserId());
        assertEquals(2, rows("mobile_device_state", p));
        assertEquals(1, rows("mobile_project_dir", p));
        assertEquals(List.of("OPEN_FILE", "ai_tool", "mobile_assistant_content"), activityOf(p));
    }

    /** 内容安全检查记录与跨境同意留痕按期限留着，不随注销删除。 */
    @Test
    void closingKeepsSafetyCheckRecordsAndConsentRecords() {
        Closed c = closeOneEachWay();
        for (Person p : List.of(c.inApp(), c.onWebsite())) {
            assertEquals(List.of("mobile_assistant_content"), activityOf(p));
            assertEquals(1, consentRecords.findAll().stream().filter(r -> p.id.equals(r.getUserId())).count());
        }
    }

    /** 绑定已随账号删掉，清单从头重读到同一条注销通知时什么都不再动。 */
    @Test
    void theSameNoticeReadAgainChangesNothing() {
        Person p = personWithEverything();
        close(p);
        changes.poll();
        Map<String, Long> after = allCounts();
        settings.set(SignInChangeService.CURSOR, "0");
        changes.poll();
        assertEquals(after, allCounts());
        assertFalse(users.existsById(p.id));
    }

    /** 停机超过 7 天、错过了注销通知（dev-board#2970）：凭官网的已注销账户清单，结果与收到通知一样。 */
    @Test
    void anAccountWhoseNoticeWasMissedIsDeletedFromTheListOfClosedAccounts() {
        Person stays = personWithEverything(), bound = personWithEverything(), relinked = personWithEverything();
        Person unbound = closedAfterTheBalanceHealedTheBinding();
        AccountBinding binding = bindings.findByExternalAccountId(relinked.account).orElseThrow();
        binding.setExternalAccountId(relinked.account + "-new");
        bindings.saveAndFlush(binding);
        Instant closed = Instant.parse("2026-12-01T08:00:00Z");
        when(website.closedAccounts(any(), any())).thenReturn(new MobileBillingClient.ClosedAccounts(List.of(bound, unbound, relinked).stream()
                .map(p -> new MobileBillingClient.ClosedAccount(p.account, closed)).toList(), false));
        // Off until someone switches it on, whatever the list says.
        Map<String, Long> untouched = allCounts();
        changes.pollClosedAccounts();
        assertEquals(untouched, allCounts());
        org.springframework.test.util.ReflectionTestUtils.setField(changes, "closedListOn", true);
        changes.pollClosedAccounts();

        for (Person p : List.of(bound, unbound)) {
            assertFalse(users.existsById(p.id));
            for (String table : List.of("account_binding", "mobile_device_state", "mobile_project_dir")) assertEquals(0, rows(table, p), table);
            assertEquals(List.of("mobile_assistant_content"), activityOf(p));
            assertTrue(consentRecords.findAll().stream().filter(r -> p.id.equals(r.getUserId())).allMatch(r -> closed.equals(r.getClosedAt())),
                    "the three years run from the real closing");
        }
        assertTrue(droppedBindings.findByExternalAccountId(unbound.account).isEmpty());
        for (Person p : List.of(stays, relinked)) {
            assertTrue(users.existsById(p.id));
            assertEquals(1, rows("mobile_project_dir", p));
        }

        // Read again, and then the notice after all.
        Map<String, Long> after = allCounts();
        changes.pollClosedAccounts();
        close(bound);
        changes.poll();
        assertEquals(after, allCounts());
        org.springframework.test.util.ReflectionTestUtils.setField(changes, "closedListOn", false);
    }

    /** Before that is switched on for the first time: how much would it touch? Asking changes nothing. */
    @Test
    void whatTheListOfClosedAccountsWouldTouchCanBeCountedFirst() throws Exception {
        Person bound = person(), relinked = person(), twice = person(), half = person(), unlisted = person();
        Person unbound = closedAfterTheBalanceHealedTheBinding();
        AccountBinding moved = bindings.findByExternalAccountId(relinked.account).orElseThrow();
        moved.setExternalAccountId(relinked.account + "-new");
        bindings.saveAndFlush(moved);
        var old = new com.checkba.model.entity.DroppedAccountBinding();
        old.setExternalAccountId(relinked.account);
        old.setUserId(relinked.id);
        old.setDroppedAt(LocalDateTime.now());
        droppedBindings.saveAndFlush(old);
        for (Person p : List.of(twice, half)) {
            AccountBinding second = new AccountBinding();
            second.setExternalAccountId(p.account + "-second");
            second.setUserId(p.id);
            second.setCreatedAt(LocalDateTime.now());
            bindings.saveAndFlush(second);
        }
        project(bound.id, "firm-1");
        project(bound.id, null);
        project(twice.id, null);
        project(half.id, null);
        project(unlisted.id, null);
        Instant closed = Instant.parse("2026-12-01T08:00:00Z");
        List<String> first = List.of(bound.account, unbound.account, relinked.account), then = List.of(twice.account, twice.account + "-second", half.account, "never-here");
        when(website.closedAccounts(any(), any())).thenAnswer(i -> new MobileBillingClient.ClosedAccounts(
                (i.getArgument(1) == null ? first : then).stream().map(a -> new MobileBillingClient.ClosedAccount(a, closed)).toList(), i.getArgument(1) == null));
        Map<String, Long> before = allCounts();

        SignInChangeService.ClosedListCount count = changes.countClosedAccounts();
        assertEquals(new SignInChangeService.ClosedListCount(7, 3, 2, 3, 1, 0), count);
        assertEquals(before, allCounts());
        assertNull(settings.get(SignInChangeService.CLOSED_UP_TO, null), "the first real run still starts at the beginning");

        assertEquals(403, reportEndpoint.countFromWebsiteList(null).getStatusCode().value());
        assertEquals(403, reportEndpoint.countFromWebsiteList(tokens.issue(unlisted.id, "phone").plaintext()).getStatusCode().value());
        String admin = tokens.issue(users.findByUsername("admin").orElseThrow().getId(), "ops").plaintext();
        assertEquals(count, ((Map<?, ?>) reportEndpoint.countFromWebsiteList(admin).getBody()).get("data"));

        // And the real run does just that.
        org.springframework.test.util.ReflectionTestUtils.setField(changes, "closedListOn", true);
        try {
            changes.pollClosedAccounts();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(changes, "closedListOn", false);
        }
        for (Person p : List.of(bound, unbound, twice)) assertFalse(users.existsById(p.id));
        for (Person p : List.of(relinked, half, unlisted)) assertTrue(users.existsById(p.id));
        jdbc.update("delete from system_setting where config_key = ?", SignInChangeService.CLOSED_UP_TO);
        doThrow(new MobileBillingException(MobileBillingKind.UNAVAILABLE, "down")).when(website).closedAccounts(any(), any());
        assertEquals(1, ((Map<?, ?>) reportEndpoint.countFromWebsiteList(admin).getBody()).get("code"), "half a list is no answer");
    }

    private void project(Long owner, String firm) {
        com.checkba.model.entity.Project project = new com.checkba.model.entity.Project();
        project.setName("p" + SEQ.incrementAndGet());
        project.setProjectType("CASE");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project.setUserId(owner);
        project.setFirmId(firm);
        projects.saveAndFlush(project);
    }

    /** 同一个人已关联到新的官网账户，旧账户的注销通知才到：现在这个账户名下的东西都不动。 */
    @Test
    void aLateNoticeAboutTheOldAccountTouchesNothingOfAUserLinkedToANewOne() {
        Person p = personWithEverything();
        String token = tokens.issue(p.id, "phone").plaintext();
        AccountBinding binding = bindings.findByExternalAccountId(p.account).orElseThrow();
        binding.setExternalAccountId(p.account + "-new");
        bindings.saveAndFlush(binding);
        close(p);
        changes.poll();
        assertEquals(String.valueOf(last), settings.get(SignInChangeService.CURSOR, ""));
        assertTrue(aiKeys.findByUserId(p.id).isPresent());
        assertEquals(1, connections.findByUserId(p.id).size());
        assertEquals(1, remotes.findByConnectionId(p.connection).size());
        assertEquals(List.of("OPEN_FILE", "ai_tool", "mobile_assistant_content"), activityOf(p));
        assertNotNull(tokens.resolve(token));
    }

    /** 余额请求让官网的 NOT_FOUND 自愈清掉绑定，注销通知随后才到（dev-board#2701 复审 P1）。 */
    private Person closedAfterTheBalanceHealedTheBinding() {
        Person p = personWithEverything();
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none")).when(website).balance(p.account);
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none"))
                .when(website).resolveAccountId(eq(p.phone), any(), anyBoolean());
        assertThrows(RuntimeException.class, () -> billing.balance(p.id));
        assertTrue(bindings.findByUserId(p.id).isEmpty(), "the balance call dropped the binding first");
        assertEquals(p.id, droppedBindings.findByExternalAccountId(p.account).orElseThrow().getUserId(),
                "the heal kept a copy for the closure notice");
        return p;
    }

    @Test
    void aBalanceNotFoundBeforeTheNoticeStillLetsTheNoticeDeleteAllFourTables() {
        Person stays = personWithEverything();
        Person p = closedAfterTheBalanceHealedTheBinding();
        close(p);
        changes.poll();

        assertTrue(droppedBindings.findByExternalAccountId(p.account).isEmpty(), "the copy went with the account");
        assertFalse(users.existsById(p.id), "app_users");
        assertEquals(0, rows("account_binding", p), "account_binding");
        assertTrue(bindings.findByExternalAccountId(p.account).isEmpty());
        assertEquals(0, rows("mobile_device_state", p), "mobile_device_state");
        assertEquals(0, rows("mobile_project_dir", p), "mobile_project_dir");
        assertEquals(List.of("mobile_assistant_content"), activityOf(p));

        assertTrue(users.existsById(stays.id));
        assertEquals(stays.id, bindings.findByExternalAccountId(stays.account).orElseThrow().getUserId());
        assertEquals(2, rows("mobile_device_state", stays));
        assertEquals(1, rows("mobile_project_dir", stays));
        assertEquals(List.of("OPEN_FILE", "ai_tool", "mobile_assistant_content"), activityOf(stays));
    }

    /** 自愈之后这个人重新登录、关联到新的官网账户；旧账户的注销通知再到，现在的账号与新绑定都不动。 */
    @Test
    void aUserRelinkedAfterTheHealKeepsEverythingWhenTheOldNoticeArrives() {
        Person p = closedAfterTheBalanceHealedTheBinding();
        AccountBinding relinked = new AccountBinding();
        relinked.setExternalAccountId(p.account + "-new");
        relinked.setUserId(p.id);
        relinked.setCreatedAt(LocalDateTime.now());
        bindings.saveAndFlush(relinked);
        close(p);
        changes.poll();

        // the notice reached the copy and chose to keep the account: only the copy is gone
        assertEquals(String.valueOf(last), settings.get(SignInChangeService.CURSOR, ""));
        assertTrue(droppedBindings.findByExternalAccountId(p.account).isEmpty(), "the copy of the closed account was dropped");
        assertTrue(users.existsById(p.id));
        assertEquals(p.id, bindings.findByExternalAccountId(p.account + "-new").orElseThrow().getUserId());
        assertEquals(2, rows("mobile_device_state", p));
        assertEquals(1, rows("mobile_project_dir", p));
        assertEquals(List.of("OPEN_FILE", "ai_tool", "mobile_assistant_content"), activityOf(p));
    }

    @Test
    void theReportListsClosedAccountsLeftBehindAndChangesNothing() throws Exception {
        Person left = person(), alive = person(), unclear = person();
        for (AccountBinding b : bindings.findAll()) // people of the other case in this class are all still on the website
            doReturn(new BalanceResult(1L, "CNY", null)).when(website).balance(b.getExternalAccountId());
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none")).when(website).balance(left.account);
        activity.logActivity(left.id, "OPEN_FILE", null, "secret-name.docx", 1L, "{}", null);
        activity.logActivity(left.id, "OPEN_FILE", null, "secret-name.docx", 1L, "{}", null);
        activity.logActivity(alive.id, "OPEN_FILE", null, "a", 1L, "{}", null);
        Map<String, Long> before = allCounts();

        ClosedAccountReport.Report result = report.build();

        assertEquals(bindings.count(), result.checked());
        assertEquals(1, result.accounts().size());
        ClosedAccountReport.Entry entry = result.accounts().get(0);
        assertEquals(left.id, entry.userId());
        assertEquals(Map.of("app_users", 1L, "account_binding", 1L, "user_activity_log", 2L), entry.rows());
        assertTrue(LocalDateTime.parse(entry.lastActiveAt()).isAfter(LocalDateTime.now().minusMinutes(5)), entry.lastActiveAt());
        String text = new ObjectMapper().writeValueAsString(result);
        for (String secret : List.of("secret-name", left.phone, left.account, "closing-")) assertFalse(text.contains(secret), text);

        // no clear answer about one account: no report at all, never "closed"
        doThrow(new MobileBillingException(MobileBillingKind.UNAVAILABLE, "down")).when(website).balance(unclear.account);
        assertThrows(MobileBillingException.class, report::build);
        assertEquals(before, allCounts());

        assertEquals(403, reportEndpoint.closedAccounts(null).getStatusCode().value());
        String notAdmin = tokens.issue(alive.id, "phone").plaintext();
        assertEquals(403, reportEndpoint.closedAccounts(notAdmin).getStatusCode().value());
        String admin = tokens.issue(users.findByUsername("admin").orElseThrow().getId(), "ops").plaintext();
        assertEquals(1, ((Map<?, ?>) reportEndpoint.closedAccounts(admin).getBody()).get("code"));
        doReturn(new BalanceResult(1L, "CNY", null)).when(website).balance(unclear.account);
        assertEquals(result, ((Map<?, ?>) reportEndpoint.closedAccounts(admin).getBody()).get("data"));
        assertTrue(users.existsById(left.id));
    }

    // ---------- 造数 ----------

    private record Person(Long id, String account, String phone, Long connection) {}

    private Person person() {
        long n = SEQ.incrementAndGet();
        User user = new User();
        user.setUsername("closing-" + n);
        user.setPassword("x");
        user.setDisplayName("u" + n);
        user.setRole("USER");
        user.setPhone("139" + String.format("%08d", n));
        Long id = users.saveAndFlush(user).getId();
        AccountBinding binding = new AccountBinding();
        binding.setExternalAccountId("acc-" + n);
        binding.setUserId(id);
        binding.setCreatedAt(LocalDateTime.now());
        bindings.saveAndFlush(binding);
        return new Person(id, "acc-" + n, user.getPhone(), null);
    }

    private Person personWithEverything() {
        Person p = person();
        PlatformAiKey key = new PlatformAiKey();
        key.setUserId(p.id);
        key.setKeyEnc("enc");
        key.setKeyFingerprint("fp");
        key.setFetchedAt(LocalDateTime.now());
        key.setLastVerifiedAt(LocalDateTime.now());
        aiKeys.saveAndFlush(key);
        CloudConnection connection = new CloudConnection();
        connection.setUserId(p.id);
        connection.setServerUrl("https://example.invalid");
        connection.setUsername("u");
        connection.setDeviceToken("t");
        connection.setCreatedAt(LocalDateTime.now());
        Long connectionId = connections.saveAndFlush(connection).getId();
        ProjectRemote remote = new ProjectRemote();
        remote.setProjectId(SEQ.incrementAndGet());
        remote.setConnectionId(connectionId);
        remote.setRemoteProjectId("1");
        remote.setCreatedAt(LocalDateTime.now());
        remotes.saveAndFlush(remote);
        for (String type : List.of("OPEN_FILE", "ai_tool", "mobile_assistant_content")) activity.logActivity(p.id, type, null, "a", 1L, "{}", null);
        for (String device : List.of("phone", "pad")) {
            MobileDeviceState state = new MobileDeviceState();
            state.setUserId(p.id);
            state.setDeviceId(device);
            state.setLastSeenAt(LocalDateTime.now());
            deviceStates.saveAndFlush(state);
        }
        MobileProjectDir dir = new MobileProjectDir();
        dir.setUserId(p.id);
        dir.setDeviceId("desktop");
        dir.setProjectKey("k" + p.id);
        dir.setName("matter");
        dir.setUpdatedAt(LocalDateTime.now());
        projectDirs.saveAndFlush(dir);
        consentRecords.saveAndFlush(new UserCrossBorderConsentRecord(p.id, p.account, "yes", Instant.now(), Instant.now(), "2026-10-29", "live"));
        return new Person(p.id, p.account, p.phone, connectionId);
    }

    private void close(Person p) {
        last = SEQ.incrementAndGet();
        list.add(new SignInChange(last, p.account, true, Instant.now(), List.of(), true));
    }

    private List<String> activityOf(Person p) {
        return jdbc.queryForList("select action_type from user_activity_log where user_id = ?", String.class, p.id).stream().sorted().toList();
    }

    private long rows(String table, Person p) {
        return jdbc.queryForObject("select count(*) from " + table + " where user_id = ?", Long.class, p.id);
    }

    private Map<String, Long> allCounts() {
        Map<String, Long> out = new TreeMap<>();
        for (String t : jdbc.queryForList("select table_name from information_schema.tables where lower(table_schema) = 'public'", String.class)) {
            if (!List.of("device_token", "system_setting").contains(t)) out.put(t, jdbc.queryForObject("select count(*) from " + t, Long.class));
        }
        return out;
    }
}
