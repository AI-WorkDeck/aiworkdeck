// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONObject;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class PptxServiceClientRefineOutlineTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private PptxServiceClient client;
    private final List<String> receivedBodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/projects/proj-1/refine/outline", exchange -> {
            receivedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"success\":true,\"data\":{\"pages\":[{\"title\":\"Updated\"}]}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        client = new PptxServiceClient();
        client.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        client.setTimeoutSeconds(5);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void refineOutlineCarriesCurrentAccountModelConfigEveryTimeAndSwitchesCleanly() throws Exception {
        PptxServiceClient.ModelConfig accountA = new PptxServiceClient.ModelConfig();
        accountA.setProvider("openai");
        accountA.setApiKey("sk-account-A-fake");
        accountA.setApiBase("https://api.deepseek.com");
        accountA.setTextModel("deepseek-v4-pro");
        accountA.setImageModel("deepseek-flash");

        PptxServiceClient.ModelConfig accountB = new PptxServiceClient.ModelConfig();
        accountB.setProvider("openai");
        accountB.setApiKey("sk-account-B-fake");
        accountB.setApiBase("https://openrouter.ai/api/v1");
        accountB.setTextModel("deepseek/deepseek-v4-pro");
        accountB.setImageModel("qwen/qwen3.7-flash");

        JSONObject r1 = client.refineOutline("proj-1", "增加一页风险提示", "zh", accountA);
        assertNotNull(r1);
        JSONObject r2 = client.refineOutline("proj-1", "精简第二页", "zh", accountB);
        assertNotNull(r2);

        assertEquals(2, receivedBodies.size());
        JsonNode req1 = JSON.readTree(receivedBodies.get(0));
        assertEquals("sk-account-A-fake", req1.path("model_config").path("api_key").asText());
        assertEquals("https://api.deepseek.com", req1.path("model_config").path("api_base").asText());
        assertEquals("deepseek-v4-pro", req1.path("model_config").path("text_model").asText());

        JsonNode req2 = JSON.readTree(receivedBodies.get(1));
        assertEquals("sk-account-B-fake", req2.path("model_config").path("api_key").asText());
        assertEquals("https://openrouter.ai/api/v1", req2.path("model_config").path("api_base").asText());
        assertEquals("deepseek/deepseek-v4-pro", req2.path("model_config").path("text_model").asText());
    }
}
