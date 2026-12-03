// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HttpVaultSyncApiTest {

    @Test
    void writeResponsesWrapTheRevision() {
        // 官网 PUT file / rename / delete / revert 回 { revision: {...}, unchanged }（lib/vault.ts WriteResult）
        Map<String, Object> wrapped = Map.of("revision", Map.of("id", 812, "fileId", "f1", "seq", 3, "op", "update",
                "path", "a.md", "kind", "text", "hash", "ab", "size", 3, "deleted", false), "unchanged", false);
        VaultSyncApi.Rev r = HttpVaultSyncApi.written(wrapped);
        assertEquals(812, r.id());
        assertEquals("f1", r.fileId());
        // 兼容直接给修订
        assertEquals("f2", HttpVaultSyncApi.written(Map.of("id", 1, "fileId", "f2")).fileId());
    }
}
