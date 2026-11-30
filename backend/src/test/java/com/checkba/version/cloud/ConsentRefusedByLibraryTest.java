// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.cloud;

import com.checkba.service.mobile.MobileRelayClientService;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.VersionException;
import com.checkba.version.objects.LocalVersionObjectStore;
import com.checkba.version.objects.LocalVersionObjectStore.ObjectRef;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * C54: the official case server now refuses a paid large-object part itself when the account hasn't consented
 * (409 CONSENT_REQUIRED) or the consent can't be checked right now (409 CONSENT_CHECK_UNAVAILABLE). The desktop shows the
 * lasting backup dialog for the first and the server's retry message for the second, never a generic sync error.
 */
class ConsentRefusedByLibraryTest {
    static final byte[] BYTES = new byte[1000];
    ProjectRepoService repos = mock(ProjectRepoService.class);
    MobileRelayClientService relay = mock(MobileRelayClientService.class);
    ProjectObjectSyncService sync;
    com.sun.net.httpserver.HttpServer server;
    String remote;
    final AtomicReference<String> refusal = new AtomicReference<>();
    final ObjectRef ref = new ObjectRef("c".repeat(64), BYTES.length);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() throws Exception {
        ObjectProvider<MobileRelayClientService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(relay);
        when(relay.catalogAccountScope()).thenReturn("scope");
        when(repos.mainBranch()).thenReturn("refs/heads/master");
        when(repos.objectPointersAt(eq(7L), anyString(), eq(true))).thenReturn(List.of(ref));
        when(repos.objectPointerPaths(eq(7L), anyString(), eq(true), anyInt(), any())).thenReturn(List.of("证据/庭审录像.mp4"));
        when(repos.cloudWriteHeaders(anyLong(), anyString(), anyString(), anyString())).thenReturn(Map.of());
        LocalVersionObjectStore store = mock(LocalVersionObjectStore.class);
        when(store.open(eq(7L), anyString())).thenAnswer(c -> new ByteArrayInputStream(BYTES));
        when(repos.objects()).thenReturn(store);
        org.eclipse.jgit.lib.Repository repo = mock(org.eclipse.jgit.lib.Repository.class);
        org.eclipse.jgit.lib.RefDatabase refs = mock(org.eclipse.jgit.lib.RefDatabase.class);
        when(repo.getRefDatabase()).thenReturn(refs);
        when(refs.getRefsByPrefix(anyString())).thenReturn(List.of());
        when(repos.open(7L)).thenReturn(repo);
        sync = new ProjectObjectSyncService(repos, provider, new ObjectMapper());
        server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/git/5.git/awd-objects/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            String body;
            if (path.endsWith("/capabilities")) body = "{\"version\":1,\"partBytes\":33554432}";
            else if (path.contains("/parts/")) { exchange.getRequestBody().readAllBytes(); status = 409; body = refusal.get(); }
            else body = "{\"complete\":false,\"parts\":[]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        remote = "http://127.0.0.1:" + server.getAddress().getPort() + "/git/5.git";
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void consentRequiredByTheLibraryIsTheBackupDialog() {
        refusal.set("{\"code\":\"CONSENT_REQUIRED\",\"message\":\"x\"}");
        VersionException e = assertThrows(VersionException.class, () -> sync.upload(7L, remote, "u", "t"));
        assertEquals(VersionException.LARGE_FILES_NEED_BACKUP, e.getKind());
        assertTrue(e.getMessage().contains("庭审录像.mp4"), e.getMessage());
    }

    @Test
    void consentUnverifiedSaysTryAgainLater() {
        refusal.set("{\"code\":\"CONSENT_CHECK_UNAVAILABLE\",\"message\":\"暂时无法确认你的文件云端备份状态，请稍后再试\"}");
        VersionException e = assertThrows(VersionException.class, () -> sync.upload(7L, remote, "u", "t"));
        assertNotEquals(VersionException.LARGE_FILES_NEED_BACKUP, e.getKind());
        assertTrue(e.getMessage().contains("暂时无法确认你的文件云端备份状态"), e.getMessage());
    }
}
