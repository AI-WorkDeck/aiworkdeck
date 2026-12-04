// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 一个 vault 在本机的同步状态，存在数据目录（{@code <user.home>/.aiworkdeck/vault-sync/<vault>/}），
 * 不放进 vault 文件夹本身——Obsidian 与网盘看不到它。
 *
 * <ul>
 *   <li>{@code files}：本地路径 → 上次同步时的文件记录（服务器 fileId、修订号、内容哈希、服务器上的路径）。
 *       本地路径 ≠ serverPath 表示本地改名还没推上去。</li>
 *   <li>{@code idempotency}：每个待发写操作的签名 → Idempotency-Key。发出前先落盘，重试（包括重启后）复用同一个键。</li>
 *   <li>{@code retry}：拉取时下载/写入失败的远端修订（fileId → 修订、次数、下次重试时间），按退避重试，不挡整轮。</li>
 *   <li>{@code bases/<hash>}：已同步的 Markdown 正文，作三方合并的公共祖先。是团队笔记的明文副本：
 *       退出登录、换账户时删掉（{@link #clearBases}）。</li>
 * </ul>
 */
public final class VaultSyncState {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Entry(String fileId, long revId, String hash, String kind, long size, long mtime, String serverPath) {
        Entry withStat(long newSize, long newMtime) {
            return new Entry(fileId, revId, hash, kind, newSize, newMtime, serverPath);
        }
    }

    /** 一个拉取失败、等待重试的远端修订。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Retry(VaultSyncApi.Rev rev, int attempts, long nextAt) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Data {
        public String vaultId;
        public String root;
        public String account;
        public long cursor;
        public boolean initialized;
        public boolean paused;
        public Map<String, Entry> files = new LinkedHashMap<>();
        public Map<String, String> idempotency = new LinkedHashMap<>();
        public Map<String, Retry> retry = new LinkedHashMap<>();
    }

    private final Path dir;
    private Data data;

    private VaultSyncState(Path dir, Data data) {
        this.dir = dir;
        this.data = data;
    }

    /**
     * 读出（或新建）状态。vault 位置或账户变了就从头来过：旧记录对新的文件夹/身份没有意义，
     * 首次同步会把两边对齐，且不丢任何一边的文件。
     */
    public static VaultSyncState load(Path dir, String vaultId, String root, String account) throws IOException {
        Files.createDirectories(dir.resolve("bases"));
        Path file = dir.resolve("state.json");
        Data d = null;
        if (Files.isRegularFile(file)) {
            try {
                d = MAPPER.readValue(file.toFile(), Data.class);
            } catch (IOException e) {
                d = null; // 损坏的状态文件：按首次同步处理，不丢文件
            }
        }
        if (d == null || !vaultId.equals(d.vaultId) || !root.equals(d.root) || !String.valueOf(account).equals(d.account)) {
            boolean paused = d != null && d.paused;
            d = new Data();
            d.vaultId = vaultId;
            d.root = root;
            d.account = String.valueOf(account);
            d.paused = paused;
            // 旧记录作废（换了账户、位置或 vault）：上一个身份留下的明文合并基底一并删掉
            clearBases(dir);
        }
        if (d.retry == null) d.retry = new LinkedHashMap<>();
        d.retry.values().removeIf(r -> r == null || r.rev() == null || r.rev().fileId() == null);
        // 防御：缺字段的记录（旧版本/损坏）丢掉——下一轮按「本地有、记录无」重新认领，不丢文件
        d.files.values().removeIf(e -> e == null || e.fileId() == null || e.hash() == null || e.serverPath() == null);
        return new VaultSyncState(dir, d);
    }

    public Data data() {
        return data;
    }

    public Map<String, Entry> files() {
        return data.files;
    }

    public Entry byFileId(String fileId) {
        for (Entry e : data.files.values()) if (e.fileId().equals(fileId)) return e;
        return null;
    }

    public String pathOf(String fileId) {
        for (Map.Entry<String, Entry> e : data.files.entrySet()) if (e.getValue().fileId().equals(fileId)) return e.getKey();
        return null;
    }

    /** 同一个逻辑写操作的幂等键：首次生成后落盘，成功后由 {@link #clearKey} 清掉。 */
    public String idempotencyKey(String signature) throws IOException {
        String k = data.idempotency.get(signature);
        if (k == null) {
            k = "awd-" + UUID.randomUUID();
            data.idempotency.put(signature, k);
            save();
        }
        return k;
    }

    public void clearKey(String signature) {
        data.idempotency.remove(signature);
    }

    public String base(String hash) {
        if (hash == null) return null;
        Path p = dir.resolve("bases").resolve(hash);
        try {
            return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }

    public void putBase(String hash, String text) throws IOException {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) return;
        Path p = dir.resolve("bases").resolve(hash);
        if (!Files.exists(p)) Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    public void save() throws IOException {
        Path tmp = dir.resolve("state.json.tmp");
        MAPPER.writeValue(tmp.toFile(), data);
        Files.move(tmp, dir.resolve("state.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** 删掉 dir（一个 vault 的同步目录）里的全部合并基底。vault 文件夹本身不动。 */
    public static void clearBases(Path dir) {
        try (var s = Files.list(dir.resolve("bases"))) {
            s.forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
            // 没有 bases 目录：无事可做
        }
    }

    /** 删掉不再被任何记录引用的合并基底。 */
    public void pruneBases() {
        Set<String> live = new HashSet<>();
        data.files.values().forEach(e -> live.add(e.hash()));
        try (var s = Files.list(dir.resolve("bases"))) {
            s.filter(p -> !live.contains(p.getFileName().toString())).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
            // 清理失败无害
        }
    }
}
