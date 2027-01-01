// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 内存里的团队 vault 服务器，按官网 docs/vault-sync.md（protocol 1）的规则实现：
 * 按 pathKey 唯一的活文件、baseRevision 乐观并发（409 带 current）、锁（423，管理员豁免）、
 * 幂等键重放、软删除与 revert。每个成员拿到自己的 {@link Client}，可单独模拟离线。
 */
final class FakeVaultServer {

    static final String VAULT = "team:t1";

    private final List<VaultSyncApi.Rev> revisions = new ArrayList<>();
    private final Map<String, VaultSyncApi.Rev> heads = new LinkedHashMap<>(); // fileId → head
    private final Map<String, byte[]> blobs = new HashMap<>();
    private final Map<String, VaultSyncApi.Lock> locks = new LinkedHashMap<>();
    private final Map<String, Object> idempotent = new HashMap<>();
    private long seq;
    private long nextId = 100;
    int writes;

    Client client(String member, boolean admin) {
        return new Client(member, admin);
    }

    synchronized String content(String path) {
        VaultSyncApi.Rev h = live(path);
        return h == null ? null : new String(blobs.get(h.hash()), StandardCharsets.UTF_8);
    }

    synchronized List<String> livePaths() {
        return heads.values().stream().filter(r -> !r.deleted()).map(VaultSyncApi.Rev::path).sorted().toList();
    }

    synchronized int revisionCount() {
        return revisions.size();
    }

    private VaultSyncApi.Rev live(String path) {
        String key = path.toLowerCase(Locale.ROOT);
        for (VaultSyncApi.Rev h : heads.values()) if (!h.deleted() && h.path().toLowerCase(Locale.ROOT).equals(key)) return h;
        return null;
    }

    private VaultSyncApi.Rev withContent(VaultSyncApi.Rev r) {
        if (r == null) return null;
        return r.text() && !r.deleted() ? r.withContent(new String(blobs.get(r.hash()), StandardCharsets.UTF_8)) : r;
    }

    private VaultSyncApi.Rev commit(String fileId, VaultSyncApi.Rev parent, String op, String path, String prevPath,
                                    byte[] bytes, String member, Long revertOf, boolean deleted) {
        String hash = bytes == null ? parent.hash() : VaultSyncEngine.sha256(bytes);
        if (bytes != null) blobs.put(hash, bytes);
        String kind = path.toLowerCase(Locale.ROOT).endsWith(".md") ? "text" : "binary";
        VaultSyncApi.Rev r = new VaultSyncApi.Rev(++nextId, fileId, ++seq, parent == null ? null : parent.id(), op, path,
                prevPath, kind, hash, blobs.get(hash).length, member, member, "2026-12-01T00:00:00Z", revertOf, deleted, null);
        revisions.add(r);
        heads.put(fileId, r);
        writes++;
        return r;
    }

    private void checkLock(String path, boolean admin) {
        if (admin) return;
        String p = path.toLowerCase(Locale.ROOT);
        for (String f : locks.keySet()) {
            String fl = f.toLowerCase(Locale.ROOT);
            if (p.equals(fl) || p.startsWith(fl + "/")) throw new VaultSyncApi.ApiException(423, "folder_locked", null, f);
        }
    }

    final class Client implements VaultSyncApi {
        final String member;
        final boolean admin;
        boolean offline;
        /** 账户站点还没部署 vault 同步：每个接口都是 404（Next 的 HTML 404 页）。 */
        boolean notDeployed;
        /** 上传进行中执行一次（模拟上传期间 Obsidian 又存了一次）。 */
        Runnable duringNextPut;
        /** 下一次写操作服务器照常执行，但回包丢失（模拟写成功后断网），用于验证幂等重试。 */
        boolean loseNextReply;
        /** 下载某个修订时要抛的异常（null = 照常）：模拟只有这一个文件拉不下来。 */
        java.util.function.Function<Rev, RuntimeException> rawFailure;
        final List<String> rawCalls = new ArrayList<>();

        Client(String member, boolean admin) {
            this.member = member;
            this.admin = admin;
        }

        private void net() {
            if (offline) throw new OfflineException("offline");
            if (notDeployed) throw new ApiException(404, "error", null, null);
        }

        @SuppressWarnings("unchecked")
        private <T> T idem(String key, String op, java.util.function.Supplier<T> action) {
            synchronized (FakeVaultServer.this) {
                net();
                String k = member + ":" + key;
                T result;
                if (key != null && idempotent.containsKey(k)) {
                    result = (T) idempotent.get(k);
                } else {
                    result = action.get();
                    if (key != null) idempotent.put(k, result);
                }
                if (loseNextReply) {
                    loseNextReply = false;
                    throw new OfflineException("reply lost after " + op);
                }
                return result;
            }
        }

        @Override
        public List<VaultInfo> vaults() {
            net();
            return List.of(new VaultInfo(VAULT, "team", "Team", admin ? "admin" : "member", seq, 0, 5L << 30));
        }

        @Override
        public TreePage tree(String vaultId, String after, int limit) {
            synchronized (FakeVaultServer.this) {
                net();
                List<Rev> live = heads.values().stream().filter(r -> !r.deleted())
                        .filter(r -> after == null || r.path().compareTo(after) > 0)
                        .sorted(Comparator.comparing(Rev::path)).toList();
                boolean more = live.size() > limit;
                List<Rev> page = more ? live.subList(0, limit) : live;
                return new TreePage(seq, page, more, more ? page.get(page.size() - 1).path() : null);
            }
        }

