// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.CompanyNetwork;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 连账户时遇到公司网络：是网络的事，不能说成验证码或口令不对（dev-board#1918）。 */
class HttpAccountTransportCompanyNetworkTest {

    @TempDir Path dir;

    private static AccountException login(String baseUrl) {
        return assertThrows(AccountException.class, () -> AccountLoginExchange.post(new HttpAccountTransport(),
                new ObjectMapper(), baseUrl, "/api/auth/login", Map.of("phone", "10000000000")));
    }

    @Test
    @DisplayName("代理要密码")
    void theProxyWantsAPassword() throws Exception {
        try (CompanyNetwork.PasswordProxy proxy = new CompanyNetwork.PasswordProxy()) {
            AccountException e = login("https://account.example.test");
            assertTrue(proxy.asked.get() > 0);
            assertEquals(AccountException.Kind.NETWORK, e.getKind());
            assertTrue(e.getMessage().contains("代理需要密码"), e.getMessage());
        }
    }

    @Test
    @DisplayName("公司网络在检查加密连接")
    void theNetworkInspectsHttps() throws Exception {
        HttpsServer inspected = CompanyNetwork.inspectingServer(dir);
        try {
            AccountException e = login("https://localhost:" + inspected.getAddress().getPort());
            assertEquals(AccountException.Kind.NETWORK, e.getKind());
            assertTrue(e.getMessage().contains("公司网络在检查加密连接"), e.getMessage());
        } finally {
            inspected.stop(0);
        }
    }
}
