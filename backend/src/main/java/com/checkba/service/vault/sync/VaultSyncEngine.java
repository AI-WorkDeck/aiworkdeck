// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.checkba.service.ai.context.FileContentExtractorService;
import com.checkba.service.vault.VaultPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 一个 vault 的一轮同步：先拉（按游标取变更，套用到本地，本地也改过就三方合并或留冲突副本），
 * 再推（磁盘与上次同步记录逐个比对，得出改名 / 更新 / 新建 / 删除，每个写操作带 baseRevision 与幂等键）。
 *
 * <p>不丢数据的底线：任何一边的内容都不会被静默覆盖——合并不了的本地版本另存为
 * 「名字 (conflict copy 日期 时分).扩展名」并作为新文件推上去；服务器删了而本地改过的文件保留并重新上传；
 * 本地删除一律移进 vault 的 {@code .trash/}。
 *
 * <p>离线时（{@link VaultSyncApi.OfflineException}）本轮停下，本地改动就是磁盘与记录之差，下一轮自然补推。
 * 单个文件拉不下来（服务器拒绝、本地写不进、只有它的请求失败）不挡整轮：记进 {@code retry} 按退避重试，
 * 报为 problems 里的 {@code download_failed}，其余文件照常拉、本地改动照常推。
 * 非线程安全：由 {@link VaultSyncService} 串行调用。
 */
public final class VaultSyncEngine {

    static final long MAX_TEXT_BYTES = 2L * 1024 * 1024;
    static final long MAX_BINARY_BYTES = 50L * 1024 * 1024;
    static final int PAGE = 500;
    /** 拉取失败的文件第 n 次重试前等 RETRY_BASE·2^(n-1)，最多 RETRY_MAX。 */
    static final long RETRY_BASE_MILLIS = 30_000;
    static final long RETRY_MAX_MILLIS = 30 * 60_000;
    private static final Pattern BAD_CHARS = Pattern.compile("[\\\\:*?\"<>|#^\\[\\]\\p{Cntrl}]");
    private static final Pattern DEVICE = Pattern.compile("(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$");
    private static final DateTimeFormatter COPY_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm");

    /** 推不上去的文件与原因（folder_locked / file_too_large / invalid_name / quota_exceeded / …）。 */
    public record Problem(String path, String reason) {}

    public record Report(int pulled, int pushed, List<String> conflictCopies, List<Problem> problems, boolean offline) {}

    private final VaultSyncApi api;
    private final String vaultId;
    private final Path root;
    private final VaultSyncState state;
    private final Clock clock;
    private final java.util.function.BooleanSupplier selected;
    private volatile boolean admin;
    private volatile List<VaultSyncApi.Lock> locks = List.of();

    private int pulled;
    private int pushed;
    private final List<String> conflicts = new ArrayList<>();
    private final Map<String, Problem> problems = new LinkedHashMap<>();
    /** 上一个文件的拉取刚因「离线」失败：再来一个就是真离线，本轮停下。 */
    private boolean lastApplyOffline;

    /** 同步途中知识库换了（离开团队、换位置）：这一轮到此为止。 */
    static final class Superseded extends RuntimeException {
        Superseded() {
            super("vault changed during sync", null, false, false);
        }
    }

    public VaultSyncEngine(VaultSyncApi api, String vaultId, Path rootReal, VaultSyncState state, boolean admin, Clock clock) {
        this(api, vaultId, rootReal, state, admin, clock, () -> true);
    }

    VaultSyncEngine(VaultSyncApi api, String vaultId, Path rootReal, VaultSyncState state, boolean admin, Clock clock,
                    java.util.function.BooleanSupplier selected) {
        this.selected = selected;
        this.api = api;
        this.vaultId = vaultId;
        this.root = rootReal;
        this.state = state;
        this.admin = admin;
        this.clock = clock;
    }

    public void setAdmin(boolean admin) {
        this.admin = admin;
    }

    public List<VaultSyncApi.Lock> locks() {
        return locks;
    }

    public VaultSyncState state() {
        return state;
    }

    boolean selected() {
        return selected.getAsBoolean();
    }

    /** 每个文件动手之前问一次。团队与文件夹在一个引擎里固定成对，所以一个文件做到一半可以做完。 */
    void requireSelected() {
        if (!selected()) throw new Superseded();
    }

    /** 路径是否在锁定文件夹里（锁对管理员不生效）。 */
    public boolean lockedForMe(String path) {
        return !admin && lockedFolder(path) != null;
    }

