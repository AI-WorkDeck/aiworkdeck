// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.RemoteDevice;
import com.checkba.repository.RemoteDeviceRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static com.checkba.service.mobile.RemoteAccessException.*;

/**
 * 远程访问的电脑一侧（dev-board#1918）：开关、允许名单、新设备核对、每个请求的核对与防重放。只在桌面端存在。
 *
 * <p>云端只转交，不可信：账户登录本身不够，设备要由电脑主人在这台电脑上允许过，每个请求还要带那台设备的签名。
 * 规格 {@code docs/superpowers/specs/2026-12-29-remote-device-protocol.md}。
 * 日志只写动作和结果，不写名称、公钥、核对码、签名、请求内容。
 */
@Service
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@Slf4j
public class RemoteDeviceService {

    static final String ACTION_PREFIX = "WB_";
    static final String ENABLED_FOR = "remote_access.enabled_for";
    static final String KEEP_AWAKE = "remote_access.keep_awake";
    static final String KEEP_AWAKE_OFF = "off";
    static final String KEEP_AWAKE_AUTO = "auto";
    static final String KEEP_AWAKE_ON = "on";
    static final long PAIRING_TTL_MS = 10 * 60_000;
    /**
     * 发起核对的次数上限。摘要在先只保证每次发起的核对码猜不准；云端可以拿着浏览器的码反复对电脑发起，
     * 直到碰上一样的，所以次数必须封顶：一天 20 次，碰上的机会是五万分之一。
     */
    static final int STARTS_PER_TEN_MINUTES = 5;
    static final int STARTS_PER_DAY = 20;
    private static final long DAY_MS = 24 * 3_600_000L;
    static final long REQUEST_WINDOW_MS = 120_000;
    /** 编号比时间窗口多留一天：电脑的钟往回拨一点时，旧请求仍然认得出来。 */
    static final long NONCE_KEEP_MS = DAY_MS;
    static final int MAX_BODY_CHARS = 64 * 1024;
    static final int UNUSED_DAYS = 30;
    private static final long TOUCH_EVERY_MS = 60_000;

    private enum State { STARTED, PENDING, ALLOWED, DENIED }

    private static final class Pairing {
        final String id;
        final String accountScope;
        final String desktopId;
        final byte[] commitment;
        final byte[] desktopNonce;
        final long expiresAt;
        State state = State.STARTED;
        byte[] publicKey;
        String name;
        String code;

        Pairing(String id, String accountScope, String desktopId, byte[] commitment, byte[] desktopNonce, long expiresAt) {
            this.id = id;
            this.accountScope = accountScope;
            this.desktopId = desktopId;
            this.commitment = commitment;
            this.desktopNonce = desktopNonce;
            this.expiresAt = expiresAt;
        }
    }

    private final boolean available;
    private final AccountService account;
    private final SystemSettingService settings;
    private final RemoteDeviceRepository devices;
    private final JdbcTemplate jdbc;
    private final Supplier<String> desktopId;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Pairing> pairings = new LinkedHashMap<>();
    private final Deque<Long> starts = new ArrayDeque<>();
    private long nextNonceCleanup;

    @Autowired
    public RemoteDeviceService(@Value("${mobile.relay.workbench-enabled:false}") boolean available,
                               AccountService account, SystemSettingService settings, RemoteDeviceRepository devices,
                               JdbcTemplate jdbc, ObjectProvider<MobileRelayClientService> relay) {
        this(available, account, settings, devices, jdbc, () -> relay.getObject().deviceId(), System::currentTimeMillis);
    }

