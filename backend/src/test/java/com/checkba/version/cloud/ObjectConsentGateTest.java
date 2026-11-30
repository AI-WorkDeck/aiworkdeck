// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.cloud;

import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * C54 (D2, CEO 11-30): the official case server accepted over-allowance large-object uploads with no consent; consent
 * lived only in the desktop. With {@code objects.require-account-consent} on, a non-free upload asks the account cloud
 * (loopback, shared secret) whether the uploader consented to file cloud backup and may write. Off (self-hosted, KW):
 * no call at all. Cloud unreachable, no secret, no account: refused (fail closed) — never a silent accept.
 */
class ObjectConsentGateTest {
    static final String SECRET = "synthetic-test-secret";
    HttpServer cloud;
    String base;
    final AtomicReference<String> answer = new AtomicReference<>("{\"code\":0,\"known\":true,\"enabled\":true,\"canWrite\":true}");
    final AtomicInteger calls = new AtomicInteger();
    final AtomicReference<String> seenSecret = new AtomicReference<>();
    AccountBindingRepository bindings = mock(AccountBindingRepository.class);

    @BeforeEach
    void start() throws Exception {
        cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/api/internal/object-consent", exchange -> {
            calls.incrementAndGet();
            seenSecret.set(exchange.getRequestHeaders().getFirst("X-Internal-Secret"));
            byte[] body = answer.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        cloud.start();
        base = "http://127.0.0.1:" + cloud.getAddress().getPort();
        AccountBinding b = new AccountBinding();
        b.setUserId(9L); b.setExternalAccountId("acct-42");
        when(bindings.findByUserId(9L)).thenReturn(Optional.of(b));
    }

    @AfterEach
    void stop() { cloud.stop(0); }

    ObjectConsentGate gate(boolean on, String url, String secret) {
        return new ObjectConsentGate(on, url, secret, bindings, new ObjectMapper());
    }

    @Test
    void refusedWithoutConsent() {
        answer.set("{\"code\":0,\"known\":true,\"enabled\":false,\"canWrite\":true}");
        var e = assertThrows(ObjectConsentGate.ConsentRefused.class, () -> gate(true, base, SECRET).require(9L));
        assertEquals("CONSENT_REQUIRED", e.code());
        assertEquals(SECRET, seenSecret.get());
        answer.set("{\"code\":0,\"known\":true,\"enabled\":true,\"canWrite\":false}");
        assertEquals("CONSENT_REQUIRED", assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> gate(true, base, SECRET).require(9L)).code(), "consented but billing can't write: refused");
    }

    @Test
    void acceptedWithConsentAndCachedForAMinute() {
        var g = gate(true, base, SECRET);
        assertDoesNotThrow(() -> g.require(9L));
        assertDoesNotThrow(() -> g.require(9L));
        assertEquals(1, calls.get(), "one cloud call per account per ~60 s, not one per part");
    }

    @Test
    void aRefusalIsNotCachedSoTurningBackupOnWorksAtOnce() {
        var g = gate(true, base, SECRET);
        answer.set("{\"code\":0,\"known\":true,\"enabled\":false,\"canWrite\":true}");
        assertThrows(ObjectConsentGate.ConsentRefused.class, () -> g.require(9L));
        answer.set("{\"code\":0,\"known\":true,\"enabled\":true,\"canWrite\":true}");
        assertDoesNotThrow(() -> g.require(9L));
    }

    @Test
    void flagOffAcceptsWithoutCallingTheCloud() {
        assertDoesNotThrow(() -> gate(false, base, SECRET).require(9L));
        assertDoesNotThrow(() -> gate(false, "", "").require(9L));
        assertEquals(0, calls.get());
    }

    @Test
    void cloudUnreachableFailsClosedWithARetryMessage() {
        cloud.stop(0);
        var e = assertThrows(ObjectConsentGate.ConsentRefused.class, () -> gate(true, base, SECRET).require(9L));
        assertEquals("CONSENT_CHECK_UNAVAILABLE", e.code());
        assertTrue(e.getMessage().contains("稍后再试") || e.getMessage().contains("try again"), e.getMessage());
        answer.set("{\"code\":2,\"message\":\"billing unavailable\"}");
    }

    @Test
    void billingUnavailableOnTheCloudSideIsUnverifiedNotRefusedForGood() {
        answer.set("{\"code\":2,\"message\":\"billing unavailable\"}");
        assertEquals("CONSENT_CHECK_UNAVAILABLE", assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> gate(true, base, SECRET).require(9L)).code());
    }

    @Test
    void flagOnButNotConfiguredFailsClosed() {
        assertEquals("CONSENT_CHECK_UNAVAILABLE", assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> gate(true, base, "").require(9L)).code());
        assertEquals("CONSENT_CHECK_UNAVAILABLE", assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> gate(true, "", SECRET).require(9L)).code());
        assertEquals(0, calls.get());
    }

    @Test
    void uploaderWithoutALinkedAccountIsRefused() {
        assertEquals("CONSENT_REQUIRED", assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> gate(true, base, SECRET).require(77L)).code());
        assertEquals(0, calls.get());
    }
}