    public String lockedFolder(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        for (VaultSyncApi.Lock l : locks) {
            String f = l.folder().toLowerCase(Locale.ROOT);
            if (p.equals(f) || p.startsWith(f + "/")) return l.folder();
        }
        return null;
    }

    // ================================================================ 一轮

    public Report sync() throws IOException {
        requireSelected(); // 还没开始就换了：不写也不发
        pulled = 0;
        pushed = 0;
        conflicts.clear();
        problems.clear();
        lastApplyOffline = false;
        boolean offline = false;
        try {
            if (!state.data().initialized) initialSync();
            else detectLocalRenames(scan()); // 先认出本地改名，拉下来的修改才会落到新名字上
            pull();
            push();
        } catch (VaultSyncApi.OfflineException e) {
            offline = true;
        } finally {
            state.save();
        }
        if (!offline && pushed > 0) {
            try {
                pull(); // 把自己刚推的修订号与别人同时推的改动一并收回来
            } catch (VaultSyncApi.OfflineException e) {
                offline = true;
            } finally {
                state.save();
            }
        }
        if (!offline) state.pruneBases();
        return new Report(pulled, pushed, List.copyOf(conflicts), List.copyOf(problems.values()), offline);
    }

    /**
     * 首次同步：先按服务器的文件清单对齐。远端有、本地没有 → 下载；两边一样 → 认领；两边不一样 →
     * 本地那份改名为冲突副本保留，远端写到原路径。本地独有的文件留给 push 上传。两边都不丢。
     */
    void initialSync() throws IOException {
        String after = null;
        long cursor = -1;
        while (true) {
            requireSelected();
            VaultSyncApi.TreePage page = api.tree(vaultId, after, 1000);
            if (cursor < 0) cursor = page.cursor();
            for (VaultSyncApi.Rev r : page.files()) applyIsolated(r);
            if (!page.hasMore()) break;
            after = page.next();
        }
        state.data().cursor = cursor;
        state.data().initialized = true;
        state.save();
    }

    // ================================================================ 拉

    void pull() throws IOException {
        requireSelected();
        long since = state.data().cursor;
        Map<String, VaultSyncApi.Rev> latest = new LinkedHashMap<>();
        while (true) {
            VaultSyncApi.ChangePage page = api.changes(vaultId, since, PAGE);
            locks = page.locks() == null ? List.of() : page.locks();
            for (VaultSyncApi.Rev r : page.changes()) {
                latest.remove(r.fileId());
                latest.put(r.fileId(), r);
            }
            since = page.cursor();
            if (!page.hasMore()) break;
        }
        // 先补上回拉失败、已到重试时间的文件；同一文件又有了新修订的，由新修订代替
        long now = clock.millis();
        for (VaultSyncState.Retry t : new ArrayList<>(state.data().retry.values())) {
            if (latest.containsKey(t.rev().fileId())) continue;
            if (t.nextAt() <= now) applyIsolated(t.rev());
            else problems.put(t.rev().path(), new Problem(t.rev().path(), "download_failed"));
        }
        for (VaultSyncApi.Rev r : latest.values()) applyIsolated(r);
        state.data().cursor = since;
        state.save();
    }

    /**
     * 套用一个远端修订；失败只记这一个文件（retry + problems），不中断本轮。
     * 连着两个文件都「离线」才算真断网，照旧抛出让本轮停下。
     */
    private void applyIsolated(VaultSyncApi.Rev r) throws IOException {
        requireSelected();
        VaultSyncState.Retry prior = state.data().retry.remove(r.fileId());
        try {
            applyRemote(r);
            lastApplyOffline = false;
        } catch (VaultSyncApi.OfflineException ex) {
            if (lastApplyOffline) {
                if (prior != null) state.data().retry.put(r.fileId(), prior);
                throw ex;
            }
            lastApplyOffline = true;
            retryLater(r, prior);
        } catch (VaultSyncApi.ApiException | IOException ex) {
            lastApplyOffline = false;
            retryLater(r, prior);
        }
    }

    private void retryLater(VaultSyncApi.Rev r, VaultSyncState.Retry prior) {
        int attempts = prior == null ? 1 : prior.attempts() + 1;
        long delay = Math.min(RETRY_MAX_MILLIS, RETRY_BASE_MILLIS << Math.min(attempts - 1, 16));
        state.data().retry.put(r.fileId(), new VaultSyncState.Retry(r.withContent(null), attempts, clock.millis() + delay));
        problems.put(r.path(), new Problem(r.path(), "download_failed"));
    }