    RemoteDeviceService(boolean available, AccountService account, SystemSettingService settings, RemoteDeviceRepository devices,
                        JdbcTemplate jdbc, Supplier<String> desktopId, LongSupplier clock) {
        this.available = available;
        this.account = account;
        this.settings = settings;
        this.devices = devices;
        this.jdbc = jdbc;
        this.desktopId = desktopId;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 开关

    /** 整个功能在这个版本里开没开放；没开放时设置页不显示，取件也不报。 */
    public boolean available() {
        return available;
    }

    /** 主人打开了，而且还是打开时的那个账户：换账户后要重新打开。 */
    public boolean enabled() {
        return enabledScope() != null;
    }

    private String enabledScope() {
        if (!available) return null;
        String scope = account.billingAccountOrNull();
        return scope != null && scope.equals(settings.get(ENABLED_FOR, "")) ? scope : null;
    }

    public synchronized void setEnabled(boolean on) {
        if (!available) throw new RemoteAccessException(REMOTE_DISABLED);
        pairings.clear();
        starts.clear();
        // 保持唤醒跟着远程访问走：关掉、或换账户后重新打开，都回到「关」，要主人再选一次
        if (!on || !enabled()) settings.remove(KEEP_AWAKE);
        if (!on) {
            settings.remove(ENABLED_FOR);
            return;
        }
        settings.set(ENABLED_FOR, requireAccount());
    }

    /** 保持电脑唤醒的档位 on / auto（仅 AI 工作时）/ off。远程访问没开着就一定是 off，存的值不认识也是。 */
    public String keepAwake() {
        return enabled() ? storedKeepAwake() : KEEP_AWAKE_OFF;
    }

    private String storedKeepAwake() {
        String mode = settings.get(KEEP_AWAKE, KEEP_AWAKE_OFF);
        return KEEP_AWAKE_ON.equals(mode) || KEEP_AWAKE_AUTO.equals(mode) ? mode : KEEP_AWAKE_OFF;
    }

    /** 只有这台电脑的设置页能改；远程来的动作里没有这一项。 */
    public synchronized void setKeepAwake(String mode) {
        if (!KEEP_AWAKE_ON.equals(mode) && !KEEP_AWAKE_AUTO.equals(mode) && !KEEP_AWAKE_OFF.equals(mode)) {
            throw new IllegalArgumentException("Unknown mode");
        }
        if (enabledScope() == null) throw new RemoteAccessException(REMOTE_OFF);
        settings.set(KEEP_AWAKE, mode);
    }

    private String requireAccount() {
        String scope = account.billingAccountOrNull();
        if (scope == null) {
            try {
                account.profileIdentity(); // 老版本连接的账户没存编号，补拉一次
            } catch (RuntimeException e) {
                log.info("远程访问：取不到账户编号 type={}", e.getClass().getSimpleName());
            }
            scope = account.billingAccountOrNull();
        }
        if (scope == null) throw new RemoteAccessException(ACCOUNT_NEEDED);
        return scope;
    }

    // ---------------------------------------------------------------- 本机设置页

    public synchronized Map<String, Object> view() {
        String scope = enabledScope();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", available);
        out.put("enabled", scope != null);
        out.put("keepAwake", scope != null ? storedKeepAwake() : KEEP_AWAKE_OFF);
        List<Map<String, Object>> waiting = new ArrayList<>();
        List<Map<String, Object>> allowed = new ArrayList<>();
        if (scope != null) {
            dropExpiredPairings();
            for (Pairing p : pairings.values()) {
                if (p.state != State.PENDING || !current(p, scope)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", p.id);
                m.put("name", p.name);
                m.put("code", p.code);
                m.put("expiresAt", p.expiresAt);
                waiting.add(m);
            }
            devices.deleteUnusedSince(oldestUse());
            for (RemoteDevice d : devices.findByAccountScopeAndDesktopIdOrderByLastUsedAtDesc(scope, desktopId.get())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", d.getId());
                m.put("name", d.getName());
                m.put("allowedAt", d.getAllowedAt().toInstant(ZoneOffset.UTC).toEpochMilli());
                m.put("lastUsedAt", d.getLastUsedAt().toInstant(ZoneOffset.UTC).toEpochMilli());
                allowed.add(m);
            }
        }
        out.put("pending", waiting);
        out.put("devices", allowed);
        return out;
    }

    public synchronized void decide(String pairingId, boolean allow) {
        String scope = enabledScope();
        if (scope == null) throw new RemoteAccessException(REMOTE_OFF);
        dropExpiredPairings();
        Pairing p = pairings.get(pairingId);
        if (p == null || p.state != State.PENDING || !current(p, scope)) throw new RemoteAccessException(PAIRING_GONE);
        if (allow) {
            RemoteDevice d = new RemoteDevice();
            d.setId(RemoteDeviceProof.keyId(p.publicKey));
            d.setPublicKey(Base64.getEncoder().encodeToString(p.publicKey));
            d.setName(p.name);
            d.setAccountScope(p.accountScope);
            d.setDesktopId(p.desktopId);
            d.setAllowedAt(utcNow());
            d.setLastUsedAt(d.getAllowedAt());
            devices.save(d);
        }
        p.state = allow ? State.ALLOWED : State.DENIED;
        log.info("远程访问：新设备{}", allow ? "已允许" : "已拒绝");
    }

    /** 下一个请求起就进不来。 */
    public synchronized void revoke(String deviceKeyId) {
        String scope = enabledScope();
        if (scope == null) throw new RemoteAccessException(REMOTE_OFF);
        devices.revoke(deviceKeyId, scope, desktopId.get());
        log.info("远程访问：已撤销一台设备");
    }

    // ---------------------------------------------------------------- 中转来的动作

    /** 取件时报给云端：on / off；这个版本没开放时不报（云端回「请更新」）。 */
    public String capability() {
        return !available ? null : enabled() ? MobileAssignmentRelayStore.ON : MobileAssignmentRelayStore.OFF;
    }

    /** 所有 {@code WB_*} 动作的唯一入口，返回回传云端的 body。不抛异常。 */
    Map<String, Object> handle(String action, Map<String, Object> params) {
        try {
            String scope = enabledScope();
            if (!available) throw new RemoteAccessException(REMOTE_DISABLED);
            if (scope == null) throw new RemoteAccessException(REMOTE_OFF);
            return ok(switch (action) {
                case "WB_PAIR_START" -> pairStart(scope, params);
                case "WB_PAIR_REVEAL" -> pairReveal(scope, params);
                case "WB_PAIR_STATUS" -> pairStatus(scope, params);
                default -> execute(authenticate(scope, action, params), action, (String) params.get("body"));
            });
        } catch (MobileAssistantRelayException e) {
            log.info("远程访问：拒绝 kind={}", e.getKind());
            return DesktopAssistantRelayService.refused(e);
        } catch (RuntimeException e) {
            log.warn("远程访问：处理失败 type={}", e.getClass().getSimpleName());
            return DesktopAssistantRelayService.refused(new RemoteAccessException(REQUEST_INVALID));
        }
    }

    /** 已核对过的请求。新的工作台动作加在这里，不要绕开 {@link #authenticate}。 */
    private Map<String, Object> execute(RemoteDevice device, String action, String body) {
        if ("WB_HELLO".equals(action)) return Map.of("allowed", true, "keepAwake", keepAwake());
        throw new MobileAssistantRelayException(MobileAssistantRelayException.UNKNOWN_ACTION, null);
    }

    /** 名单 → 签名 → 时间 → 编号，全过才算本人。编号在执行之前就记下：同一个请求不会执行第二次。 */
    private RemoteDevice authenticate(String scope, String action, Map<String, Object> params) {
        byte[] nonce = RemoteDeviceProof.decodeCanonicalBase64(params.get("nonce"), RemoteDeviceProof.REQUEST_NONCE_BYTES);
        byte[] sig = RemoteDeviceProof.decodeCanonicalBase64(params.get("sig"), RemoteDeviceProof.SIGNATURE_BYTES);
        if (nonce == null || sig == null || !(params.get("ts") instanceof Long || params.get("ts") instanceof Integer)
                || !(params.get("keyId") instanceof String keyId)
                || !(params.get("body") instanceof String body) || body.length() > MAX_BODY_CHARS) {
            throw new RemoteAccessException(REQUEST_INVALID);
        }
        long ts = ((Number) params.get("ts")).longValue();
        String desktop = desktopId.get();
        RemoteDevice device = devices.findByIdAndAccountScopeAndDesktopId(keyId, scope, desktop)
                .filter(d -> !d.getLastUsedAt().isBefore(oldestUse()))
                .orElseThrow(() -> new RemoteAccessException(DEVICE_NOT_ALLOWED));
        byte[] publicKey = Base64.getDecoder().decode(device.getPublicKey());
        if (!RemoteDeviceProof.verify(publicKey, RemoteDeviceProof.requestMessage(desktop, action, body, ts, nonce), sig)) {
            throw new RemoteAccessException(REQUEST_INVALID);
        }
        long now = clock.getAsLong();
        if (ts < now - REQUEST_WINDOW_MS || ts > now + REQUEST_WINDOW_MS) throw new RemoteAccessException(REQUEST_EXPIRED);
        rememberNonce(keyId + HexFormat.of().formatHex(nonce), ts);
        if (device.getLastUsedAt().toInstant(ZoneOffset.UTC).toEpochMilli() < now - TOUCH_EVERY_MS) devices.touch(keyId, utcNow());
        return device;
    }

    private void rememberNonce(String id, long ts) {
        try {
            jdbc.update("insert into remote_device_nonce (id, expires_at) values (?, ?)", id, ts + REQUEST_WINDOW_MS + NONCE_KEEP_MS);
        } catch (DuplicateKeyException e) {
            throw new RemoteAccessException(REQUEST_REPEATED);
        }
        long now = clock.getAsLong();
        synchronized (this) {
            if (now < nextNonceCleanup) return;
            nextNonceCleanup = now + 3_600_000;
        }
        jdbc.update("delete from remote_device_nonce where expires_at < ?", now);
    }

    // ---------------------------------------------------------------- 新设备核对：先摘要，再换随机数，最后公开原值

    private synchronized Map<String, Object> pairStart(String scope, Map<String, Object> params) {
        byte[] commitment = RemoteDeviceProof.decodeCanonicalBase64(params.get("commitment"), 32);
        if (commitment == null) throw new RemoteAccessException(REQUEST_INVALID);
        dropExpiredPairings();
        long now = clock.getAsLong();
        while (!starts.isEmpty() && now - starts.peekFirst() >= DAY_MS) starts.removeFirst();
        if (starts.size() >= STARTS_PER_DAY
                || starts.stream().filter(at -> now - at < PAIRING_TTL_MS).count() >= STARTS_PER_TEN_MINUTES) {
            throw new RemoteAccessException(PAIRING_LIMIT);
        }
        starts.addLast(now);
        Pairing p = new Pairing(HexFormat.of().formatHex(randomBytes(16)), scope, desktopId.get(), commitment,
                randomBytes(RemoteDeviceProof.PAIRING_NONCE_BYTES), now + PAIRING_TTL_MS);
        pairings.put(p.id, p);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pairingId", p.id);
        out.put("desktopNonce", Base64.getEncoder().encodeToString(p.desktopNonce));
        out.put("expiresAt", p.expiresAt);
        return out;
    }

    /** 公开的原值要对得上先前的摘要；对不上就作废，不能换一组再试。核对码只在本机显示，不回传。 */
    private synchronized Map<String, Object> pairReveal(String scope, Map<String, Object> params) {
        Pairing p = pairing(scope, params);
        byte[] publicKey = RemoteDeviceProof.decodeCanonicalBase64(params.get("publicKey"), RemoteDeviceProof.KEY_BYTES);
        byte[] clientNonce = RemoteDeviceProof.decodeCanonicalBase64(params.get("clientNonce"), RemoteDeviceProof.PAIRING_NONCE_BYTES);
        byte[] sig = RemoteDeviceProof.decodeCanonicalBase64(params.get("sig"), RemoteDeviceProof.SIGNATURE_BYTES);
        boolean valid = publicKey != null && clientNonce != null && sig != null
                && params.get("name") instanceof String name && name.length() <= 256
                && MessageDigest.isEqual(p.commitment, RemoteDeviceProof.commitment(p.desktopId, publicKey, clientNonce, name))
                && RemoteDeviceProof.verify(publicKey,
                        RemoteDeviceProof.pairingMessage(p.desktopId, p.id, p.commitment, p.desktopNonce), sig);
        if (!valid) {
            if (p.state == State.STARTED) pairings.remove(p.id);
            throw new RemoteAccessException(REQUEST_INVALID);
        }
        if (p.state == State.STARTED) { // 回应丢了、同一组原值再送一次的，照旧回答
            String given = (String) params.get("name");
            // 同一台设备刷新页面重来：只留最新的一条，免得主人看到两个核对码
            pairings.values().removeIf(o -> o.state == State.PENDING && MessageDigest.isEqual(o.publicKey, publicKey));
            p.publicKey = publicKey;
            p.name = RemoteDeviceProof.sanitizeName(given);
            p.code = RemoteDeviceProof.code(p.desktopId, publicKey, clientNonce, given, p.id, p.desktopNonce);
            p.state = State.PENDING;
        }
        return status(p);
    }

    private synchronized Map<String, Object> pairStatus(String scope, Map<String, Object> params) {
        return status(pairing(scope, params));
    }

    private Pairing pairing(String scope, Map<String, Object> params) {
        dropExpiredPairings();
        Pairing p = params.get("pairingId") instanceof String id ? pairings.get(id) : null;
        if (p == null || !current(p, scope)) throw new RemoteAccessException(PAIRING_GONE);
        return p;
    }

    private static Map<String, Object> status(Pairing p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", p.state.name());
        out.put("expiresAt", p.expiresAt);
        return out;
    }

    private boolean current(Pairing p, String scope) {
        return p.accountScope.equals(scope) && p.desktopId.equals(desktopId.get());
    }

    private void dropExpiredPairings() {
        long now = clock.getAsLong();
        pairings.values().removeIf(p -> now >= p.expiresAt);
    }

    // ---------------------------------------------------------------- 小工具

    private byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(clock.getAsLong()), ZoneOffset.UTC);
    }

    private LocalDateTime oldestUse() {
        return utcNow().minusDays(UNUSED_DAYS);
    }

    private static Map<String, Object> ok(Map<String, Object> data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("data", data);
        return out;
    }
}
