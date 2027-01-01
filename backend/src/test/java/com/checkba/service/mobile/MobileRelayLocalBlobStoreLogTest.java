// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.util.CapturedLogs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#2701 第 4 轮：本机中转删除失败时，日志只记异常类名，不写路径。 */
class MobileRelayLocalBlobStoreLogTest {

    @TempDir Path root;

    @Test
    void deleteFailureLogKeepsOnlyExceptionClass() throws Exception {
        MobileRelayLocalBlobStore store = new MobileRelayLocalBlobStore(root.toString());
        // 一个非空目录：deleteIfExists 抛 DirectoryNotEmptyException，异常文字就是这条路径
        Path locator = root.resolve("mobile-relay").resolve("13800000000").resolve("x");
        Files.createDirectories(locator);
        Files.writeString(locator.resolve("child"), "c");
        try (CapturedLogs logs = new CapturedLogs(MobileRelayLocalBlobStore.class.getName())) {
            store.deleteQuietly(locator.toString());
            String out = logs.text();
            assertFalse(out.contains("13800000000"), out);
            assertTrue(out.contains("DirectoryNotEmptyException"), out);
        }
    }
}