        @Override
        public ChangePage changes(String vaultId, long since, int limit) {
            synchronized (FakeVaultServer.this) {
                net();
                List<Rev> out = revisions.stream().filter(r -> r.seq() > since).limit(limit + 1L).toList();
                boolean more = out.size() > limit;
                if (more) out = out.subList(0, limit);
                long cursor = out.isEmpty() ? since : out.get(out.size() - 1).seq();
                return new ChangePage(out, cursor, more, new ArrayList<>(locks.values()));
            }
        }

        @Override
        public byte[] raw(String vaultId, long revisionId) {
            synchronized (FakeVaultServer.this) {
                net();
                for (Rev r : revisions) {
                    if (r.id() != revisionId) continue;
                    rawCalls.add(r.path());
                    RuntimeException fail = rawFailure == null ? null : rawFailure.apply(r);
                    if (fail != null) throw fail;
                    return blobs.get(r.hash());
                }
                throw new ApiException(404, "revision_not_found", null, null);
            }
        }

        @Override
        public HistoryPage history(String vaultId, String path, Long before, int limit) {
            synchronized (FakeVaultServer.this) {
                net();
                Rev h = live(path);
                if (h == null) throw new ApiException(404, "file_not_found", null, null);
                List<Rev> out = new ArrayList<>();
                for (int i = revisions.size() - 1; i >= 0; i--) if (revisions.get(i).fileId().equals(h.fileId())) out.add(revisions.get(i));
                return new HistoryPage(out, false);
            }
        }

        private WriteResult put(String path, byte[] bytes, long base, String key) {
            return idem(key, "put", () -> {
                checkLock(path, admin);
                Rev h = live(path);
                if (h != null) {
                    if (!h.path().equals(path)) throw new ApiException(409, "path_conflict", withContent(h), null);
                    if (h.id() != base) throw new ApiException(409, "revision_conflict", withContent(h), null);
                    if (VaultSyncEngine.sha256(bytes).equals(h.hash())) return new WriteResult(h, true);
                    return new WriteResult(commit(h.fileId(), h, "update", path, null, bytes, member, null, false), false);
                }
                if (base == 0) return new WriteResult(commit(UUID.randomUUID().toString(), null, "create", path, null, bytes, member, null, false), false);
                for (Rev t : heads.values()) {
                    if (t.id() == base && t.deleted()) {
                        return new WriteResult(commit(t.fileId(), t, "create", path, null, bytes, member, null, false), false);
                    }
                }
                throw new ApiException(409, "revision_conflict", null, null);
            });
        }

        @Override
        public WriteResult putFile(String vaultId, String path, String content, long base, String key) {
            Runnable during = duringNextPut;
            duringNextPut = null;
            if (during != null) during.run();
            return put(path, content.getBytes(StandardCharsets.UTF_8), base, key);
        }

        @Override
        public WriteResult putAttachment(String vaultId, String path, byte[] bytes, long base, String key) {
            Runnable during = duringNextPut;
            duringNextPut = null;
            if (during != null) during.run();
            return put(path, bytes, base, key);
        }

        @Override
        public Rev rename(String vaultId, String path, String newPath, long base, String key) {
            return idem(key, "rename", () -> {
                checkLock(path, admin);
                checkLock(newPath, admin);
                Rev h = live(path);
                if (h == null) throw new ApiException(404, "file_not_found", null, null);
                if (h.id() != base) throw new ApiException(409, "revision_conflict", withContent(h), null);
                Rev other = live(newPath);
                if (other != null && !other.fileId().equals(h.fileId())) throw new ApiException(409, "path_conflict", withContent(other), null);
                return commit(h.fileId(), h, "rename", newPath, path, null, member, null, false);
            });
        }

        @Override
        public Rev delete(String vaultId, String path, long base, String key) {
            return idem(key, "delete", () -> {
                checkLock(path, admin);
                Rev h = live(path);
                if (h == null) throw new ApiException(404, "file_not_found", null, null);
                if (h.id() != base) throw new ApiException(409, "revision_conflict", withContent(h), null);
                return commit(h.fileId(), h, "delete", path, null, null, member, null, true);
            });
        }

        @Override
        public Rev revert(String vaultId, String fileId, long revision, long base, String key) {
            return idem(key, "revert", () -> {
                Rev h = heads.get(fileId);
                if (h == null) throw new ApiException(404, "file_not_found", null, null);
                checkLock(h.path(), admin);
                if (h.id() != base) throw new ApiException(409, "revision_conflict", withContent(h), null);
                Rev target = revisions.stream().filter(r -> r.id() == revision).findFirst()
                        .orElseThrow(() -> new ApiException(404, "revision_not_found", null, null));
                return commit(fileId, h, h.deleted() ? "create" : "update", h.path(), null, blobs.get(target.hash()),
                        member, revision, false);
            });
        }

        @Override
        public List<Lock> lock(String vaultId, String folder) {
            synchronized (FakeVaultServer.this) {
                net();
                if (!admin) throw new ApiException(403, "forbidden", null, null);
                locks.put(folder, new Lock(folder, member, member, "2026-12-01T00:00:00Z"));
                seq++; // 锁变化也推进游标，客户端下一次 changes 会带回 locks
                return new ArrayList<>(locks.values());
            }
        }

        @Override
        public List<Lock> unlock(String vaultId, String folder) {
            synchronized (FakeVaultServer.this) {
                net();
                if (!admin) throw new ApiException(403, "forbidden", null, null);
                if (locks.remove(folder) == null) throw new ApiException(404, "lock_not_found", null, null);
                return new ArrayList<>(locks.values());
            }
        }
    }
}
