// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.model.entity.RemoteDevice;
import com.checkba.repository.RemoteDeviceRepository;
import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 远程访问的电脑一侧（dev-board#1918）：真库、真签名；账户、设置存储和时钟是替身。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:remote-device-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class RemoteDeviceServiceTest {

    static final long MINUTE = 60_000, DAY = 24 * 60 * MINUTE;

    @Autowired RemoteDeviceRepository devices;
    @Autowired JdbcTemplate jdbc;

    final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    final Map<String, String> stored = new HashMap<>();
    final SecureRandom random = new SecureRandom();
    String scope = "cn:account-1";
    String desktop = "desktop-a";
    AccountService account;
    SystemSettingService settings;
    RemoteDeviceService service;
    Phone phone;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        devices.deleteAll();
        jdbc.update("delete from remote_device_nonce");
        account = mock(AccountService.class);
        when(account.billingAccountOrNull()).thenAnswer(i -> scope);
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault(i.<String>getArgument(0), i.getArgument(1)));
        doAnswer(i -> stored.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        doAnswer(i -> stored.remove(i.<String>getArgument(0))).when(settings).remove(anyString());
        service = start(true);
        phone = new Phone();
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    /** 再调一次就是重启：内存清空，库和设置还在。 */
    private RemoteDeviceService start(boolean available) {
        return new RemoteDeviceService(available, account, settings, devices, jdbc, () -> desktop, now::get);
    }

    /** 手机或浏览器的一侧，照规格做。 */
    private final class Phone {
        final KeyPair pair;
        final byte[] publicKey;

        Phone() throws Exception {
            pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] encoded = pair.getPublic().getEncoded();
            publicKey = Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
        }

        String keyId() {
            return RemoteDeviceProof.keyId(publicKey);
        }

        String sign(byte[] message) {
            try {
                Signature s = Signature.getInstance("Ed25519");
                s.initSign(pair.getPrivate());
                s.update(message);
                return b64(s.sign());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        Map<String, Object> request(String action, String body) {
            byte[] nonce = bytes(16);
            Map<String, Object> p = new HashMap<>();
            p.put("keyId", keyId());
            p.put("ts", now.get());
            p.put("nonce", b64(nonce));
            p.put("body", body);
            p.put("sig", sign(RemoteDeviceProof.requestMessage(desktop, action, body, now.get(), nonce)));
            return p;
        }

        Pairing pair(String name) {
            Pairing p = new Pairing(this, name);
            p.begin();
            return p;
        }

        void allowedAs(String name) {
            service.startAdding();
            Pairing p = pair(name);
            data(p.reveal());
            service.decide(p.id, true);
        }
    }

    private final class Pairing {
        final Phone phone;
        final String name;
        final byte[] clientNonce = bytes(32);
        String id;
        byte[] desktopNonce;
        byte[] commitment;

        Pairing(Phone phone, String name) {
            this.phone = phone;
            this.name = name;
        }

        void begin() {
            commitment = RemoteDeviceProof.commitment(desktop, phone.publicKey, clientNonce, name);
            Map<String, Object> d = data(service.handle("WB_PAIR_START", Map.of("commitment", b64(commitment))));
            assertEquals(Set.of("pairingId", "desktopNonce", "expiresAt"), d.keySet());
            id = (String) d.get("pairingId");
            desktopNonce = Base64.getDecoder().decode((String) d.get("desktopNonce"));
        }

        Map<String, Object> values() {
            Map<String, Object> p = new HashMap<>();
            p.put("pairingId", id);
            p.put("publicKey", b64(phone.publicKey));
            p.put("clientNonce", b64(clientNonce));
            p.put("name", name);
            p.put("sig", phone.sign(RemoteDeviceProof.pairingMessage(desktop, id, commitment, desktopNonce)));
            return p;
        }

        Map<String, Object> reveal() {
            return service.handle("WB_PAIR_REVEAL", values());
        }

        Map<String, Object> status() {
            return service.handle("WB_PAIR_STATUS", Map.of("pairingId", id));
        }

        String code() {
            return RemoteDeviceProof.code(desktop, phone.publicKey, clientNonce, name, id, desktopNonce);
        }
    }

    private byte[] bytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> reply) {
        assertEquals(true, reply.get("ok"), reply.toString());
        return (Map<String, Object>) reply.get("data");
    }

    private static void refused(String kind, Map<String, Object> reply) {
        assertEquals(List.of(false, kind), List.of(reply.get("ok"), String.valueOf(reply.get("code"))), reply.toString());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(String key) {
        return (List<Map<String, Object>>) service.view().get(key);
    }

    /** 主人打开远程访问，并点了「添加设备」。 */
    private void addingADevice() {
        service.setEnabled(true);
        service.startAdding();
    }

    private Map<String, Object> hello() {
        return service.handle("WB_HELLO", phone.request("WB_HELLO", "{}"));
    }

    // ---------------------------------------------------------------- 开关

    @Test
    void offUntilTheOwnerTurnsItOnAndOnlyForThatAccount() {
        assertEquals("off", service.capability());
        assertEquals(false, service.view().get("enabled"));
        refused("REMOTE_OFF", service.handle("WB_PAIR_START", Map.of("commitment", b64(bytes(32)))));
        refused("REMOTE_OFF", hello());

        service.setEnabled(true);
        assertEquals("on", service.capability());
        assertEquals("on", start(true).capability(), "survives a restart");
        scope = "cn:account-2";
        assertEquals("off", service.capability());
        refused("REMOTE_OFF", hello());
        scope = null;
        assertEquals("off", service.capability());
        assertEquals("ACCOUNT_NEEDED", assertThrows(RemoteAccessException.class, () -> service.setEnabled(true)).getKind());
    }

    @Test
    void aBuildWithoutTheFeatureSaysNothingAndRefusesEverything() {
        service.setEnabled(true);
        service = start(false);
        assertNull(service.capability());
        assertEquals(false, service.view().get("available"));
        refused("REMOTE_DISABLED", hello());
        assertThrows(RemoteAccessException.class, () -> service.setEnabled(true));
    }

    // ---------------------------------------------------------------- 新设备

    @Test
    void aNewDeviceIsListedWithTheSameNumberAndGetsInOnlyAfterTheOwnerAllowsIt() {
        addingADevice();
        Pairing p = phone.pair("Test Phone");
        assertTrue(list("pending").isEmpty(), "nothing to decide before the values are shown");
        Map<String, Object> revealed = data(p.reveal());
        assertEquals("PENDING", revealed.get("state"));
        assertFalse(revealed.toString().contains(p.code()), "the number is not sent back through the server");
        Map<String, Object> waiting = list("pending").get(0);
        assertEquals(List.of("Test Phone", p.code()), List.of(waiting.get("name"), waiting.get("code")));
        refused("DEVICE_NOT_ALLOWED", hello());

        service.decide(p.id, true);
        assertEquals("ALLOWED", data(p.status()).get("state"));
        assertEquals(Map.of("allowed", true, "keepAwake", "off"), data(hello()));
        assertTrue(list("pending").isEmpty());
        assertEquals("Test Phone", list("devices").get(0).get("name"));
        RemoteDevice row = devices.findAll().get(0);
        assertEquals(List.of(phone.keyId(), b64(phone.publicKey), scope, desktop),
                List.of(row.getId(), row.getPublicKey(), row.getAccountScope(), row.getDesktopId()));
        service = start(true);
        data(hello());
    }

    @Test
    void keepAwakeIsTheOwnersChoiceAndEndsWithRemoteAccess() {
        assertEquals("off", service.keepAwake());
        assertEquals("REMOTE_OFF", assertThrows(RemoteAccessException.class, () -> service.setKeepAwake("on")).getKind());
        service.setEnabled(true);
        assertEquals("off", service.view().get("keepAwake"), "turning remote access on does not turn this on");
        for (String wrong : new String[]{null, "", "ON", "always"}) {
            assertThrows(IllegalArgumentException.class, () -> service.setKeepAwake(wrong));
        }
        service.setKeepAwake("auto");
        service.setEnabled(true);
        service = start(true);
        assertEquals("auto", service.keepAwake(), "kept over a restart and a repeated switch-on");
        phone.allowedAs("Test Phone");
        assertEquals("auto", data(hello()).get("keepAwake"));

        service.setEnabled(false);
        assertEquals(List.of("off", "off"), List.of(service.keepAwake(), service.view().get("keepAwake")));
        service.setEnabled(true);
        assertEquals("off", service.keepAwake());

        service.setKeepAwake("on");
        scope = "cn:account-2";
        assertEquals("off", service.keepAwake());
        service.setEnabled(true);
        assertEquals("off", service.keepAwake(), "another account does not inherit it");
        service.setKeepAwake("on");
        service.signedOut();
        service.setEnabled(true);
        assertEquals("off", service.keepAwake(), "signing out ends it too");
        stored.put(RemoteDeviceService.KEEP_AWAKE, "something else");
        assertEquals("off", service.keepAwake());
    }

    @Test
    void aRefusedDeviceStaysOut() {
        addingADevice();
        Pairing p = phone.pair("Test Phone");
        p.reveal();
        service.decide(p.id, false);
        assertEquals("DENIED", data(p.status()).get("state"));
        refused("DEVICE_NOT_ALLOWED", hello());
        assertEquals("PAIRING_GONE", assertThrows(RemoteAccessException.class, () -> service.decide(p.id, true)).getKind());
    }

    @Test
    void swappingAnyValueAfterTheCommitmentIsCaughtAndEndsThePairing() throws Exception {
        addingADevice();
        Phone other = new Phone();
        List<java.util.function.BiConsumer<Pairing, Map<String, Object>>> swaps = List.of(
                (p, v) -> {
                    v.put("publicKey", b64(other.publicKey));
                    v.put("sig", other.sign(RemoteDeviceProof.pairingMessage(desktop, p.id, p.commitment, p.desktopNonce)));
                },
                (p, v) -> v.put("clientNonce", b64(bytes(32))),
                (p, v) -> v.put("name", "Office computer"),
                (p, v) -> v.put("sig", b64(bytes(64))));
        for (var swap : swaps) {
            Pairing p = phone.pair("Test Phone");
            Map<String, Object> values = p.values();
            swap.accept(p, values);
            refused("REQUEST_INVALID", service.handle("WB_PAIR_REVEAL", values));
            refused("PAIRING_GONE", p.reveal());
        }
        assertTrue(list("pending").isEmpty());
    }

    /** 中间人对电脑从头用自己的钥匙发起：两边各自都走得通，但主人看到的号码与手机上的不同。 */
    @Test
    void aSwappedKeyFromTheStartShowsADifferentNumber() throws Exception {
        addingADevice();
        Pairing real = new Pairing(phone, "Test Phone");
        real.id = "ab".repeat(16);          // 中间人冒充电脑给手机的回答
        real.desktopNonce = bytes(32);
        int same = 0;
        for (int i = 0; i < 5; i++) {
            Pairing fake = new Phone().pair("Test Phone");
            fake.reveal();
            String shown = (String) list("pending").stream().filter(w -> fake.id.equals(w.get("id"))).findFirst().orElseThrow().get("code");
            assertEquals(fake.code(), shown);
            if (shown.equals(real.code())) same++;
        }
        assertTrue(same < 2);
    }

    @Test
    void aPairingLastsTenMinutes() {
        addingADevice();
        Pairing p = phone.pair("Test Phone");
        p.reveal();
        now.addAndGet(10 * MINUTE - 1);
        assertEquals("PENDING", data(p.status()).get("state"));
        now.addAndGet(1);
        assertTrue(list("pending").isEmpty());
        assertThrows(RemoteAccessException.class, () -> service.decide(p.id, true));
        refused("PAIRING_GONE", p.status());
        assertEquals(0, devices.count());
    }

    @Test
    void aLostAnswerCanBeAskedAgainAndARestartedPageLeavesOneNumber() {
        addingADevice();
        Pairing first = phone.pair("Test Phone");
        first.reveal();
        assertEquals("PENDING", data(first.reveal()).get("state"));
        Pairing second = phone.pair("Test Phone");
        second.reveal();
        assertEquals(List.of(second.id), list("pending").stream().map(w -> w.get("id")).toList());
        refused("PAIRING_GONE", first.status());
    }

    /** 申请一次，返回被拒的原因；接受了返回 null。 */
    private String startOnce() {
        Map<String, Object> reply = service.handle("WB_PAIR_START", Map.of("commitment", b64(bytes(32))));
        return Boolean.TRUE.equals(reply.get("ok")) ? null : (String) reply.get("code");
    }

    @Test
    void newDevicesAreAcceptedOnlyForTenMinutesAfterTheOwnerAsksForOne() {
        assertEquals("REMOTE_OFF", assertThrows(RemoteAccessException.class, () -> service.startAdding()).getKind());
        service.setEnabled(true);
        assertNull(service.view().get("addingUntil"));
        assertEquals("ADDING_CLOSED", startOnce());
        service.startAdding();
        assertEquals(now.get() + 10 * MINUTE, service.view().get("addingUntil"));
        now.addAndGet(10 * MINUTE - 1);
        assertNull(startOnce());
        now.addAndGet(1);
        assertEquals("ADDING_CLOSED", startOnce());
        assertNull(service.view().get("addingUntil"));
    }

    @Test
    void fiveTriesPerClickAndTheOwnerCanAlwaysClickAgain() {
        addingADevice();
        Pairing waiting = phone.pair("Test Phone");
        data(waiting.reveal());
        for (int i = 0; i < 4; i++) assertNull(startOnce());
        assertEquals("PAIRING_LIMIT", startOnce());
        assertEquals(true, service.view().get("addingUsedUp"));
        assertEquals(1, list("pending").size(), "a device that is already waiting can still be allowed");
        for (int round = 0; round < 8; round++) {
            service.startAdding();
            assertEquals(false, service.view().get("addingUsedUp"));
            for (int i = 0; i < 5; i++) assertNull(startOnce());
            assertEquals("PAIRING_LIMIT", startOnce());
        }
        refused("PAIRING_GONE", waiting.status());
    }

    @Test
    void allowingOneEndsTheRound() throws Exception {
        addingADevice();
        Pairing mine = phone.pair("Test Phone");
        data(mine.reveal());
        Pairing other = new Phone().pair("Another");
        data(other.reveal());
        service.decide(mine.id, true);
        assertTrue(list("pending").isEmpty());
        assertNull(service.view().get("addingUntil"));
        assertEquals("ADDING_CLOSED", startOnce());
        refused("PAIRING_GONE", other.status());
        assertEquals("ALLOWED", data(mine.status()).get("state"), "the allowed device still gets its answer");
    }

    @Test
    void refusingOneKeepsTheRoundOpen() {
        addingADevice();
        Pairing p = phone.pair("Test Phone");
        data(p.reveal());
        service.decide(p.id, false);
        assertNull(startOnce());
    }

    @Test
    void aRestartOrTheSwitchEndsTheRound() {
        addingADevice();
        service = start(true);
        assertEquals("ADDING_CLOSED", startOnce());
        service.startAdding();
        service.setEnabled(false);
        service.setEnabled(true);
        assertEquals("ADDING_CLOSED", startOnce());
    }

    @Test
    void namesLongerThanTheLimitAreRefusedOnBothSidesAlike() {
        addingADevice();
        data(phone.pair("n".repeat(64)).reveal());
        refused("REQUEST_INVALID", phone.pair("n".repeat(65)).reveal());
    }

    // ---------------------------------------------------------------- 退出登录、换账户

    @Test
    void signingOutTurnsItOffAndForgetsEveryDevice() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        service.startAdding();
        Pairing waiting = phone.pair("Test Phone");
        scope = null;                       // 退出之后才走到清理，那时已经取不到账户
        service.signedOut();
        assertEquals(0, devices.count());
        scope = "cn:account-1";
        assertEquals("off", service.capability(), "signing in again does not turn it back on");
        service.setEnabled(true);
        refused("DEVICE_NOT_ALLOWED", hello());
        refused("PAIRING_GONE", waiting.status());
        assertEquals("ADDING_CLOSED", startOnce());
        phone.allowedAs("Test Phone");
        data(hello());
    }

    /** 断网、登录临时失效时取不到账户编号：只是暂时不放行，名单和开关都留着。 */
    @Test
    void aSignInThatIsOnlyUnavailableForNowKeepsEverything() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        scope = null;
        refused("REMOTE_OFF", hello());
        service.accountConnected();
        service.view();
        assertEquals(1, devices.count());
        scope = "cn:account-1";
        service.accountConnected();
        data(hello());
    }

    /** 连上了却还不知道是谁：可能换了人，先停下手机发起的回答；名单和开关等认出来再说。 */
    @Test
    void connectingBeforeTheAccountIsKnownStopsWhatPhonesStarted() {
        DesktopWorkbenchRelayService workbench = mock(DesktopWorkbenchRelayService.class);
        service.setWorkbench(workbench);
        scope = null;
        service.accountConnected();
        verify(workbench, never()).stopRemoteTurns();
        scope = "cn:account-1";
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        scope = null;
        service.accountConnected();
        verify(workbench, times(1)).stopRemoteTurns();
        assertEquals(1, devices.count());
        scope = "cn:account-1";
        service.accountConnected();
        verify(workbench, times(1)).stopRemoteTurns();
        assertTrue(service.enabled());
    }

    @Test
    void connectingAsSomeoneElseForgetsTheOldDevices() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        service.startAdding();
        scope = "cn:account-2";
        service.accountConnected();
        assertEquals(0, devices.count());
        scope = "cn:account-1";
        assertEquals("off", service.capability());
    }

    // ---------------------------------------------------------------- 撤销与正在执行的请求

    /** 核对和执行在同一把锁里：撤销要等正在执行的那个做完才返回，返回之后再没有它的动作。 */
    @Test
    void onceRevokeReturnsNothingFromThatDeviceIsStillRunning() throws Exception {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        CountDownLatch running = new CountDownLatch(1), finish = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean();
        DesktopWorkbenchRelayService workbench = mock(DesktopWorkbenchRelayService.class);
        when(workbench.handle(anyString(), anyString())).thenAnswer(i -> {
            running.countDown();
            assertTrue(finish.await(20, TimeUnit.SECONDS));
            done.set(true);
            return Map.of();
        });
        service.setWorkbench(workbench);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Map<String, Object> q = phone.request("WB_PROJECTS", "{}");
            var request = pool.submit(() -> service.handle("WB_PROJECTS", q));
            assertTrue(running.await(20, TimeUnit.SECONDS));
            var revoked = pool.submit(() -> {
                service.revoke(phone.keyId());
                return done.get();
            });
            assertThrows(TimeoutException.class, () -> revoked.get(300, TimeUnit.MILLISECONDS));
            finish.countDown();
            assertTrue(revoked.get(20, TimeUnit.SECONDS), "revoke returned before the running request had finished");
            data(request.get(20, TimeUnit.SECONDS));
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
        refused("DEVICE_NOT_ALLOWED", service.handle("WB_PROJECTS", phone.request("WB_PROJECTS", "{}")));
        verify(workbench, times(1)).handle(anyString(), anyString());
    }

    @Test
    void turningItOffDropsWaitingDevicesAndKeepsAllowedOnesForNextTime() throws Exception {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        service.startAdding();
        Pairing waiting = new Phone().pair("Another");
        waiting.reveal();
        service.setEnabled(false);
        refused("REMOTE_OFF", hello());
        service.setEnabled(true);
        assertTrue(list("pending").isEmpty());
        data(hello());
    }

    // ---------------------------------------------------------------- 每个请求

    @Test
    void revokedMeansTheNextRequestIsRefused() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        data(hello());
        service.revoke(phone.keyId());
        refused("DEVICE_NOT_ALLOWED", hello());
        assertTrue(list("devices").isEmpty());
    }

    @Test
    void changingAnythingThatWasSignedIsRefused() throws Exception {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        Phone other = new Phone();
        Map<String, Object> swaps = new LinkedHashMap<>();
        swaps.put("body", "{ }");
        swaps.put("ts", now.get() + 1);
        swaps.put("nonce", b64(bytes(16)));
        swaps.put("sig", b64(bytes(64)));
        swaps.forEach((field, value) -> {
            Map<String, Object> q = phone.request("WB_HELLO", "{}");
            q.put(field, value);
            refused("REQUEST_INVALID", service.handle("WB_HELLO", q));
        });
        refused("REQUEST_INVALID", service.handle("WB_OTHER", phone.request("WB_HELLO", "{}")));
        Map<String, Object> borrowed = other.request("WB_HELLO", "{}");
        borrowed.put("keyId", phone.keyId());
        refused("REQUEST_INVALID", service.handle("WB_HELLO", borrowed));
        for (String field : List.of("keyId", "ts", "nonce", "body", "sig")) {
            Map<String, Object> q = phone.request("WB_HELLO", "{}");
            q.remove(field);
            refused("REQUEST_INVALID", service.handle("WB_HELLO", q));
        }
        refused("REQUEST_INVALID", service.handle("WB_HELLO", phone.request("WB_HELLO", "x".repeat(64 * 1024 + 1))));
        refused("UNKNOWN_ACTION", service.handle("WB_OTHER", phone.request("WB_OTHER", "{}")));
    }

    @Test
    void theSameRequestWorksOnceEvenAfterARestart() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        Map<String, Object> q = phone.request("WB_HELLO", "{}");
        data(service.handle("WB_HELLO", q));
        refused("REQUEST_REPEATED", service.handle("WB_HELLO", q));
        service = start(true);
        refused("REQUEST_REPEATED", service.handle("WB_HELLO", q));
    }

    @Test
    void ofManyCopiesAtOnceExactlyOneRuns() throws Exception {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        Map<String, Object> q = phone.request("WB_HELLO", "{}");
        var pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Map<String, Object>>> copies = Collections.nCopies(8, () -> service.handle("WB_HELLO", q));
            int ran = 0;
            for (var f : pool.invokeAll(copies)) {
                if (Boolean.TRUE.equals(f.get().get("ok"))) ran++;
                else refused("REQUEST_REPEATED", f.get());
            }
            assertEquals(1, ran);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void requestsOlderOrNewerThanTwoMinutesAreRefused() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        long at = now.get();
        for (long shift : new long[]{-120_000, 120_000}) {
            Map<String, Object> q = phone.request("WB_HELLO", "{}");
            now.set(at + shift);
            data(service.handle("WB_HELLO", q));
            now.set(at);
            q = phone.request("WB_HELLO", "{}");
            now.set(at + shift + Long.signum(shift));
            refused("REQUEST_EXPIRED", service.handle("WB_HELLO", q));
            now.set(at);
        }
    }

    @Test
    void anotherAccountOrAnotherComputerIsRefused() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        scope = "cn:account-2";
        service.setEnabled(true);
        refused("DEVICE_NOT_ALLOWED", hello());
        assertTrue(list("devices").isEmpty());
        scope = "cn:account-1";
        service.setEnabled(true);
        Map<String, Object> forA = phone.request("WB_HELLO", "{}");
        desktop = "desktop-b";
        refused("DEVICE_NOT_ALLOWED", service.handle("WB_HELLO", forA));
        refused("DEVICE_NOT_ALLOWED", hello());
        desktop = "desktop-a";
        data(hello());
    }

    /** 同一把钥匙在两台电脑都允许过，给甲的请求也不能拿去给乙。 */
    @Test
    void aRequestForOneComputerDoesNotWorkOnAnother() {
        service.setEnabled(true);
        Map<String, Object> forA = phone.request("WB_HELLO", "{}");
        desktop = "desktop-b";
        phone.allowedAs("Test Phone");
        refused("REQUEST_INVALID", service.handle("WB_HELLO", forA));
        data(hello());
    }

    @Test
    void aDeviceUnusedForThirtyDaysMustBeAllowedAgain() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        now.addAndGet(29 * DAY);
        data(hello());
        assertEquals(now.get(), list("devices").get(0).get("lastUsedAt"));
        now.addAndGet(30 * DAY);
        data(hello());
        now.addAndGet(30 * DAY + 1);
        refused("DEVICE_NOT_ALLOWED", hello());
        assertTrue(list("devices").isEmpty());
        assertEquals(0, devices.count());
    }

    @Test
    void usedNumbersAreCleanedUpOnlyLongAfterTheyExpire() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        data(hello());
        now.addAndGet(DAY);
        data(hello());
        assertEquals(2, count());
        now.addAndGet(2 * 60 * MINUTE);
        data(hello());
        assertEquals(2, count());
    }

    private int count() {
        return jdbc.queryForObject("select count(*) from remote_device_nonce", Integer.class);
    }

    @Test
    void logsCarryNoKeyNumberNameOrContent() {
        Logger log = (Logger) LoggerFactory.getLogger("com.checkba");
        Level before = log.getLevel();
        ListAppender<ILoggingEvent> seen = new ListAppender<>();
        seen.start();
        log.setLevel(Level.TRACE);
        log.addAppender(seen);
        List<String> secrets = new ArrayList<>(List.of("Test Phone", "canary-body", phone.keyId(), b64(phone.publicKey), scope));
        try {
            addingADevice();
            Pairing p = phone.pair("Test Phone");
            data(p.reveal());
            secrets.addAll(List.of(p.code(), p.id, b64(p.clientNonce), b64(p.desktopNonce)));
            service.decide(p.id, true);
            Map<String, Object> q = phone.request("WB_HELLO", "canary-body");
            secrets.addAll(List.of((String) q.get("sig"), (String) q.get("nonce")));
            data(service.handle("WB_HELLO", q));
            refused("REQUEST_REPEATED", service.handle("WB_HELLO", q));
            q.put("body", "canary-body-2");
            refused("REQUEST_INVALID", service.handle("WB_HELLO", q));
            service.revoke(phone.keyId());
        } finally {
            log.detachAppender(seen);
            log.setLevel(before);
        }
        assertTrue(seen.list.size() >= 4, "it did log");
        for (ILoggingEvent e : seen.list) {
            for (String secret : secrets) assertFalse(e.getFormattedMessage().contains(secret), e.getFormattedMessage());
        }
    }

    /** 过期的一条都不做：不登记配对、不亮号码、不放行，也不占请求编号；重新来一次照常。 */
    @Test
    void expiredRequestsDoNothing() {
        service.setEnabled(true);
        service.startAdding();
        RelayDeadline late = RelayDeadline.startingNow().allowing(0);
        refused("COMMAND_EXPIRED", service.handle("WB_PAIR_START", Map.of("commitment", b64(bytes(32))), late));
        for (int n = 0; n < 2; n++) {
            Pairing p = phone.pair("Test Phone");
            AtomicLong calls = new AtomicLong(-1);
            int step = n;
            refused("COMMAND_EXPIRED", service.handle("WB_PAIR_REVEAL", p.values(),
                    RelayDeadline.startingNow(() -> 0, () -> 0, () -> calls.getAndIncrement() < step ? 0 : 1)));
            assertTrue(list("pending").isEmpty());
        }
        phone.allowedAs("Test Phone");
        Map<String, Object> q = phone.request("WB_HELLO", "{}");
        refused("COMMAND_EXPIRED", service.handle("WB_HELLO", q, late));
        assertEquals(0, jdbc.queryForObject("select count(*) from remote_device_nonce", Integer.class));
        data(service.handle("WB_HELLO", q));
    }

    // ---------------------------------------------------------------- 发消息：查账户时放开锁，回来重新核对

    /** 会发消息的工作台替身；whileChecking 在查账户那一会儿执行，那时没有拿锁。 */
    private DesktopWorkbenchRelayService sending(Runnable whileChecking) {
        DesktopWorkbenchRelayService workbench = mock(DesktopWorkbenchRelayService.class);
        when(workbench.prepare(anyString(), anyString())).thenAnswer(i -> {
            assertTrue(Thread.holdsLock(service));
            return new RemoteChatTurns.Turn(1L, 2L, null, null, "x", "request-1");
        });
        doAnswer(i -> {
            assertFalse(Thread.holdsLock(service), "no network while holding the lock");
            whileChecking.run();
            return null;
        }).when(workbench).checkAccount(any());
        when(workbench.start(any(), anyString(), any())).thenAnswer(i -> {
            assertTrue(Thread.holdsLock(service));
            return Map.of("accepted", true);
        });
        service.setWorkbench(workbench);
        return workbench;
    }

    private Map<String, Object> sendOne() {
        return service.handle("WB_SEND", phone.request("WB_SEND", "{}"));
    }

    @Test
    void theAccountIsCheckedWithoutTheLockAndTheMessageStartedWithIt() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        DesktopWorkbenchRelayService workbench = sending(() -> { });
        assertEquals(true, data(sendOne()).get("accepted"));
        verify(workbench, times(1)).start(any(), anyString(), any());
    }

    @Test
    void whateverIsTurnedOffDuringTheAccountCheckStopsTheMessage() {
        String first = scope;
        Map<String, Runnable> off = new LinkedHashMap<>();
        off.put("switched off", () -> service.setEnabled(false));
        off.put("off and on again", () -> { service.setEnabled(false); service.setEnabled(true); });
        off.put("signed out", () -> service.signedOut());
        off.put("another account", () -> scope = "cn:account-2");
        off.forEach((what, change) -> {
            scope = first;
            service.setEnabled(true);
            phone.allowedAs("Test Phone");
            DesktopWorkbenchRelayService workbench = sending(change);
            refused("REMOTE_OFF", sendOne());
            verify(workbench, never()).start(any(), anyString(), any());
        });
        scope = first;
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        DesktopWorkbenchRelayService workbench = sending(() -> service.revoke(phone.keyId()));
        refused("DEVICE_NOT_ALLOWED", sendOne());
        verify(workbench, never()).start(any(), anyString(), any());
    }

    @Test
    void aMessageThatExpiresDuringTheAccountCheckIsNotStarted() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        AtomicLong wakes = new AtomicLong();
        DesktopWorkbenchRelayService workbench = sending(wakes::incrementAndGet);
        refused("COMMAND_EXPIRED", service.handle("WB_SEND", phone.request("WB_SEND", "{}"), RelayDeadline.startingNow(() -> 0, () -> 0, wakes::get)));
        verify(workbench).checkAccount(any());
        verify(workbench, never()).start(any(), anyString(), any());
    }

    @Test
    void aResentMessageDoesNotAskAboutTheAccountAgain() {
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        DesktopWorkbenchRelayService workbench = sending(() -> { });
        RemoteChatTurns.Turn again = mock(RemoteChatTurns.Turn.class);
        when(again.resent()).thenReturn(true);
        doReturn(again).when(workbench).prepare(anyString(), anyString());
        data(sendOne());
        verify(workbench, never()).checkAccount(any());
    }

    /** 关开关、退出登录、换账户都停掉手机发起的回答；只撤销一台设备不停。停不掉也不挡住清理。 */
    @Test
    void closingRemoteAccessStopsWhatPhonesStarted() {
        DesktopWorkbenchRelayService workbench = mock(DesktopWorkbenchRelayService.class);
        doThrow(new IllegalStateException("x")).when(workbench).stopRemoteTurns();
        service.setWorkbench(workbench);
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        service.revoke(phone.keyId());
        service.accountConnected();
        verify(workbench, never()).stopRemoteTurns();
        service.setEnabled(false);
        verify(workbench, times(1)).stopRemoteTurns();
        service.setEnabled(true);
        phone.allowedAs("Test Phone");
        service.signedOut();
        verify(workbench, times(2)).stopRemoteTurns();
        assertEquals(0, devices.count());
        assertFalse(service.enabled());
        service.setEnabled(true);
        scope = "cn:account-2";
        service.accountConnected();
        verify(workbench, times(3)).stopRemoteTurns();
        assertTrue(stored.values().stream().noneMatch("cn:account-1"::equals));
    }
}
