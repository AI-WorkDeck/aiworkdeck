// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.User;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.CloudTokenRevokeFailureRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 应用内注销先去对方服务器作废云端连接的设备令牌；没作废成就告诉用户、留记录，注销照常完成（dev-board#2701）。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:account-closure-revoke;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false", "security.admin.allow-all-users=false",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
class AccountClosureRevokeTest {

    private static final AtomicLong SEQ = new AtomicLong();
    private static final String SERVER = "https://case.example.invalid";

    @Autowired AuthController auth;
    @Autowired DeviceTokenService tokens;
    @Autowired UserRepository users;
    @Autowired CloudConnectionRepository connections;
    @Autowired CloudTokenRevokeFailureRepository failures;
    @MockBean CloudSyncService cloudSync;
    @MockBean MobileBillingClient website;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void theRemoteTokenIsRevokedFirstAndNothingIsRecorded() {
        Long id = personWithConnection(41L);
        when(cloudSync.revokeRemoteTokenReporting(eq(SERVER), eq(41L), any())).thenAnswer(i -> {
            assertEquals(1, connections.findByUserId(id).size(), "revoked before the connection row is deleted");
            return true;
        });
        long before = failures.count();

        Map<String, Object> reply = auth.deleteAccount(tokens.issue(id, "phone").plaintext());

        assertEquals(0, reply.get("code"));
        assertEquals(List.of(), data(reply).get("remoteTokensNotRevoked"));
        verify(cloudSync).revokeRemoteTokenReporting(eq(SERVER), eq(41L), eq("remote-token-" + id));
        assertEquals(before, failures.count());
        assertFalse(users.existsById(id));
        assertTrue(connections.findByUserId(id).isEmpty());
    }

    @Test
    void aFailedRevokeIsShownToTheUserAndRecordedAndTheCloseStillCompletes() {
        Long id = personWithConnection(42L);
        when(cloudSync.revokeRemoteTokenReporting(eq(SERVER), eq(42L), any())).thenReturn(false);
        long before = failures.count();

        Map<String, Object> reply = auth.deleteAccount(tokens.issue(id, "phone").plaintext());

        assertEquals(0, reply.get("code"));
        assertEquals(AccountClosureText.get("remoteTokensNotRevoked", Map.of("servers", SERVER)), reply.get("message"));
        assertTrue(((String) reply.get("message")).contains(SERVER));
        assertEquals(List.of(SERVER), data(reply).get("remoteTokensNotRevoked"));
        assertEquals(before + 1, failures.count());
        var record = failures.findAll().stream().filter(r -> Long.valueOf(42L).equals(r.getTokenId())).findFirst().orElseThrow();
        assertEquals(SERVER, record.getServerUrl());
        assertNotNull(record.getCreatedAt());
        assertFalse(users.existsById(id));
        assertTrue(connections.findByUserId(id).isEmpty());
    }

    @Test
    void theMessageExistsInAllTwentyLanguagesWithTheServerPlaceholder() throws Exception {
        Map<String, Map<String, String>> all;
        try (var in = getClass().getResourceAsStream("/i18n/account-closure.json")) {
            all = new ObjectMapper().readValue(in, new TypeReference<>() {});
        }
        Map<String, String> text = all.get("remoteTokensNotRevoked");
        assertEquals(20, text.size());
        text.forEach((locale, value) -> assertTrue(value.contains("{servers}"), locale));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> reply) {
        return (Map<String, Object>) reply.get("data");
    }

    private Long personWithConnection(Long remoteTokenId) {
        long n = SEQ.incrementAndGet();
        User user = new User();
        user.setUsername("revoke-" + n);
        user.setPassword("x");
        user.setDisplayName("r" + n);
        user.setRole("USER");
        Long id = users.saveAndFlush(user).getId();
        CloudConnection connection = new CloudConnection();
        connection.setUserId(id);
        connection.setServerUrl(SERVER);
        connection.setUsername("remote-user");
        connection.setDeviceToken("remote-token-" + id);
        connection.setTokenId(remoteTokenId);
        connection.setCreatedAt(LocalDateTime.now());
        connections.saveAndFlush(connection);
        return id;
    }
}
