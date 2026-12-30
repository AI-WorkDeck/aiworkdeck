// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.service.LangText;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 手机端「待你决定」交办回报实时中转的内存登记簿（dev-board#2509 Slice 3）。
 *
 * <p>严格内存暂存：不落库、不落盘、不写正文日志；每条请求在完成、取消或超时（默认 30 秒）后
 * 立即从内存移除。按单用户上限（{@link #MAX_PENDING_PER_USER}）与全局上限
 * （{@link #MAX_PENDING_GLOBAL}）硬限流（超出回可重试的 {@code RELAY_BUSY}），并按 {@code (userId, deviceId)} 分桶索引，
 * 避免跨租户全表扫描与内存无界增长。
 */
@Service
@Slf4j
public class MobileAssignmentRelayStore {

    public static final long TTL_MS = 30_000;
    public static final int MAX_PENDING_PER_USER = 4;
    public static final int MAX_PENDING_GLOBAL = 2048;
    static final int MAX_KNOWN_DEVICES = 10_000;
    /** 会取件的版本每 60 秒来一次；连着门铃超过这么久还没来过的，是不会取件的旧版本（0.95 / 0.96）。 */
    static final long SILENT_AFTER_MS = 90_000;
    /** 桌面取件时报的「认识助理动作」「打开了远程访问」：on / off（本机关了开关）；旧版本不报。 */
    static final String ON = "on";
    static final String OFF = "off";
    private static final Set<String> STOPS = Set.of("CHAT_STOP", "WB_STOP");

    public enum Outcome { OK, STALE, FORBIDDEN }

    /** collected：电脑已经取走这条请求。撤回或答完之后不再变化。 */
    public record Pending(String id, CompletableFuture<Map<String, Object>> future, BooleanSupplier collected) {
    }

    /** 等电脑来取 → 已取走，或在取走之前撤回；两者只会成一个。 */
    private enum State { WAITING, SENT, WITHDRAWN }

    private static final class Request {
        final String id;
        final Long userId;
        final String deviceId;
        final String action;
        final Map<String, Object> params;
        final long createdAt;
        final long seq;
        final CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        final AtomicReference<State> state = new AtomicReference<>(State.WAITING);

        Request(String id, Long userId, String deviceId, String action, Map<String, Object> params,
                long createdAt, long seq) {
            this.id = id;
            this.userId = userId;
            this.deviceId = deviceId;
            this.action = action;
            this.params = params == null ? Map.of() : Map.copyOf(params);
            this.createdAt = createdAt;
            this.seq = seq;
        }

        /** remainingMs：手机还等多久（dev-board#1918）。发时长不发时刻，两边的钟不必一致；旧版本桌面不认识，会忽略。 */
        Map<String, Object> toWire(long now) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("action", action);
            m.put("params", params);
            m.put("remainingMs", Math.max(0, Math.min(TTL_MS, TTL_MS - (now - createdAt))));
            return m;
        }
    }

    private final LongSupplier clock;
    private final int maxPendingPerUser;
    private final int maxPendingGlobal;
    private final Object indexLock = new Object();
    private final Map<String, Request> requests = new ConcurrentHashMap<>();
    private final Map<Long, Set<String>> byUser = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> byUserDevice = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    /** 来取过件的设备 → 它报的助理能力（没报为空串）；超出上限淘汰最久没来的。 */
    private final Map<String, String> polledDevices = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_KNOWN_DEVICES;
        }
    });

    public MobileAssignmentRelayStore() {
        this(System::currentTimeMillis, MAX_PENDING_PER_USER, MAX_PENDING_GLOBAL);
    }

    MobileAssignmentRelayStore(LongSupplier clock) {
        this(clock, MAX_PENDING_PER_USER, MAX_PENDING_GLOBAL);
    }

    MobileAssignmentRelayStore(LongSupplier clock, int maxPendingPerUser, int maxPendingGlobal) {
        this.clock = clock;
        this.maxPendingPerUser = Math.max(1, maxPendingPerUser);
        this.maxPendingGlobal = Math.max(1, maxPendingGlobal);
    }

    public Pending submit(Long userId, String deviceId, String action, Map<String, Object> params) {
        if (userId == null || deviceId == null || deviceId.isBlank()) {
            throw new IllegalArgumentException(LangText.of("请求参数无效", "Invalid request"));
        }
        Request r;
        synchronized (indexLock) {
            if (requests.size() >= maxPendingGlobal || waitingLocked(userId, action) >= maxPendingPerUser) {
                sweepLocked();
            }
            if (waitingLocked(userId, action) >= maxPendingPerUser) {
                throw MobileAssistantRelayException.relayBusy();
            }
            if (requests.size() >= maxPendingGlobal) {
                throw MobileAssistantRelayException.relayBusy();
            }
            r = new Request(UUID.randomUUID().toString(), userId, deviceId, action, params,
                    clock.getAsLong(), seq.incrementAndGet());
            requests.put(r.id, r);
            byUser.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(r.id);
            byUserDevice.computeIfAbsent(deviceKey(userId, deviceId), k -> ConcurrentHashMap.newKeySet()).add(r.id);
        }
        log.debug("交办手机中转请求登记：id={}, action={}", r.id, action);
        return new Pending(r.id, r.future, () -> r.state.get() == State.SENT);
    }

    /** 这个用户同类的等待数。「停止」单独计数：别的请求占满名额时，也要停得下正在花钱的回答。 */
    private long waitingLocked(Long userId, String action) {
        boolean stop = STOPS.contains(action);
        return byUser.getOrDefault(userId, Set.of()).stream().map(requests::get)
                .filter(r -> r != null && STOPS.contains(r.action) == stop).count();
    }

    public List<Map<String, Object>> take(Long userId, String deviceId) {
        return take(userId, deviceId, null);
    }

    public List<Map<String, Object>> take(Long userId, String deviceId, String assistants) {
        return take(userId, deviceId, assistants, null);
    }

    /**
     * 仅扫描该 (userId, deviceId) 桶内的待取请求，避免跨租户 O(N) 扫描。
     *
     * @param assistants 桌面报的助理能力（{@link #ON} / {@link #OFF}；旧版本为 null）。
     *                   不是 on 的，助理动作不发给它、当场回绝，手机不用等满超时。
     * @param workbench  桌面报的远程访问（同上，dev-board#1918），管 {@code WB_*} 动作。
     */
    public List<Map<String, Object>> take(Long userId, String deviceId, String assistants, String workbench) {
        if (userId == null || deviceId == null) return List.of();
        polledDevices.put(deviceKey(userId, deviceId), assistants == null ? "" : assistants);
        Set<String> bucket = byUserDevice.get(deviceKey(userId, deviceId));
        if (bucket == null || bucket.isEmpty()) return List.of();
        List<Request> mine = new ArrayList<>();
        for (String id : bucket) {
            Request r = requests.get(id);
            if (r != null && userId.equals(r.userId) && deviceId.equals(r.deviceId)
                    && !expired(r) && r.state.get() == State.WAITING) {
                mine.add(r);
            }
        }
        mine.sort(Comparator.comparingLong(r -> r.seq));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Request r : mine) {
            if (DesktopAssistantRelayService.ACTIONS.contains(r.action) && !ON.equals(assistants)) {
                complete(userId, deviceId, r.id, Map.of("ok", false, "code", OFF.equals(assistants)
                        ? MobileAssistantRelayException.ASSISTANTS_DISABLED : MobileAssistantRelayException.UNKNOWN_ACTION));
                continue;
            }
            if (workbench(r.action) && !ON.equals(workbench)) {
                complete(userId, deviceId, r.id, Map.of("ok", false, "code", OFF.equals(workbench)
                        ? RemoteAccessException.REMOTE_OFF : MobileAssistantRelayException.UNKNOWN_ACTION));
                continue;
            }
            if (r.state.compareAndSet(State.WAITING, State.SENT)) {
                out.add(r.toWire(clock.getAsLong()));
            }
        }
        return out;
    }

    /** 旧版本桌面回传时不报设备（见 {@link #owner}）。 */
    public Outcome complete(Long userId, String id, Map<String, Object> result) {
        return complete(userId, null, id, result);
    }

    /** 这个人、这台设备能不能回这条请求；云端读正文之前先问这个。 */
    public Outcome owner(Long userId, String deviceId, String id) {
        Request r = id == null ? null : requests.get(id);
        if (r == null) return Outcome.STALE;
        // 请求派给哪台就只收哪台的结果。0.97 及更早的桌面回传不带设备：只会处理收件箱动作，照收
        boolean sameDevice = deviceId == null || deviceId.isBlank()
                ? !DesktopAssistantRelayService.ACTIONS.contains(r.action) && !workbench(r.action) : deviceId.equals(r.deviceId);
        return userId != null && userId.equals(r.userId) && sameDevice ? Outcome.OK : Outcome.FORBIDDEN;
    }

    public Outcome complete(Long userId, String deviceId, String id, Map<String, Object> result) {
        Request removed;
        synchronized (indexLock) {
            Outcome owner = owner(userId, deviceId, id);
            if (owner != Outcome.OK) return owner;
            removed = removeLocked(requests.get(id));
        }
        if (removed == null) return Outcome.STALE;
        if (expired(removed)) {
            removed.future.complete(timeout());
            return Outcome.STALE;
        }
        removed.future.complete(result != null ? result : Map.of("ok", false, "error",
                LangText.of("桌面端没有返回结果，请稍后重试。", "Desktop returned no response. Please try again.")));
        return Outcome.OK;
    }

    /**
     * 超时或调用方中断时立即摘除待处理请求（0 秒残留），防止已超时的写操作（如 DECIDE）
     * 被桌面端滞后取走执行。若请求已被完成或移除，本方法幂等返回 false。
     */
    public boolean cancel(String id) {
        if (id == null) return false;
        Request removed;
        synchronized (indexLock) {
            Request r = requests.get(id);
            if (r == null) return false;
            removed = removeLocked(r);
        }
        if (removed == null) return false;
        removed.state.compareAndSet(State.WAITING, State.WITHDRAWN); // take 可能正拿着它：谁先改谁算
        removed.future.complete(timeout());
        log.debug("交办手机中转请求已取消摘除：id={}", id);
        return true;
    }

    /** 电脑还没取走就撤回，并立即以离线作答；已经取走的不动（继续等它的答复），返回 false。 */
    boolean withdrawAsOffline(String id) {
        Request r = id == null ? null : requests.get(id);
        if (r == null || !r.state.compareAndSet(State.WAITING, State.WITHDRAWN)) return false;
        synchronized (indexLock) {
            removeLocked(r);
        }
        return r.future.complete(Map.of("ok", false, "offline", true));
    }

    @Scheduled(fixedDelay = 10_000)
    public void sweep() {
        List<Request> expiredList;
        synchronized (indexLock) {
            expiredList = sweepLocked();
        }
        for (Request r : expiredList) {
            r.future.complete(timeout());
        }
        if (!expiredList.isEmpty()) {
            log.debug("交办手机中转请求超时清理 {} 条", expiredList.size());
        }
    }

    private List<Request> sweepLocked() {
        List<Request> expiredList = new ArrayList<>();
        for (Request r : new ArrayList<>(requests.values())) {
            if (expired(r)) {
                Request removed = removeLocked(r);
                if (removed != null) expiredList.add(removed);
            }
        }
        return expiredList;
    }

    private Request removeLocked(Request r) {
        if (!requests.remove(r.id, r)) return null;
        Set<String> userIds = byUser.get(r.userId);
        if (userIds != null) {
            userIds.remove(r.id);
            if (userIds.isEmpty()) byUser.remove(r.userId, userIds);
        }
        String dKey = deviceKey(r.userId, r.deviceId);
        Set<String> deviceIds = byUserDevice.get(dKey);
        if (deviceIds != null) {
            deviceIds.remove(r.id);
            if (deviceIds.isEmpty()) byUserDevice.remove(dKey, deviceIds);
        }
        return r;
    }

    int activeCount() {
        return requests.size();
    }

    int activeCountForUser(Long userId) {
        Set<String> set = userId == null ? null : byUser.get(userId);
        return set == null ? 0 : set.size();
    }

    /** 这台设备上的版本认识助理（开没开开关都算）。 */
    boolean knowsAssistants(Long userId, String deviceId) {
        String reported = polledDevices.get(deviceKey(userId, deviceId));
        return reported != null && !reported.isEmpty();
    }

    /**
     * 挑设备用，小的先：0 = 报了助理能力；1 = 刚连上、还没来取过件，不知道；2 = 版本太旧或关了开关（会来取件，手机立刻得到答复）；
     * 3 = 连了很久（{@link #SILENT_AFTER_MS}）从没来取过件，问它只会等到超时。
     */
    int assistantsRank(Long userId, String deviceId, long onlineMs) {
        String reported = polledDevices.get(deviceKey(userId, deviceId));
        if (reported == null) return onlineMs > SILENT_AFTER_MS ? 3 : 1;
        return ON.equals(reported) ? 0 : 2;
    }

    private static boolean workbench(String action) {
        return action != null && action.startsWith(RemoteDeviceService.ACTION_PREFIX);
    }

    private static String deviceKey(Long userId, String deviceId) {
        return userId + "|" + deviceId;
    }

    private boolean expired(Request r) {
        return clock.getAsLong() - r.createdAt > TTL_MS;
    }

    private static Map<String, Object> timeout() {
        return Map.of("ok", false, "timeout", true, "error",
                LangText.branded("桌面端暂时没有回应，请确认电脑上的 [[brand]] 在线后重试。",
                        "Your desktop app did not respond in time. Check that [[brand]] is open and try again."));
    }
}
