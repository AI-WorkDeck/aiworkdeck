// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import java.util.List;

/**
 * 团队 vault 同步协议（官网 /api/account/vault/*，规范见官网仓 docs/vault-sync.md，protocol 1）的客户端视图。
 * 生产实现是 {@link HttpVaultSyncApi}；测试用内存假服务器实现同一接口，模拟两名成员与离线。
 */
public interface VaultSyncApi {

    /** 服务器上的一条修订（协议 §4）。content 只在带正文的回包里有（文本文件）。 */
    record Rev(long id, String fileId, long seq, Long parentId, String op, String path, String prevPath,
               String kind, String hash, long size, String authorId, String authorName, String createdAt,
               Long revertOf, boolean deleted, String content) {
        public boolean text() {
            return "text".equals(kind);
        }
        public Rev withContent(String c) {
            return new Rev(id, fileId, seq, parentId, op, path, prevPath, kind, hash, size, authorId, authorName,
                    createdAt, revertOf, deleted, c);
        }
    }

    record Lock(String folder, String lockedBy, String lockedByName, String lockedAt) {}

    record VaultInfo(String id, String scope, String label, String role, long cursor, long usedBytes, long quotaBytes) {
        public boolean admin() {
            return "admin".equals(role);
        }
    }

    record ChangePage(List<Rev> changes, long cursor, boolean hasMore, List<Lock> locks) {}

    record TreePage(long cursor, List<Rev> files, boolean hasMore, String next) {}

    record HistoryPage(List<Rev> revisions, boolean hasMore) {}

    /** 写入结果：新的头修订；unchanged 表示内容与头相同、服务器没有新建修订。 */
    record WriteResult(Rev head, boolean unchanged) {}

    /** 服务器明确拒绝（协议 §8）。current 只在 409 时有；folder 只在 423 时有。 */
    class ApiException extends RuntimeException {
        private final int status;
        private final String code;
        private final Rev current;
        private final String folder;

        public ApiException(int status, String code, Rev current, String folder) {
            super(status + " " + code);
            this.status = status;
            this.code = code;
            this.current = current;
            this.folder = folder;
        }

        public int status() { return status; }
        public String code() { return code; }
        public Rev current() { return current; }
        public String folder() { return folder; }
    }

    /** 请求没发出去或没收到回答（离线、超时、5xx）：本地改动留在队列里，稍后再同步。 */
    class OfflineException extends RuntimeException {
        public OfflineException(String message) {
            super(message);
        }
    }

    List<VaultInfo> vaults();

    TreePage tree(String vaultId, String after, int limit);

    ChangePage changes(String vaultId, long since, int limit);

    byte[] raw(String vaultId, long revisionId);

    HistoryPage history(String vaultId, String path, Long before, int limit);

    WriteResult putFile(String vaultId, String path, String content, long baseRevision, String idempotencyKey);

    WriteResult putAttachment(String vaultId, String path, byte[] bytes, long baseRevision, String idempotencyKey);

    Rev rename(String vaultId, String path, String newPath, long baseRevision, String idempotencyKey);

    Rev delete(String vaultId, String path, long baseRevision, String idempotencyKey);

    Rev revert(String vaultId, String fileId, long revision, long baseRevision, String idempotencyKey);

    List<Lock> lock(String vaultId, String folder);

    List<Lock> unlock(String vaultId, String folder);
}
