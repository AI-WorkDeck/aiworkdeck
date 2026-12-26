// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.own.OwnAiException.Reason;
import dev.ai4j.openai4j.OpenAiHttpException;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OwnAiProviderAndExceptionTest {

    @Test
    void providerTableMatchesInterfaceContract() {
        assertEquals(List.of("deepseek", "claude", "openai", "openrouter", "custom", "chatgpt-plan", "claude-plan"),
                java.util.Arrays.stream(OwnAiProvider.values()).map(OwnAiProvider::id).toList());

        assertEquals("https://api.deepseek.com", OwnAiProvider.DEEPSEEK.defaultBaseUrl());
        assertEquals("deepseek-v4-pro", OwnAiProvider.DEEPSEEK.defaultModel());
        assertEquals("deepseek-flash", OwnAiProvider.DEEPSEEK.defaultAuxModel());
        assertFalse(OwnAiProvider.DEEPSEEK.supportsVision("deepseek-v4-pro"));
        assertTrue(OwnAiProvider.DEEPSEEK.supportsVision("deepseek-flash"));

        assertNull(OwnAiProvider.CLAUDE.defaultBaseUrl());
        assertEquals("claude-opus-5-6", OwnAiProvider.CLAUDE.defaultModel());
        assertEquals("claude-haiku-5-5", OwnAiProvider.CLAUDE.defaultAuxModel());
        assertTrue(OwnAiProvider.CLAUDE.supportsModel("claude-sonnet-5-6"));

        assertEquals("https://api.openai.com/v1", OwnAiProvider.OPENAI.defaultBaseUrl());
        assertEquals("gpt-6.2-sol", OwnAiProvider.OPENAI.defaultModel());
        assertEquals("gpt-6-luna", OwnAiProvider.OPENAI.defaultAuxModel());
        assertTrue(OwnAiProvider.OPENAI.supportsModel("gpt-6.3-astra"));
        assertTrue(OwnAiProvider.OPENAI.supportsModel("gpt-6.1-terra"));

        assertEquals("https://openrouter.ai/api/v1", OwnAiProvider.OPENROUTER.defaultBaseUrl());
        assertEquals("deepseek/deepseek-v4-pro", OwnAiProvider.OPENROUTER.defaultModel());
        assertEquals("qwen/qwen3.7-flash", OwnAiProvider.OPENROUTER.defaultAuxModel());
        assertEquals(AllowedModels.values().length, OwnAiProvider.OPENROUTER.models().size());

        assertNull(OwnAiProvider.CUSTOM.defaultBaseUrl());
        assertTrue(OwnAiProvider.CUSTOM.models().isEmpty());
        assertTrue(OwnAiProvider.CUSTOM.supportsModel("any-local-model:7b"));
        assertFalse(OwnAiProvider.CUSTOM.supportsModel("  "));

        assertTrue(OwnAiProvider.isLocalAddress("http://localhost:11434/v1"));
        assertTrue(OwnAiProvider.isLocalAddress("http://127.0.0.1:8080/v1"));
        assertTrue(OwnAiProvider.isLocalAddress("http://[::1]:11434/v1"));
        assertFalse(OwnAiProvider.isLocalAddress("https://api.example.com/v1"));
    }

    @Test
    void httpStatusCodesMapToExpectedReasons() {
        String leakedKey = "sk-live-SUPER-SECRET-KEY-9999";

        OwnAiException e401 = OwnAiException.fromHttp(OwnAiProvider.DEEPSEEK, 401,
                "{\"error\":{\"message\":\"Incorrect API key provided: " + leakedKey + "\"}}");
        assertEquals(Reason.INVALID_KEY, e401.reason());
        assertFalse(e401.getMessage().contains(leakedKey));
        assertFalse(e401.toString().contains(leakedKey));

        assertEquals(Reason.NO_BALANCE, OwnAiException.fromHttp(OwnAiProvider.DEEPSEEK, 402, "Insufficient Balance").reason());
        assertEquals(Reason.NO_BALANCE, OwnAiException.fromHttp(OwnAiProvider.OPENAI, 429,
                "{\"error\":{\"code\":\"insufficient_quota\",\"message\":\"You exceeded your current quota\"}}").reason());
        assertEquals(Reason.NO_BALANCE, OwnAiException.fromHttp(OwnAiProvider.CLAUDE, 400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Your credit balance is too low\"}}").reason());

        assertEquals(Reason.RATE_LIMITED, OwnAiException.fromHttp(OwnAiProvider.OPENAI, 429,
                "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Too many requests\"}}").reason());

        assertEquals(Reason.REGION, OwnAiException.fromHttp(OwnAiProvider.OPENAI, 403,
                "{\"error\":{\"code\":\"unsupported_country_region_territory\"}}").reason());
        assertEquals(Reason.NO_ACCESS, OwnAiException.fromHttp(OwnAiProvider.CLAUDE, 403,
                "{\"error\":{\"type\":\"permission_error\"}}").reason());

        assertEquals(Reason.MODEL_UNAVAILABLE, OwnAiException.fromHttp(OwnAiProvider.OPENROUTER, 404,
                "{\"error\":{\"message\":\"No endpoints found\"}}").reason());
        assertEquals(Reason.CONTEXT, OwnAiException.fromHttp(OwnAiProvider.CLAUDE, 400,
                "{\"error\":{\"message\":\"prompt is too long: 250000 tokens\"}}").reason());
        assertEquals(Reason.CONTEXT, OwnAiException.fromHttp(OwnAiProvider.OPENAI, 413, "too large").reason());

        assertEquals(Reason.BUSY, OwnAiException.fromHttp(OwnAiProvider.OPENAI, 500, "internal").reason());
        assertEquals(Reason.BUSY, OwnAiException.fromHttp(OwnAiProvider.DEEPSEEK, 503, "unavailable").reason());
        assertEquals(Reason.BUSY, OwnAiException.fromHttp(OwnAiProvider.CLAUDE, 529,
                "{\"error\":{\"type\":\"overloaded_error\"}}").reason());
    }

    @Test
    void http200WithEmbeddedErrorClassifiesCorrectly() {
        OwnAiException rate = OwnAiException.fromStreamErrorPayload(OwnAiProvider.OPENROUTER,
                "{\"error\":{\"code\":429,\"message\":\"Rate limit exceeded for key sk-secret-abc\"}}");
        assertEquals(Reason.RATE_LIMITED, rate.reason());
        assertFalse(rate.getMessage().contains("sk-secret-abc"));

        OwnAiException overloaded = OwnAiException.fromStreamErrorPayload(OwnAiProvider.CLAUDE,
                "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}");
        assertEquals(Reason.BUSY, overloaded.reason());

        OwnAiException balance = OwnAiException.fromStreamErrorPayload(OwnAiProvider.DEEPSEEK,
                "{\"error\":{\"code\":402,\"message\":\"Insufficient Balance\"}}");
        assertEquals(Reason.NO_BALANCE, balance.reason());
    }

    @Test
    void networkErrorsMapToUnreachableWhileTimeoutMapsToBusyAndCancelAndEmptyPassThroughUnwrapped() {
        for (Throwable net : List.of(
                new UnknownHostException("api.openai.com"),
                new ConnectException("Connection refused"),
                new SSLHandshakeException("handshake failed"))) {
            Throwable translated = OwnAiException.translate(OwnAiProvider.OPENAI, net);
            assertInstanceOf(OwnAiException.class, translated);
            assertEquals(Reason.UNREACHABLE, ((OwnAiException) translated).reason());
            assertNull(translated.getCause());
        }

        Throwable timeoutTranslated = OwnAiException.translate(OwnAiProvider.OPENAI,
                new SocketTimeoutException("Read timed out"));
        assertInstanceOf(OwnAiException.class, timeoutTranslated);
        assertEquals(Reason.BUSY, ((OwnAiException) timeoutTranslated).reason());
        assertNull(timeoutTranslated.getCause());

        Throwable httpTranslated = OwnAiException.translate(OwnAiProvider.DEEPSEEK,
                new OpenAiHttpException(401, "bad key sk-leak-123"));
        assertInstanceOf(OwnAiException.class, httpTranslated);
        assertEquals(Reason.INVALID_KEY, ((OwnAiException) httpTranslated).reason());
        assertFalse(httpTranslated.getMessage().contains("sk-leak-123"));

        IOException canceled = new IOException("Canceled");
        assertSame(canceled, OwnAiException.translate(OwnAiProvider.OPENAI, canceled));

        var empty = new OpenRouterStreamingChatModel.EmptyResponseException(new TokenUsage(10, 0));
        assertSame(empty, OwnAiException.translate(OwnAiProvider.CLAUDE, empty));
    }

    @Test
    void messagesFollowFormatAndNeverContainForbiddenPhrasesOrSecrets() {
        for (OwnAiProvider provider : OwnAiProvider.values()) {
            for (Reason reason : Reason.values()) {
                OwnAiException ex = new OwnAiException(provider, reason);
                String msg = ex.getMessage();
                assertTrue(msg.startsWith("AI_OWN_ACCOUNT:" + provider.id() + ":" + reason.code() + ": "),
                        "Unexpected format: " + msg);
                assertFalse(msg.contains("登录"), "Must not mention 登录: " + msg);
                assertFalse(msg.contains("未授权"), "Must not mention 未授权: " + msg);
                assertFalse(msg.contains("请先"), "Must not mention 请先: " + msg);
                assertNull(ex.getCause());
            }
        }
    }
}
