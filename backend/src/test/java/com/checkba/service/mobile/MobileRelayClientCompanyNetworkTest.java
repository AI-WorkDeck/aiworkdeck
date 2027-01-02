// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.CompanyNetwork;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.StorageServiceFactory;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.CertPathBuilderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 公司网络挡在中间时，手机同步要说得出是哪一种（dev-board#1918）。 */
class MobileRelayClientCompanyNetworkTest {

    @TempDir Path dir;
    private final List<MobileRelayClientService> built = new ArrayList<>();

    @AfterEach
    void shutDown() {
        built.forEach(MobileRelayClientService::shutdown);
    }

    private MobileRelayClientService service(String baseUrl) {
        AccountService accounts = mock(AccountService.class);
        when(accounts.currentKeyOrNull()).thenReturn("awdk_test_only");
        when(accounts.accountFingerprintOrNull()).thenReturn("fp-1");
        when(accounts.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_test_only", "fp-1", 0));
        when(accounts.isCurrentConnection(any())).thenReturn(true);
        MobileRelayClientService service = new MobileRelayClientService(true, true, baseUrl,
                "https://www.aiworkdeck.com", dir.resolve("state").toString(), accounts,
                mock(LocalIdentityService.class), mock(ProjectRepository.class), mock(ProjectFileService.class),
                mock(StorageServiceFactory.class), mock(com.checkba.service.ProjectAiMessageService.class),
                mock(DesktopRefHandler.class));
        built.add(service);
        return service;
    }

    private static HttpServer cloud() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] out = (ex.getRequestURI().getPath().equals("/api/auth/awdk-login")
                    ? "{\"code\":0,\"data\":{\"token\":\"awdt_test_only\"}}" : "[]").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return server;
    }

    @Test
    @DisplayName("代理要密码：说明是代理要密码、是哪个地址；换个网络后说明消失")
    void saysTheProxyWantsAPassword() throws Exception {
        HttpServer cloud = cloud();
        try (CompanyNetwork.PasswordProxy proxy = new CompanyNetwork.PasswordProxy()) {
            MobileRelayClientService service = service("http://127.0.0.1:" + cloud.getAddress().getPort());
            service.pollInbox();
            assertTrue(proxy.asked.get() > 0);
            Map<String, Object> status = service.receiveStatus(null);
            assertEquals("connection", status.get("error"));
            assertEquals("proxyPassword", status.get("connectionReason"));
            assertEquals("127.0.0.1", status.get("connectionHost"));

            proxy.off = true;
            service.signInHold.hurry(); // 换好网络点「立即检查」，不等自动重试的间隔
            service.pollInbox();
            status = service.receiveStatus(null);
            assertEquals("", status.get("error"));
            assertEquals("", status.get("connectionReason"));

            // 已经有令牌时走的是另一条路
            proxy.off = false;
            service.pollInbox();
            assertEquals("proxyPassword", service.receiveStatus(null).get("connectionReason"));
        } finally {
            cloud.stop(0);
        }
    }

    @Test
    @DisplayName("公司网络换了证书：照样拒绝连接，并说明是公司网络在检查加密连接")
    void saysTheNetworkInspectsHttps() throws Exception {
        HttpsServer inspected = CompanyNetwork.inspectingServer(dir);
        try {
            MobileRelayClientService service = service("https://localhost:" + inspected.getAddress().getPort());
            service.pollInbox();
            Map<String, Object> status = service.receiveStatus(null);
            assertEquals("connection", status.get("error"), "不能因为认出来了就放行");
            assertEquals("inspected", status.get("connectionReason"));
            assertEquals("localhost", status.get("connectionHost"));
        } finally {
            inspected.stop(0);
        }
    }

    @Test
    @DisplayName("普通断网不乱猜原因")
    void aPlainOutageHasNoReason() throws Exception {
        int unused;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            unused = s.getLocalPort();
        }
        MobileRelayClientService service = service("http://127.0.0.1:" + unused);
        service.pollInbox();
        assertEquals("connection", service.receiveStatus(null).get("error"));
        assertEquals("", service.receiveStatus(null).get("connectionReason"));
    }

    @Test
    @DisplayName("证书不被信任再试也一样，不重试；握手被掐断照旧重试一次")
    void anUntrustedCertificateIsNotRetried() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IOException.class, () -> MobileRelayClientService.retryTransientOnce(() -> {
            calls.incrementAndGet();
            SSLHandshakeException e = new SSLHandshakeException("PKIX path building failed");
            e.initCause(new CertPathBuilderException("unable to find valid certification path"));
            throw e;
        }));
        assertEquals(1, calls.get());
        calls.set(0);
        assertThrows(IOException.class, () -> MobileRelayClientService.retryTransientOnce(() -> {
            calls.incrementAndGet();
            throw new SSLHandshakeException("Remote host terminated the handshake");
        }));
        assertEquals(2, calls.get());
    }
}
