// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties.Provider;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiRouting;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/**
 * Whether the model that would answer runs on this computer (dev-board#3009). Three things must hold together: a channel
 * that goes to an address of the lawyer's own, a loopback address, and a model that Ollama itself lists as downloaded and
 * not as one of its cloud models. Whatever cannot be told counts as cloud.
 *
 * <p>Not seen from here: a service on this computer that passes everything on to somewhere else.
 */
@Service
public class LocalModelCheck {

    /** The model is not on this computer, or that cannot be told. */
    public static final class NotLocalException extends IllegalStateException {
        public NotLocalException() {
            super(AiFailureNotices.text(AiFailureNotices.LOCAL_ONLY_CHAT));
        }
    }

    /** Where a request would go; equal for two moments when nothing about it changed in between. */
    private record Route(Provider channel, String model, String baseUrl, Object account) {}

    private final ChatModelFactory models;
    private final OllamaProbeService ollama;
    private OwnAiRouting own;

    public LocalModelCheck(ChatModelFactory models, OllamaProbeService ollama) {
        this.models = models;
        this.ollama = ollama;
    }

    @Autowired(required = false)
    void setOwn(OwnAiRouting own) {
        this.own = own;
    }

    public boolean isLocal(String modelId) {
        return isLocal(route(modelId));
    }

    /**
     * Builds the model only when it runs on this computer. The route is read again afterwards: a setting changed in
     * between may have given a model of the other kind.
     */
    public <T> T require(String modelId, Supplier<T> build) {
        Route before = route(modelId);
        if (!isLocal(before)) throw new NotLocalException();
        T model = build.get();
        if (!before.equals(route(modelId))) throw new NotLocalException();
        return model;
    }

    /** For the lawyer's setup guide. */
    public enum Setup { READY, NO_SERVICE, NO_MODEL, NOT_CHOSEN }

    /** What is still missing before the default model of the chat is one on this computer. */
    public Setup setup() {
        if (isLocal((String) null)) return Setup.READY;
        String address = models.resolveOllamaBaseUrl();
        java.util.List<String> here = OwnAiProvider.isLocalAddress(address) ? ollama.modelsOnThisComputer(address) : null;
        if (here == null) return Setup.NO_SERVICE;
        return here.isEmpty() ? Setup.NO_MODEL : Setup.NOT_CHOSEN;
    }

    private boolean isLocal(Route route) {
        return route != null && OwnAiProvider.isLocalAddress(route.baseUrl()) && ollama.isOnThisComputer(route.baseUrl(), route.model());
    }

    /** Null for every channel that is a cloud service by itself. */
    private Route route(String modelId) {
        try {
            ChatModelFactory.ResolvedTarget target = models.resolveTarget(modelId, false);
            if (target.channel() == Provider.OLLAMA) {
                return new Route(target.channel(), target.modelId(), models.resolveOllamaBaseUrl(), null);
            }
            if (target.channel() != Provider.OWN_ACCOUNT || own == null
                    || own.activeProvider().orElse(null) != OwnAiProvider.CUSTOM) return null;
            Object account = own.accountState();
            return new Route(target.channel(), target.modelId(), own.connection().baseUrl(), account);
        } catch (RuntimeException unknown) {
            return null;
        }
    }
}
