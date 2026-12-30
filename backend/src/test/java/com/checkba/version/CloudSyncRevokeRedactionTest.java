// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.util.CapturedLogs;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 去对方服务器作废设备令牌没成功时，日志只有 scheme://host[:port] 与固定的失败类别：
 * 不记完整地址、对方回包的说明、异常文字与调用栈（dev-board#2701 复审 P2）。全部是编造的值。
 */
class CloudSyncRevokeRedactionTest {

    private static final String URL =
            "https://fake-user:Fake-Pass-777@Tenant-Fake.example.invalid:8443/fake-tenant-path?api_key=fake-key-123#fake-frag";
    private static final List<String> SECRETS = List.of("fake-user", "Fake-Pass-777", "fake-tenant-path", "api_key",
            "fake-key-123", "fake-frag", "13900001234", "fake@example.invalid", "awdt_fake_session", "Exception");

    private static CloudSyncService answering(Supplier<String> reply) {
        return new CloudSyncService(mock(ProjectRepoService.class), mock(WorkSessionService.class), null, null,
                mock(CloudConnectionRepository.class), mock(ProjectRemoteRepository.class), mock(ProjectRepository.class)) {
            @Override protected String httpPost(String url, String body, String token) { return reply.get(); }
        };
    }

    private static String logsOf(CloudSyncService cloud, CloudSyncService.RevokeOutcome expected) {
        try (CapturedLogs captured = new CapturedLogs(CloudSyncService.class.getName())) {
            assertEquals(expected, cloud.revokeRemoteTokenReporting(URL, 7L, "awdt_fake_session"));
            return captured.text();
        }
    }

    @Test
    void aRejectionIsLoggedWithoutTheRemoteMessage() {
        String logs = logsOf(answering(() ->
                "{\"code\":1,\"message\":\"fake 13900001234 fake@example.invalid awdt_fake_session\"}"),
                CloudSyncService.RevokeOutcome.REJECTED);
        assertTrue(logs.contains("https://tenant-fake.example.invalid:8443") && logs.contains("REJECTED"), logs);
        for (String secret : SECRETS) assertFalse(logs.contains(secret), secret + " in\n" + logs);
    }

    @Test
    void anUnreachableServerIsLoggedWithoutTheExceptionTextOrStack() {
        String logs = logsOf(answering(() -> {
            throw new IllegalStateException("云端不可达: " + URL + " 13900001234 fake@example.invalid awdt_fake_session",
                    new RuntimeException("nested Exception awdt_fake_session"));
        }), CloudSyncService.RevokeOutcome.UNREACHABLE);
        assertTrue(logs.contains("https://tenant-fake.example.invalid:8443") && logs.contains("UNREACHABLE"), logs);
        for (String secret : SECRETS) assertFalse(logs.contains(secret), secret + " in\n" + logs);
    }

    @Test
    void theServerIdentifierKeepsOnlySchemeHostAndPort() {
        assertEquals("https://tenant-fake.example.invalid:8443", CloudSyncService.serverIdentifier(URL));
        assertEquals("http://case.example.invalid", CloudSyncService.serverIdentifier("HTTP://case.example.invalid/api?x=1"));
        assertEquals("https://[::1]:9443", CloudSyncService.serverIdentifier("https://u:p@[::1]:9443/p"));
        for (String bad : new String[]{null, "", "not a url", "ftp://fake-user:pw@host.example.invalid/x",
                "file:///fake-tenant-path", "https:///fake-tenant-path?api_key=fake-key-123"})
            assertEquals("unknown", CloudSyncService.serverIdentifier(bad), String.valueOf(bad));
    }
}
