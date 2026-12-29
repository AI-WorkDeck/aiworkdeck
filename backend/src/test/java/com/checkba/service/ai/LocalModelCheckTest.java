// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Local means: a channel of its own, an address of this computer, and a model that runs here (dev-board#3009). */
class LocalModelCheckTest {

    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final OllamaProbeService ollama = mock(OllamaProbeService.class);
    private final LocalModelCheck check = new LocalModelCheck(models, ollama);

    @BeforeEach
    void setUp() {
        when(ollama.isOnThisComputer(any(), eq("qwen3:8b"))).thenReturn(true);
        target(Provider.OLLAMA, "qwen3:8b", "http://localhost:11434");
    }

    private void target(Provider channel, String model, String ollamaAddress) {
        when(models.resolveTarget(any(), anyBoolean())).thenReturn(new ChatModelFactory.ResolvedTarget(channel, model));
        when(models.resolveOllamaBaseUrl()).thenReturn(ollamaAddress);
    }

    @Test
    void allThreeMustHold() {
        for (String here : List.of("http://localhost:11434", "http://127.0.0.1:11434", "http://[::1]:11434")) {
            target(Provider.OLLAMA, "qwen3:8b", here);
            assertTrue(check.isLocal("m"), here);
        }
        for (String away : List.of("http://192.168.1.20:11434", "http://0.0.0.0:11434", "http://ollama.internal:11434",
                "http://localhost.example.com:11434", "http://localhost@example.com", "")) {
            target(Provider.OLLAMA, "qwen3:8b", away);
            assertFalse(check.isLocal("m"), away);
        }
        target(Provider.OLLAMA, "gpt-oss:20b-cloud", "http://localhost:11434");
        assertFalse(check.isLocal("m"));
        for (Provider channel : Provider.values()) {
            if (channel == Provider.OLLAMA) continue;
            target(channel, "qwen3:8b", "http://localhost:11434");
            assertFalse(check.isLocal("m"), channel.name());
        }
        when(models.resolveTarget(any(), anyBoolean())).thenThrow(new IllegalStateException("not configured"));
        assertFalse(check.isLocal("m"));
    }

    @Test
    void aModelChangedWhileItIsBuiltIsRefused() {
        assertEquals("model", check.require("m", () -> "model"));
        assertThrows(LocalModelCheck.NotLocalException.class, () -> check.require("m", () -> {
            target(Provider.OLLAMA, "gpt-oss:20b-cloud", "http://localhost:11434");
            return "model";
        }));
        assertThrows(LocalModelCheck.NotLocalException.class, () -> check.require("m", () -> fail("must not be built")));
    }

    @Test
    void theSetupGuideNamesTheOneStepThatIsMissing() {
        assertEquals(LocalModelCheck.Setup.READY, check.setup());
        target(Provider.OPENROUTER, "x", "http://localhost:11434");
        when(ollama.modelsOnThisComputer(any())).thenReturn(null);
        assertEquals(LocalModelCheck.Setup.NO_SERVICE, check.setup());
        when(ollama.modelsOnThisComputer(any())).thenReturn(List.of());
        assertEquals(LocalModelCheck.Setup.NO_MODEL, check.setup());
        when(ollama.modelsOnThisComputer(any())).thenReturn(List.of("qwen3:8b"));
        assertEquals(LocalModelCheck.Setup.NOT_CHOSEN, check.setup());
        target(Provider.OPENROUTER, "x", "http://192.168.1.20:11434");
        assertEquals(LocalModelCheck.Setup.NO_SERVICE, check.setup());
    }
}
