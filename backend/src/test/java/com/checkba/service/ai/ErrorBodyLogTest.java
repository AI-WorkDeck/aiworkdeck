// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.CapturedLogs;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.checkba.util.CapturedLogs.ENGLISH;
import static com.checkba.util.CapturedLogs.MARK;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 后台模型调用与编辑器报错：第三方库与我们自己的日志里都没有报错正文，类别、状态码、模型名还在。 */
class ErrorBodyLogTest {

    /** 装上随包 application.yml 的日志级别（第三方库的开关写在那里）。 */
    @BeforeAll
    static void shippedLogLevels() {
        new SpringApplicationBuilder(Object.class).web(WebApplicationType.NONE).run("--spring.main.banner-mode=off").close();
    }

    private static void refused(int status, Function<String, ChatLanguageModel> model, String... kept) throws Exception {
        byte[] body = ("{\"error\":{\"code\":\"invalid_request\",\"message\":\"cannot use: " + MARK + " " + ENGLISH + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(status, body.length);
            try (var out = ex.getResponseBody()) { out.write(body); }
        });
        server.start();
        try (CapturedLogs logs = new CapturedLogs("ROOT")) {
            ChatLanguageModel m = DsmlSafeChatModel.of(model.apply("http://127.0.0.1:" + server.getAddress().getPort()), "test/model");
            assertThrows(RuntimeException.class, () -> m.generate(List.of(UserMessage.from(MARK + " " + ENGLISH))));
            logs.assertClean(kept);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRetriedBackgroundCallNeverLogsTheBody() throws Exception {
        refused(400, url -> OpenAiChatModel.builder().apiKey("sk-test").baseUrl(url).modelName("test/model").timeout(Duration.ofSeconds(5)).build(),
                "Background model call failed: model=test/model kind=FATAL", "HTTP 400 code=invalid_request");
    }

    @Test
    void anOllamaFailureKeepsItsStatusCode() throws Exception {
        refused(404, url -> OllamaChatModel.builder().baseUrl(url).modelName("test/model").timeout(Duration.ofSeconds(5)).build(),
                "Background model call failed: model=test/model kind=", "(status code: 404)");
    }

    /** 编辑器返回解析不了时，回给模型的话带着正文开头；日志只有类别与长度。 */
    @Test
    void anUnreadableEditorReplyIsLoggedByKindAndLength() {
        for (var c : Map.of("第一条 " + MARK + "，" + ENGLISH, "unparseable reply [", "{\"error\":\"" + MARK + "\"}", "editor error [" + MARK.length() + " chars]",
                "{}", "no paragraphs [").entrySet()) {
            try (CapturedLogs logs = new CapturedLogs("com.checkba")) {
                new PostWriteCheck().beforeTool("doc_replace_at_anchor", 1L, (action, params) -> c.getKey());
                logs.assertClean("[PostWriteVerify] baseline unavailable: " + c.getValue());
            }
        }
    }

    @Test
    void theEditorCallItselfFailingIsLoggedWithoutItsMessage() {
        try (CapturedLogs logs = new CapturedLogs("com.checkba")) {
            new PostWriteCheck().beforeTool("doc_replace_at_anchor", 1L, (action, params) -> { throw new IllegalStateException(MARK); });
            logs.assertClean("get_document_text failed", "IllegalStateException");
        }
    }
}
