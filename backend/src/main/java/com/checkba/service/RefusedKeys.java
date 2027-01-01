// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 官网明确答过「无效」的账户 Key：同一来源再拿同一份来，不必再问官网，也不必再计一次失败。
 *
 * <p>只记摘要：HMAC-SHA256，密钥在进程启动时随机生成、只在内存里，来源也算进去，
 * 所以换一个来源拿同一份来就是另一条，照常核对、照常计数。记满期限就忘，重复来试不延长。
 * 条数按来源和总数各有上限，满了就不记，由调用方照原来的办法计数。
 *
 * <p>同一来源、同一份同时到的请求排队：第一个去问，其余等它的结果。等的人数按来源合计有上限，
 * 换着不同的 Key 来也占不了更多线程。
 *
 * <p>每个进程各记各的，重启即忘；别的进程没见过的 Key 照常核对、照常计数。
 */
final class RefusedKeys {

    static final int MAX_PER_SOURCE = 10;
    static final int MAX_TOTAL = 10_000;
    private static final Duration MAX_WAIT = Duration.ofSeconds(12);
    static final int MAX_WAITING = 50;

    private final long keepMillis;
    private final LongSupplier nowMillis;
    private final SecretKeySpec secret;
    /** 来源 → 摘要 → 官网答「无效」的时刻。 */
    private final Map<String, Map<String, Long>> refused = new HashMap<>();
    private int total;
    private long lastPurgeAt = Long.MIN_VALUE;
    /** 正在问官网的摘要。 */
    private final Set<String> asking = new HashSet<>();
    /** 来源 → 等结果的人数，这个来源的每一份 Key 合在一起算。和 {@link #asking} 分开记：换下一个去问时，其余的人还在等。 */
    private final Map<String, Integer> waiting = new HashMap<>();

    RefusedKeys(Duration keep, LongSupplier nowMillis) {
        this.keepMillis = keep.toMillis();
        this.nowMillis = nowMillis;
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        this.secret = new SecretKeySpec(random, "HmacSHA256");
    }

    /** 算不出来时返回 null，调用方按没有这份记录处理。 */
    String digest(String source, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            mac.update(source.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return HexFormat.of().formatHex(mac.doFinal(key.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    enum Turn { ASK, REFUSED, BUSY }

    /** ASK：轮到这一次去问官网，问完必须调 {@link #done}；REFUSED：已经答过无效；BUSY：等不到前一次的结果。 */
    synchronized Turn begin(String source, String digest) {
        long deadline = System.nanoTime() + MAX_WAIT.toNanos();
        while (true) {
            if (isRefused(source, digest)) return Turn.REFUSED;
            if (asking.add(digest)) return Turn.ASK;
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (left <= 0 || waiting(source) >= MAX_WAITING) return Turn.BUSY;
            waiting.merge(source, 1, Integer::sum);
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Turn.BUSY;
            } finally {
                waiting.computeIfPresent(source, (k, n) -> n == 1 ? null : n - 1);
            }
        }
    }

    synchronized void done(String digest) {
        asking.remove(digest);
        notifyAll();
    }

    /** @return 记下了没有；没记下（满了）时调用方照原来的办法计数 */
    synchronized boolean remember(String source, String digest) {
        long now = nowMillis.getAsLong();
        forgetExpired(source, now);
        if (total >= MAX_TOTAL) purge(now);
        Map<String, Long> mine = refused.get(source);
        if (total >= MAX_TOTAL || mine != null && mine.size() >= MAX_PER_SOURCE) return false;
        if (refused.computeIfAbsent(source, k -> new HashMap<>()).put(digest, now) == null) total++;
        return true;
    }

    /** 这个来源期限内被答过无效的各份摘要，最多 {@value #MAX_PER_SOURCE} 份。 */
    synchronized Set<String> recent(String source) {
        forgetExpired(source, nowMillis.getAsLong());
        Map<String, Long> mine = refused.get(source);
        return mine == null ? Set.of() : Set.copyOf(mine.keySet());
    }

    /** 到期的全部清掉，不等同一来源再来。 */
    synchronized void forgetExpired() {
        long now = nowMillis.getAsLong();
        refused.values().removeIf(mine -> withoutExpired(mine, now) == null);
    }

    private boolean isRefused(String source, String digest) {
        forgetExpired(source, nowMillis.getAsLong());
        Map<String, Long> mine = refused.get(source);
        return mine != null && mine.containsKey(digest);
    }

    private void forgetExpired(String source, long now) {
        refused.computeIfPresent(source, (k, mine) -> withoutExpired(mine, now));
    }

    private void purge(long now) {
        if (lastPurgeAt != Long.MIN_VALUE && now - lastPurgeAt < 1_000) return;
        lastPurgeAt = now;
        forgetExpired();
    }

    private Map<String, Long> withoutExpired(Map<String, Long> mine, long now) {
        int before = mine.size();
        mine.values().removeIf(at -> now - at >= keepMillis);
        total -= before - mine.size();
        return mine.isEmpty() ? null : mine;
    }

    synchronized int waiting(String source) {
        return waiting.getOrDefault(source, 0);
    }

    /** 测试用。 */
    synchronized int size() {
        return total;
    }
}
