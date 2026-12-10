// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * dev-board#2107：手建的 MobileRelayClientService 不在 Spring 容器里，@PreDestroy 不会自动跑。
 * 它的热轮询 / 门铃线程会活过测试，对已关的本地端口继续发请求；端口被后面别的测试的服务器复用时
 * 请求就打到人家身上（DecisionAssistServiceTest 曾因此在 master CI 上红）。
 * 守卫：凡是在测试里 new 这个服务的文件，必须在收尾调 shutdown()。
 */
class MobileRelayClientShutdownGuardTest {

    @Test
    void everyTestThatBuildsTheRelayClientShutsItDown() throws IOException {
        Path root = Path.of("src/test/java");
        List<String> offenders;
        try (Stream<Path> files = Files.walk(root)) {
            offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> read(p).contains("new MobileRelayClientService("))
                    .filter(p -> !read(p).contains(".shutdown()") && !read(p).contains("MobileRelayClientService::shutdown"))
                    .map(p -> root.relativize(p).toString())
                    .sorted().toList();
        }
        try (Stream<Path> files = Files.walk(root)) {
            assertFalse(files.filter(p -> p.toString().endsWith(".java"))
                    .noneMatch(p -> read(p).contains("new MobileRelayClientService(")), "前提：扫描根目录找得到构造点");
        }
        assertEquals(List.of(), offenders,
                "这些测试 new 了 MobileRelayClientService 却从不调 shutdown()；在 @AfterEach 里关停它，"
                        + "否则热轮询会活过测试、打到后面测试的本地服务器");
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