    void applyRemote(VaultSyncApi.Rev r) throws IOException {
        String localPath = state.pathOf(r.fileId());
        VaultSyncState.Entry e = localPath == null ? null : state.files().get(localPath);
        if (e != null && e.revId() >= r.id()) return; // 已经是这一版（多半是自己推的）

        if (r.deleted()) {
            if (e == null) return;
            if (exists(localPath) && unchanged(localPath, e)) {
                trash(localPath);
                pulled++;
            }
            // 本地改过：保留文件、丢掉记录，下一次 push 会把它作为新文件重新上传
            state.files().remove(localPath);
            return;
        }

        String target = r.path();
        if (e != null && !localPath.equals(e.serverPath())) target = localPath; // 本地改名待推：保留本地名字
        if (!safe(target)) {
            problems.put(target, new Problem(target, "invalid_path"));
            return;
        }
        if (e != null && !target.equals(localPath)) {
            // 对方改了名：本地文件跟着挪（只改大小写时，大小写不敏感的卷上 target 就是这份文件本身，不能当占位者挪开）
            if (exists(target) && !(exists(localPath) && Files.isSameFile(abs(target), abs(localPath)))) {
                String copy = moveAside(target);
                conflicts.add(copy);
            }
            if (exists(localPath)) move(localPath, target);
            state.files().remove(localPath);
            state.files().put(target, e);
        }

        if (!exists(target)) {
            download(r, target);
            pulled++;
            return;
        }
        if (e == null) {
            if (localHash(target).equals(r.hash())) {
                record(target, r, true);
                return;
            }
            String copy = moveAside(target);
            conflicts.add(copy);
            download(r, target);
            pulled++;
            return;
        }
        if (unchanged(target, e)) {
            if (r.hash().equals(e.hash())) record(target, r, true);
            else download(r, target);
            pulled++;
            return;
        }
        // 两边都改了
        if (localHash(target).equals(r.hash())) {
            record(target, r, true);
            return;
        }
        if (r.text() && isText(target)) {
            String theirs = remoteText(r);
            TextMerge.Result m = TextMerge.merge3(state.base(e.hash()), readText(target), theirs);
            if (!m.conflict()) {
                writeLocal(target, m.text().getBytes(StandardCharsets.UTF_8));
                state.putBase(r.hash(), theirs);
                record(target, r, false); // 以对方为基底，合并结果留给 push 推上去
                pulled++;
                return;
            }
        }
        String copy = moveAside(target);
        conflicts.add(copy);
        download(r, target);
        pulled++;
    }

    // ================================================================ 推

    /**
     * 本地不见了的已同步文件，若有同内容的新文件，就当作在 Finder / Obsidian 里改了名：
     * 记录换到新路径（serverPath 不变），push 时发 rename，历史得以延续。
     */
    void detectLocalRenames(Map<String, BasicFileAttributes> local) throws IOException {
        Map<String, VaultSyncState.Entry> files = state.files();
        Set<String> fresh = new LinkedHashSet<>();
        for (String p : local.keySet()) if (!files.containsKey(p)) fresh.add(p);
        if (fresh.isEmpty()) return;
        for (String m : new ArrayList<>(files.keySet())) {
            if (local.containsKey(m)) continue;
            VaultSyncState.Entry e = files.get(m);
            for (String f : fresh) {
                if (isText(f) != isText(m) || (e.size() >= 0 && local.get(f).size() != e.size())) continue;
                if (e.hash().equals(localHash(f))) {
                    files.remove(m);
                    files.put(f, e);
                    fresh.remove(f);
                    break;
                }
            }
        }
    }

