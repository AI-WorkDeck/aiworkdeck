// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 谁能往 AI 收件箱里放消息（dev-board#1918）。多出一个入口就转红：每个入口都要自己保证
 * {@link ChatTurnGuard} 类注释里写的那几项，新增之前先读它，再把名字加进来。
 * 远程的（手机、网页）只准有 RemoteChatTurns 一个，而且只准从 RemoteDeviceService 的 execute 走到。
 */
class InboxSubmitCallersTest {

    private static final Path MAIN = Path.of("src/main/java/com/checkba");

    /** 源码里对某个类型的字段、参数或返回它的方法调用了 method 的文件。 */
    private static Set<String> callers(String type, String method) throws IOException {
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                Set<String> names = new TreeSet<>();
                for (Matcher m = Pattern.compile("\\b" + type + "\\b>?\\s+(\\w+)").matcher(source); m.find(); ) names.add(m.group(1));
                for (Matcher m = Pattern.compile("(\\w+)\\s*(?:\\(\\s*\\)|\\.get\\w*\\(\\s*\\))?\\s*(?:\\.|::)\\s*" + method + "\\b").matcher(source); m.find(); ) {
                    if (names.contains(m.group(1))) found.add(file.getFileName().toString().replace(".java", ""));
                }
            }
        }
        return found;
    }

    @Test
    void everyDoorIntoTheInboxIsKnown() throws IOException {
        assertTrue(Files.isDirectory(MAIN), MAIN.toAbsolutePath().toString());
        assertEquals(Set.of("AiAgentController", "PluginAgentSessionService", "OrchestratorAssignmentRunner", "DesktopAssistantRelayService",
                "RemoteChatTurns"), callers("AgentInboxService", "submit"));
    }

    @Test
    void remoteMessagesHaveOneDoorBehindTheDeviceCheck() throws IOException {
        assertEquals(Set.of("RemoteChatTurns"), callers("RemoteTurnPolicy", "prepare"));
        assertEquals(Set.of("DesktopWorkbenchRelayService"), callers("RemoteChatTurns", "start"));
        assertEquals(Set.of("RemoteDeviceService"), callers("DesktopWorkbenchRelayService", "start"));
        String source = Files.readString(MAIN.resolve("service/mobile/RemoteDeviceService.java"));
        assertEquals(source.indexOf("workbench.start("), source.lastIndexOf("workbench.start("));
        int execute = source.indexOf("private Map<String, Object> execute(");
        assertTrue(execute > 0 && execute < source.indexOf("workbench.start(")
                && source.indexOf("workbench.start(") < source.indexOf("\n    }\n", execute), "only execute may start a turn");
    }
}
