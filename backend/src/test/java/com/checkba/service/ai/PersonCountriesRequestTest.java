// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.PlatformAiKey;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.HttpAccountTransport;
import com.checkba.service.site.SiteProfileService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a server sends the website with requests about a user's key, read from the wire (dev-board#2998). */
class PersonCountriesRequestTest {

    @TempDir
    Path dir;
    private HttpServer website;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AiRegionPolicy policy = AiRegionPolicy.withDefaults();
    private PlatformAiKeyService service;

    @BeforeEach
    void setUp() throws Exception {
        website = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        website.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst("X-AWD-Person-Country"));
            byte[] reply = ("{\"provider\":\"bailian\",\"apiKey\":\"awdai_synthetic\",\"baseUrl\":\"http://127.0.0.1:"
                    + website.getAddress().getPort() + "/api/account/ai/v1\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        website.start();
        PlatformAiKeyRepository keys = mock(PlatformAiKeyRepository.class);
        when(keys.findByUserId(anyLong())).thenReturn(Optional.empty());
        when(keys.save(any(PlatformAiKey.class))).thenAnswer(i -> i.getArgument(0));
        AccountService account = new AccountService(
                SiteProfileService.pinnedTo("http://127.0.0.1:" + website.getAddress().getPort()),
                dir.toString(), new HttpAccountTransport(), null);
        service = new PlatformAiKeyService(keys, mock(AccountBindingRepository.class), new PlatformAiKeyCipher("unit-test-secret", false), account);
        ReflectionTestUtils.setField(service, "regionPolicy", policy);
    }

    @AfterEach
    void stop() {
        website.stop(0);
    }

    @Test
    @DisplayName("a server always names the person's countries, \"unknown\" when it does not know them")
    void aServerNamesTheCountries() {
        policy.setLocalModeForTest(false);
        service.provision(1L, "awdk_synthetic");
        assertEquals(List.of("/api/account/ai-key unknown", "/api/account/ai-usage unknown"), requests);
    }

    @Test
    @DisplayName("a desktop speaks for itself")
    void aDesktopNamesNothing() {
        policy.setLocalModeForTest(true);
        service.provision(1L, "awdk_synthetic");
        assertEquals(List.of("/api/account/ai-key null", "/api/account/ai-usage null"), requests);
    }
}
