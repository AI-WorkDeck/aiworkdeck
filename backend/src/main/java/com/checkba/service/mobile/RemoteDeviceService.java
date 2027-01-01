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
import java.util.ArrayList;
import java.util.Base64;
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
    /** 主人点一次「添加设备」，这么久之内接受新设备的申请。 */
    static final long ADDING_MS = 10 * 60_000;
    /**
     * 点一次「添加设备」最多接受几次申请。摘要在先只保证每次发起的核对码猜不准；云端可以反复发起，直到碰上一样的，
     * 所以次数必须封顶。碰上的机会还取决于手机一侧发起几次：发起 1 次约二十万分之一，10 分钟里 5 次用满最坏约两万分之一，
     * 都是按点一次「添加设备」算（算法见规格第 4 节）。
     */
    static final int STARTS_PER_ADDING = 5;
    static final long REQUEST_WINDOW_MS = 120_000;
    /** 编号比时间窗口多留一天：电脑的钟往回拨一点时，旧请求仍然认得出来。 */
    static final long NONCE_KEEP_MS = 24 * 3_600_000L;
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
    /** 这一轮「添加设备」到几点为止、已经用了几次申请。只在内存里：重启、开关、退出登录后都要重新点。 */
    private long addingUntil;
    private int starts;
    private long nextNonceCleanup;
    /** 关掉、退出、换账户一次加一：查账户时放开过锁，回来要认得出中间断过。 */
    private long closings;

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
        stopAdding();
        pairings.clear();
        // 保持唤醒跟着远程访问走：关掉、或换账户后重新打开，都回到「关」，要主人再选一次
        if (!on || !enabled()) settings.remove(KEEP_AWAKE);
        if (!on) {
            settings.remove(ENABLED_FOR);
            stopRemoteTurns();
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

    /**
     * 退出登录（含切换站点时的退出）：关掉远程访问，清掉允许过的全部设备，重新登录后要重新打开、重新允许。
     * 断网、登录临时失效不是退出，不走这里。已用过的请求编号留着。不要在持有 AccountService 的锁时调用。
     */
    public synchronized void signedOut() {
        stopAdding();
        pairings.clear();
        settings.remove(ENABLED_FOR);
        devices.deleteAllInBatch();
        stopRemoteTurns();
    }

    /** 入口已经关上、锁还拿着：停下来之后不会再有新的。停不掉也不能挡住退出登录的其余清理。 */
    private void stopRemoteTurns() {
        closings++;
        if (workbench == null) return;
        try {
            workbench.stopRemoteTurns();
        } catch (RuntimeException e) {
            log.warn("远程访问：停止回答失败 type={}", e.getClass().getSimpleName());
        }
    }

    /** 刚连上账户：没退出就直接换了人的，清掉上一个账户的；还是同一个人的不动。账户编号还没取到时，名单和开关先留着，只停下手机发起的回答。 */
    public synchronized void accountConnected() {
        String scope = account.billingAccountOrNull();
        String enabledFor = settings.get(ENABLED_FOR, "");
        boolean on = enabledFor != null && !enabledFor.isEmpty();
        if (scope == null) {
            if (on) stopRemoteTurns();
            return;
        }
        devices.deleteOfOtherAccounts(scope);
        if (!on || enabledFor.equals(scope)) return;
        stopAdding();
        pairings.clear();
        settings.remove(ENABLED_FOR);
        stopRemoteTurns();
    }

    /** 主人点了「添加设备」：重新开始一轮。随时可以再点，别人把次数用光也挡不住本人。 */
    public synchronized void startAdding() {
        if (enabledScope() == null) throw new RemoteAccessException(REMOTE_OFF);
        stopAdding();
        addingUntil = clock.getAsLong() + ADDING_MS;
    }

    /** 结束这一轮。刚允许的那台留着，它还要来问结果。 */
    private void stopAdding() {
        addingUntil = 0;
        starts = 0;
        pairings.values().removeIf(p -> p.state != State.ALLOWED);
    }

    private boolean adding() {
        return clock.getAsLong() < addingUntil;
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
        out.put("addingUntil", scope != null && adding() ? addingUntil : null);
        out.put("addingUsedUp", scope != null && starts >= STARTS_PER_ADDING);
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
        if (allow) stopAdding();
        log.info("远程访问：新设备{}", allow ? "已允许" : "已拒绝");
    }

    /** 返回之后就不会再有它的动作：正在执行的等它做完，后面的进不来（同一把锁，见 {@link #handle}）。 */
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

    /** 刚收到、没有耽搁过的请求。 */
    Map<String, Object> handle(String action, Map<String, Object> params) {
        return handle(action, params, RelayDeadline.startingNow());
    }

    /**
     * 所有 {@code WB_*} 动作的唯一入口，返回回传云端的 body。不抛异常。过期的不执行，等锁花掉的时间也算在内。
     * 核对和执行都拿着这把锁，和撤销、开关、退出登录同一把：撤销一返回，就不会再有核对过、还没执行的请求。
     * 所以执行里只做很快的事，不联网；要等 AI 回答的动作只在这里发起，不要在这里等。
     * 发消息要先联网查同意和余额，那一段放开锁，拿回来以后设备、开关、对话重新核对。
     */
    Map<String, Object> handle(String action, Map<String, Object> params, RelayDeadline deadline) {
        try {
            String body = params.get("body") instanceof String s ? s : null;
            RemoteChatTurns.Turn turn;
            String scope;
            String deviceKeyId;
            long before;
            synchronized (this) {
                deadline.check();
                scope = enabledScope();
                if (!available) throw new RemoteAccessException(REMOTE_DISABLED);
                if (scope == null) throw new RemoteAccessException(REMOTE_OFF);
                switch (action) {
                    case "WB_PAIR_START": return ok(pairStart(scope, params, deadline));
                    case "WB_PAIR_REVEAL": return ok(pairReveal(scope, params, deadline));
                    case "WB_PAIR_STATUS": return ok(pairStatus(scope, params));
                    default:
                }
                deviceKeyId = authenticate(scope, action, params).getId();
                if (workbench == null || !DesktopWorkbenchRelayService.TURNS.contains(action)) {
                    return ok(execute(action, body, null, deadline));
                }
                deadline.check();
                turn = workbench.prepare(action, body);
                if (turn.resent()) return ok(execute(action, body, turn, deadline));
                before = closings;
            }
            workbench.checkAccount(turn);
            synchronized (this) {
                if (before != closings || !scope.equals(enabledScope())) throw new RemoteAccessException(REMOTE_OFF);
                allowed(deviceKeyId, scope);
                return ok(execute(action, body, turn, deadline));
            }
        } catch (MobileAssistantRelayException e) {
            log.info("远程访问：拒绝 kind={}", e.getKind());
            return DesktopAssistantRelayService.refused(e);
        } catch (RuntimeException e) {
            log.warn("远程访问：处理失败 type={}", e.getClass().getSimpleName());
            return DesktopAssistantRelayService.refused(new RemoteAccessException(REQUEST_INVALID));
        }
    }

    private DesktopWorkbenchRelayService workbench;

    @Autowired(required = false)
    void setWorkbench(DesktopWorkbenchRelayService workbench) {
        this.workbench = workbench;
    }

    /**
     * 已核对过的请求，拿着锁调用。新的工作台动作加在这里，不要绕开 {@link #authenticate}；会改东西的，写之前再 check 一次有效期。
     * turn 只有发消息、回答提问才有。
     */
    private Map<String, Object> execute(String action, String body, RemoteChatTurns.Turn turn, RelayDeadline deadline) {
        deadline.check(); // 核对身份可能等过数据库
        if ("WB_HELLO".equals(action)) return Map.of("allowed", true, "keepAwake", keepAwake());
        if (turn != null) return workbench.start(turn, body, deadline);
        if (workbench != null && DesktopWorkbenchRelayService.ACTIONS.contains(action)) return workbench.handle(action, body);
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
        RemoteDevice device = allowed(keyId, scope);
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

    private RemoteDevice allowed(String keyId, String scope) {
        return devices.findByIdAndAccountScopeAndDesktopId(keyId, scope, desktopId.get())
                .filter(d -> !d.getLastUsedAt().isBefore(oldestUse()))
                .orElseThrow(() -> new RemoteAccessException(DEVICE_NOT_ALLOWED));
    }

    private void rememberNonce(String id, long ts) {
        try {
            jdbc.update("insert into remote_device_nonce (id, expires_at) values (?, ?)", id, ts + REQUEST_WINDOW_MS + NONCE_KEEP_MS);
        } catch (DuplicateKeyException e) {
            throw new RemoteAccessException(REQUEST_REPEATED);
        }
        long now = clock.getAsLong();
        if (now < nextNonceCleanup) return;
        nextNonceCleanup = now + 3_600_000;
        jdbc.update("delete from remote_device_nonce where expires_at < ?", now);
    }

    // ---------------------------------------------------------------- 新设备核对：先摘要，再换随机数，最后公开原值

    private Map<String, Object> pairStart(String scope, Map<String, Object> params, RelayDeadline deadline) {
        deadline.check();
        byte[] commitment = RemoteDeviceProof.decodeCanonicalBase64(params.get("commitment"), 32);
        if (commitment == null) throw new RemoteAccessException(REQUEST_INVALID);
        dropExpiredPairings();
        if (!adding()) throw new RemoteAccessException(ADDING_CLOSED);
        if (starts >= STARTS_PER_ADDING) throw new RemoteAccessException(PAIRING_LIMIT);
        starts++;
        Pairing p = new Pairing(HexFormat.of().formatHex(randomBytes(16)), scope, desktopId.get(), commitment,
                randomBytes(RemoteDeviceProof.PAIRING_NONCE_BYTES), addingUntil);
        pairings.put(p.id, p);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pairingId", p.id);
        out.put("desktopNonce", Base64.getEncoder().encodeToString(p.desktopNonce));
        out.put("expiresAt", p.expiresAt);
        return out;
    }

    /** 公开的原值要对得上先前的摘要；对不上就作废，不能换一组再试。核对码只在本机显示，不回传。 */
    private Map<String, Object> pairReveal(String scope, Map<String, Object> params, RelayDeadline deadline) {
        deadline.check();
        Pairing p = pairing(scope, params);
        byte[] publicKey = RemoteDeviceProof.decodeCanonicalBase64(params.get("publicKey"), RemoteDeviceProof.KEY_BYTES);
        byte[] clientNonce = RemoteDeviceProof.decodeCanonicalBase64(params.get("clientNonce"), RemoteDeviceProof.PAIRING_NONCE_BYTES);
        byte[] sig = RemoteDeviceProof.decodeCanonicalBase64(params.get("sig"), RemoteDeviceProof.SIGNATURE_BYTES);
        boolean valid = publicKey != null && clientNonce != null && sig != null
                && params.get("name") instanceof String name && name.length() <= RemoteDeviceProof.MAX_NAME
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

    private Map<String, Object> pairStatus(String scope, Map<String, Object> params) {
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
