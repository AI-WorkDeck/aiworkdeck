// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tmeet;

import com.checkba.service.tmeet.dto.TmeetAuthStatus;
import com.checkba.util.CapturedLogs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedConstruction;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TmeetCliServiceTest {

    private static final String CLI_PATH = "/test-only/tmeet";

    @Test
    void missingNodeKeepsItsActionableMessageWithoutStartingAuthentication() {
        var service = service();
        doThrow(new TmeetCliLocator.UnresolvableException("未找到 node.exe，请安装 Node.js"))
                .when(service).resolveCommandPrefix();
        var status = service.getAuthStatus();
        assertFalse(status.isCliAvailable());
        assertTrue(status.getMessage().contains("Node.js"));
        verify(service, never()).isCliAvailable();
    }

    @Test
    void testResolveCliPath() {
        TmeetCliService service = new TmeetCliService("");
        String path = service.resolveCliPath();
        assertNotNull(path);
        assertFalse(path.isBlank());
    }

    @ParameterizedTest
    @CsvSource({"true,0,true", "true,1,false", "false,0,false"})
    void testIsCliAvailable(boolean finished, int exitCode, boolean expected) throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(finished);
        when(process.exitValue()).thenReturn(exitCode);
        when(process.isAlive()).thenReturn(!finished);
        when(process.descendants()).thenAnswer(inv -> java.util.stream.Stream.empty());
        try (var builders = mockCommands(process)) {
            assertEquals(expected, service().isCliAvailable());
            assertEquals(1, builders.constructed().size());
            verify(process).waitFor(5, TimeUnit.SECONDS);
            if (!finished) verify(process, never()).exitValue();
            if (!finished) verify(process).destroyForcibly();
        }
    }

    @ParameterizedTest
    @CsvSource({"true,0,AVAILABLE", "true,1,FAILED", "false,0,TIMED_OUT"})
    void readinessKeepsFailureAndTimeoutDistinct(boolean finished, int exitCode, String expected) throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(finished);
        when(process.exitValue()).thenReturn(exitCode);
        when(process.isAlive()).thenReturn(!finished);
        when(process.descendants()).thenAnswer(inv -> java.util.stream.Stream.empty());
        try (var builders = mockCommands(process)) {
            assertEquals(expected, service().probeCliStatus());
            assertEquals(1, builders.constructed().size());
        }
    }

    @Test
    void missingRuntimeIsNotReportedAsMissingCli() {
        var service = service();
        doThrow(new TmeetCliLocator.UnresolvableException("RUNTIME_MISSING", "Node unavailable"))
                .when(service).resolveCommandPrefix();
        assertEquals("RUNTIME_MISSING", service.probeCliStatus());
    }

    @Test
    void versionProbeTimeoutKillsProcess() throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(false);
        when(process.isAlive()).thenReturn(true);
        when(process.descendants()).thenAnswer(inv -> java.util.stream.Stream.empty());
        when(process.destroyForcibly()).thenReturn(process);
        try (var builders = mockCommands(process)) {
            assertFalse(service().isCliAvailable());
            verify(process).destroyForcibly();
            verify(process, never()).exitValue();
        }
    }

    @Test
    void unavailableCliDoesNotQueryAuth() throws Exception {
        try (var builders = mockConstruction(ProcessBuilder.class, (builder, context) -> {
            when(builder.redirectErrorStream(true)).thenReturn(builder);
            when(builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)).thenReturn(builder);
            when(builder.redirectError(ProcessBuilder.Redirect.DISCARD)).thenReturn(builder);
            when(builder.start()).thenThrow(new IOException("CLI missing"));
        })) {
            TmeetAuthStatus status = service().getAuthStatus();
            assertFalse(status.isCliAvailable());
            assertFalse(status.isLoggedIn());
            assertEquals(CLI_PATH, status.getCliPath());
            assertTrue(status.getMessage().contains("未找到或无法执行"));
            assertEquals(1, builders.constructed().size());
        }
    }

    @Test
    void testGetAuthStatus() throws Exception {
        Process version = successfulVersion();
        Process auth = authProcess("""
                Logged in
                UserName: Test User
                OpenId: test-open-id
                AccessToken: expires in 1 hour
                RefreshToken: expires in 30 days
                """, 0);
        try (var builders = mockCommands(version, auth)) {
            TmeetAuthStatus status = service().getAuthStatus();
            assertTrue(status.isCliAvailable());
            assertTrue(status.isLoggedIn());
            assertEquals(CLI_PATH, status.getCliPath());
            assertEquals("Test User", status.getUserName());
            assertEquals("test-open-id", status.getOpenId());
            assertEquals("expires in 1 hour", status.getAccessTokenExpiry());
            assertEquals("expires in 30 days", status.getRefreshTokenExpiry());
            assertEquals("已登录", status.getMessage());
            assertEquals(2, builders.constructed().size());
            verify(auth).waitFor(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void loggedOutCliRemainsAvailable() throws Exception {
        try (var builders = mockCommands(successfulVersion(), authProcess("Not logged in", 1))) {
            TmeetAuthStatus status = service().getAuthStatus();
            assertTrue(status.isCliAvailable());
            assertFalse(status.isLoggedIn());
            assertNull(status.getUserName());
            assertNull(status.getOpenId());
            assertEquals("未登录腾讯会议账号", status.getMessage());
            assertEquals(2, builders.constructed().size());
        }
    }

    @Test
    void authTimeoutReportsFailureWithoutLoggingIn() throws Exception {
        Process auth = authProcess("", 0);
        when(auth.waitFor(10, TimeUnit.SECONDS)).thenReturn(false);
        try (var builders = mockCommands(successfulVersion(), auth)) {
            TmeetAuthStatus status = service().getAuthStatus();
            assertTrue(status.isCliAvailable());
            assertFalse(status.isLoggedIn());
            assertTrue(status.getMessage().contains("执行 tmeet 超时"));
            assertEquals(2, builders.constructed().size());
            verify(auth).destroyForcibly();
        }
    }

    @Test
    void nonZeroExitLogsSubcommandAndArgumentLengthsOnly() throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(60, TimeUnit.SECONDS)).thenReturn(true);
        when(process.exitValue()).thenReturn(1);
        when(process.getInputStream()).thenReturn(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
        when(process.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        try (var logs = new CapturedLogs(TmeetCliService.class.getName());
             var builders = mockConstruction(ProcessBuilder.class, (builder, context) -> {
                 when(builder.environment()).thenReturn(new HashMap<>());
                 when(builder.start()).thenReturn(process);
             })) {
            service().getTranscript(CapturedLogs.MARK, CapturedLogs.ENGLISH);
            logs.assertClean("tmeet record transcript-get 退出码非零 (1)", "参数 10 个");
        }
    }

    private TmeetCliService service() {
        TmeetCliService service = spy(new TmeetCliService(""));
        doReturn(CLI_PATH).when(service).resolveCliPath();
        doReturn(List.of(CLI_PATH)).when(service).resolveCommandPrefix();
        return service;
    }

    private Process successfulVersion() throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(5, TimeUnit.SECONDS)).thenReturn(true);
        when(process.exitValue()).thenReturn(0);
        return process;
    }

    private Process authProcess(String output, int exitCode) throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(10, TimeUnit.SECONDS)).thenReturn(true);
        when(process.exitValue()).thenReturn(exitCode);
        when(process.getInputStream()).thenReturn(new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)));
        when(process.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        return process;
    }

    // Mock only the OS process boundary: run the real availability and auth parsing logic,
    // without starting an installed CLI or reading the developer's credentials.
    private MockedConstruction<ProcessBuilder> mockCommands(Process... processes) {
        return mockConstruction(ProcessBuilder.class, (builder, context) -> {
            int index = context.getCount() - 1;
            Object args = context.arguments().get(0);
            List<?> command = args instanceof String[] array ? List.of(array) : (List<?>) args;
            assertEquals(index == 0 ? List.of(CLI_PATH, "--version") : List.of(CLI_PATH, "auth", "status"), command);
            assertTrue(index < processes.length, "Unexpected CLI command: " + command);
            when(builder.redirectErrorStream(true)).thenReturn(builder);
            when(builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)).thenReturn(builder);
            when(builder.redirectError(ProcessBuilder.Redirect.DISCARD)).thenReturn(builder);
            when(builder.environment()).thenReturn(new HashMap<>());
            when(builder.start()).thenReturn(processes[index]);
        });
    }

    @Test
    void onlyTheErrorCodeOfAFailedCommandIsLoggable() {
        assertEquals("190303", TmeetCliService.errorCode("{\"error\":{\"code\":190303,\"message\":\"Zhangsan 的会议\"}}"));
        assertEquals("invalid_token", TmeetCliService.errorCode("{\"error\":\"invalid_token\"}"));
        assertEquals("格式不符", TmeetCliService.errorCode("{\"error\":\"Zhangsan\"}"));
        assertEquals("-", TmeetCliService.errorCode("Zhangsan 的会议不存在"));
    }
}