    void push() throws IOException {
        Map<String, BasicFileAttributes> local = scan();
        Map<String, VaultSyncState.Entry> files = state.files();
        usedKeys.clear();

        // 1. 本地改名识别
        detectLocalRenames(local);
        List<String> missing = new ArrayList<>();
        for (String p : files.keySet()) if (!local.containsKey(p)) missing.add(p);

        // 2. 改名（本地路径 ≠ 服务器路径）
        for (String p : new ArrayList<>(files.keySet())) {
            requireSelected();
            VaultSyncState.Entry e = files.get(p);
            if (e == null || p.equals(e.serverPath()) || !local.containsKey(p)) continue;
            if (!pushable(p) || !pushable(e.serverPath())) continue;
            String sig = "rename:" + e.serverPath() + ":" + p + ":" + e.revId();
            try {
                VaultSyncApi.Rev head = api.rename(vaultId, e.serverPath(), p, e.revId(), key(sig));
                state.clearKey(sig);
                files.put(p, new VaultSyncState.Entry(head.fileId(), head.id(), head.hash(), head.kind(), e.size(), e.mtime(), head.path()));
                pushed++;
            } catch (VaultSyncApi.ApiException ex) {
                state.clearKey(sig);
                handleWriteError(p, ex);
            }
        }

        // 3. 更新与 4. 新建
        for (String p : local.keySet()) {
            requireSelected();
            VaultSyncState.Entry e = files.get(p);
            if (e != null && !p.equals(e.serverPath())) continue; // 改名没成功，下一轮再说
            if (e != null && unchanged(p, e)) continue;
            String hash = localHash(p);
            if (e != null && hash.equals(e.hash())) {
                files.put(p, e.withStat(local.get(p).size(), local.get(p).lastModifiedTime().toMillis()));
                continue;
            }
            if (!pushable(p)) continue;
            long size = local.get(p).size();
            if (size > (isText(p) ? MAX_TEXT_BYTES : MAX_BINARY_BYTES)) {
                problems.put(p, new Problem(p, "file_too_large"));
                continue;
            }
            putLocal(p, e == null ? 0 : e.revId(), hash, true);
        }

        // 5. 删除
        for (String m : missing) {
            requireSelected();
            VaultSyncState.Entry e = files.get(m);
            if (e == null) continue;
            if (lockedForMe(e.serverPath())) {
                // 锁定文件夹对成员只读：把删掉的文件取回来
                problems.put(m, new Problem(m, "folder_locked"));
                restore(m, e);
                continue;
            }
            String sig = "delete:" + e.serverPath() + ":" + e.revId();
            try {
                api.delete(vaultId, e.serverPath(), e.revId(), key(sig));
                state.clearKey(sig);
                files.remove(m);
                pushed++;
            } catch (VaultSyncApi.ApiException ex) {
                state.clearKey(sig);
                if (ex.status() == 409 && ex.current() != null) {
                    // 对方在我删之前改过：保留对方的新版本（不丢数据），本地删除作废
                    files.remove(m);
                    applyRemote(ex.current());
                } else if (ex.status() == 404) {
                    files.remove(m);
                } else {
                    handleWriteError(m, ex);
                }
            }
        }
        // 一轮推送完整跑完（没有离线中断）：没再用到的键对应的操作已不需要（比如回包丢失的写已被拉回认领）
        state.data().idempotency.keySet().retainAll(usedKeys);
    }

    /** 本轮用到的幂等键签名：一轮完整推送结束后，不再需要的旧键（操作已不必再发）一并清掉。 */
    private final Set<String> usedKeys = new LinkedHashSet<>();

    private String key(String sig) throws IOException {
        usedKeys.add(sig);
        return state.idempotencyKey(sig);
    }

    /** 推一个本地文件；revision_conflict 时合并后最多重试一次。 */
    private void putLocal(String p, long base, String hash, boolean retry) throws IOException {
        String sig = "put:" + p + ":" + base + ":" + hash;
        // 先取 stat 再读内容：上传期间 Obsidian 又存了一次时，记下的是旧 stat，下一轮能看出变化；
        // 上传后再取会把新 stat 配给旧哈希，这次修改就再也推不上去
        long sizeBefore = Files.size(abs(p));
        long mtimeBefore = mtime(p);
        try {
            VaultSyncApi.WriteResult w;
            String text = null;
            if (isText(p)) {
                text = readText(p);
                w = api.putFile(vaultId, p, text, base, key(sig));
            } else {
                w = api.putAttachment(vaultId, p, Files.readAllBytes(abs(p)), base, key(sig));
            }
            state.clearKey(sig);
            VaultSyncApi.Rev head = w.head();
            if (text != null) state.putBase(head.hash(), text);
            state.files().put(p, new VaultSyncState.Entry(head.fileId(), head.id(), head.hash(), head.kind(),
                    sizeBefore, mtimeBefore, head.path()));
            if (!w.unchanged()) pushed++;
        } catch (VaultSyncApi.ApiException ex) {
            state.clearKey(sig);
            if (ex.status() == 409 && "revision_conflict".equals(ex.code()) && ex.current() != null && retry) {
                resolvePushConflict(p, ex.current());
            } else if (ex.status() == 409 && "path_conflict".equals(ex.code())) {
                // 另一个文件只差大小写：本地这份换个名字，下一轮作为新文件上传
                conflicts.add(moveAside(p));
            } else {
                handleWriteError(p, ex);
            }
        }
    }

    private void resolvePushConflict(String p, VaultSyncApi.Rev current) throws IOException {
        VaultSyncState.Entry e = state.files().get(p);
        if (current.text() && isText(p)) {
            String theirs = current.content() != null ? current.content() : remoteText(current);
            String base = e == null ? "" : state.base(e.hash());
            TextMerge.Result m = TextMerge.merge3(base, readText(p), theirs);
            if (!m.conflict()) {
                writeLocal(p, m.text().getBytes(StandardCharsets.UTF_8));
                state.putBase(current.hash(), theirs);
                record(p, current, false);
                putLocal(p, current.id(), localHash(p), false);
                return;
            }
        }
        conflicts.add(moveAside(p));
        download(current, p);
        pulled++;
    }

    private void handleWriteError(String p, VaultSyncApi.ApiException ex) {
        String reason = switch (ex.status()) {
            case 423 -> "folder_locked";
            case 413, 400, 403, 422 -> ex.code();
            default -> ex.code() == null ? "error" : ex.code();
        };
        problems.put(p, new Problem(p, reason));
    }

    /** 能不能推：名字合规且不在（对我）锁定的文件夹里。不能推的记进 problems。 */
    private boolean pushable(String p) {
        if (!validServerPath(p)) {
            problems.put(p, new Problem(p, "invalid_name"));
            return false;
        }
        if (lockedForMe(p)) {
            problems.put(p, new Problem(p, "folder_locked"));
            return false;
        }
        return true;
    }

    // ================================================================ 历史与回退

    public VaultSyncApi.HistoryPage history(String path, Long before, int limit) {
        VaultSyncState.Entry e = state.files().get(nfc(path));
        return api.history(vaultId, e != null ? e.serverPath() : nfc(path), before, limit);
    }

    /** 回退到某个修订：服务器新建一个内容等于它的修订，随后本轮同步把它拉下来（本地有未推改动则照常合并）。 */
    public Report revert(String path, long revisionId) throws IOException {
        VaultSyncState.Entry e = state.files().get(nfc(path));
        if (e == null) throw new VaultSyncApi.ApiException(404, "file_not_found", null, null);
        if (lockedForMe(e.serverPath())) throw new VaultSyncApi.ApiException(423, "folder_locked", null, lockedFolder(e.serverPath()));
        String sig = "revert:" + e.fileId() + ":" + revisionId + ":" + e.revId();
        api.revert(vaultId, e.fileId(), revisionId, e.revId(), key(sig));
        state.clearKey(sig);
        return sync();
    }

    // ================================================================ 本地文件

    Map<String, BasicFileAttributes> scan() throws IOException {
        Map<String, BasicFileAttributes> out = new LinkedHashMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root)) return FileVisitResult.CONTINUE;
                return attrs.isSymbolicLink() || dir.getFileName().toString().startsWith(".")
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) return FileVisitResult.CONTINUE;
                String rel = VaultPaths.relativize(root, file);
                if (rel != null) out.put(nfc(rel), attrs);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    private boolean unchanged(String p, VaultSyncState.Entry e) throws IOException {
        Path a = abs(p);
        if (!Files.isRegularFile(a, LinkOption.NOFOLLOW_LINKS)) return false;
        long size = Files.size(a);
        long mt = mtime(p);
        if (size == e.size() && mt == e.mtime()) return true;
        if (!localHash(p).equals(e.hash())) return false;
        state.files().put(p, e.withStat(size, mt));
        return true;
    }

    private void record(String p, VaultSyncApi.Rev r, boolean matchesDisk) throws IOException {
        long size = matchesDisk ? Files.size(abs(p)) : -1;
        long mt = matchesDisk ? mtime(p) : -1;
        state.files().put(p, new VaultSyncState.Entry(r.fileId(), r.id(), r.hash(), r.kind(), size, mt, r.path()));
    }

    private void download(VaultSyncApi.Rev r, String p) throws IOException {
        byte[] bytes = api.raw(vaultId, r.id());
        if (r.text()) state.putBase(r.hash(), new String(bytes, StandardCharsets.UTF_8));
        writeLocal(p, bytes);
        record(p, r, true);
    }

    private void restore(String p, VaultSyncState.Entry e) throws IOException {
        byte[] bytes = api.raw(vaultId, e.revId());
        writeLocal(p, bytes);
        state.files().put(p, e.withStat(Files.size(abs(p)), mtime(p)));
    }

    private String remoteText(VaultSyncApi.Rev r) {
        if (r.content() != null) return r.content();
        return new String(api.raw(vaultId, r.id()), StandardCharsets.UTF_8);
    }

    private void writeLocal(String p, byte[] bytes) throws IOException {
        Path a = abs(p);
        Files.createDirectories(a.getParent());
        Path tmp = a.resolveSibling("." + a.getFileName() + ".awd-sync-" + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, a, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void move(String from, String to) throws IOException {
        Path dst = abs(to);
        Files.createDirectories(dst.getParent());
        Path src = abs(from);
        if (!from.equals(to) && Files.exists(dst, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(src, dst)) {
            // 只改大小写：大小写不敏感的卷上直接 move 什么也不做（同一文件），经临时名两步改
            Path tmp = src.resolveSibling("." + src.getFileName() + ".awd-sync-" + java.util.UUID.randomUUID());
            Files.move(src, tmp);
            try {
                Files.move(tmp, dst);
            } catch (IOException e) {
                Files.move(tmp, src);
                throw e;
            }
            return;
        }
        Files.move(src, dst);
    }

    private void trash(String p) throws IOException {
        Path trash = root.resolve(".trash");
        if (Files.isSymbolicLink(trash)) return;
        Files.createDirectories(trash);
        String name = abs(p).getFileName().toString();
        Path target = trash.resolve(name);
        int dot = name.lastIndexOf('.');
        for (int i = 1; Files.exists(target, LinkOption.NOFOLLOW_LINKS); i++) {
            target = trash.resolve(dot > 0 ? name.substring(0, dot) + " " + i + name.substring(dot) : name + " " + i);
        }
        Files.move(abs(p), target);
    }

    /** 本地这份让位：改名为「名字 (conflict copy 日期 时分).扩展名」，返回新路径。 */
    private String moveAside(String p) throws IOException {
        int slash = p.lastIndexOf('/');
        String dir = slash < 0 ? "" : p.substring(0, slash + 1);
        String name = p.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String stamp = LocalDateTime.now(clock).format(COPY_STAMP);
        String copy = dir + stem + " (conflict copy " + stamp + ")" + ext;
        for (int i = 2; exists(copy); i++) copy = dir + stem + " (conflict copy " + stamp + " " + i + ")" + ext;
        move(p, copy);
        VaultSyncState.Entry e = state.files().remove(p);
        if (e != null && !e.serverPath().equals(p)) state.files().put(p, e); // 不会发生：让位的只是本地内容
        return copy;
    }

    private boolean exists(String p) {
        try {
            return Files.isRegularFile(abs(p), LinkOption.NOFOLLOW_LINKS);
        } catch (VaultPaths.InvalidPathException e) {
            return false;
        }
    }

    private boolean safe(String p) {
        try {
            abs(p);
            return true;
        } catch (VaultPaths.InvalidPathException e) {
            return false;
        }
    }

    private Path abs(String p) {
        return VaultPaths.resolve(root, p, false);
    }

    private long mtime(String p) throws IOException {
        return Files.getLastModifiedTime(abs(p), LinkOption.NOFOLLOW_LINKS).toMillis();
    }

    private String readText(String p) throws IOException {
        return FileContentExtractorService.decodeText(Files.readAllBytes(abs(p)));
    }

    /** 内容哈希：Markdown 按解码后的 UTF-8 正文算（与服务器对 content 的哈希一致），其余按原始字节。 */
    String localHash(String p) throws IOException {
        byte[] bytes = Files.readAllBytes(abs(p));
        if (isText(p)) bytes = FileContentExtractorService.decodeText(bytes).getBytes(StandardCharsets.UTF_8);
        return sha256(bytes);
    }

    static boolean isText(String p) {
        return p.toLowerCase(Locale.ROOT).endsWith(".md");
    }

    static String nfc(String p) {
        return Normalizer.normalize(p, Normalizer.Form.NFC);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 服务器的路径规则（协议 §3），不合规的本地文件不推，记为 invalid_name。 */
    static boolean validServerPath(String p) {
        if (p.isEmpty() || p.codePointCount(0, p.length()) > 1024) return false;
        String[] segs = p.split("/", -1);
        if (segs.length > 32) return false;
        for (String s : segs) {
            if (s.isEmpty() || s.startsWith(".") || s.endsWith(".") || s.endsWith(" ")) return false;
            if (s.codePointCount(0, s.length()) > 255 || BAD_CHARS.matcher(s).find() || DEVICE.matcher(s).matches()) return false;
        }
        return true;
    }
}
