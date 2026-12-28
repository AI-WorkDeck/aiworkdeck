// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages the user's selected own-AI provider and per-provider model choices in {@code system_setting}.
 *
 * <p>Only stores non-secret preferences ({@code ai.own.active}, {@code ai.own.<provider>.model},
 * {@code ai.own.<provider>.auxModel}). API keys live strictly in {@link OwnAiAccounts} (memory only).
 */
@Service
public class OwnAiSelection {

    public static final String KEY_ACTIVE = "ai.own.active";

    public static final String REASON_UNKNOWN_PROVIDER = "unknown_provider";
    public static final String REASON_NO_KEY = "no_key";
    public static final String REASON_NOT_READY = "not_ready";
    public static final String REASON_INVALID_MODEL = "invalid_model";
    public static final String REASON_MODEL_REQUIRED = "model_required";

    private static final int MAX_MODEL_LENGTH = 256;

    public static final class SelectionException extends RuntimeException {
        private final String reason;

        public SelectionException(String reason, String message) {
            super(message, null);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    public record AccountView(String model, String auxModel, boolean askOnly,
                              List<OwnAiProvider.ModelOption> models) {
    }

    public record Snapshot(
            String active,
            boolean ready,
            Map<String, AccountView> accounts,
            @JsonInclude(JsonInclude.Include.NON_NULL) String activeProblem) {
        public Snapshot(String active, boolean ready, Map<String, AccountView> accounts) {
            this(active, ready, accounts, null);
        }
    }

    private final OwnAiAccounts accounts;
    private final SystemSettingService settings;
    private final boolean localMode;
    private final AtomicLong activeChangeVersion = new AtomicLong(0);
    private final CopyOnWriteArrayList<Runnable> activeChangeListeners = new CopyOnWriteArrayList<>();

    @Autowired
    public OwnAiSelection(OwnAiAccounts accounts,
                          SystemSettingService settings,
                          @Value("${security.local-mode:false}") boolean localMode) {
        this.accounts = accounts;
        this.settings = settings;
        this.localMode = localMode;
    }

    public void addActiveChangeListener(Runnable listener) {
        if (listener != null) {
            activeChangeListeners.add(listener);
        }
    }

    /** Monotonically increases only when {@code ai.own.active} changes to a different value. */
    public long activeChangeVersion() {
        return activeChangeVersion.get();
    }

    private void fireActiveChangeListeners() {
        for (Runnable listener : activeChangeListeners) {
            listener.run();
        }
    }

    public static String modelKey(OwnAiProvider provider) {
        return "ai.own." + provider.id() + ".model";
    }

    public static String auxModelKey(OwnAiProvider provider) {
        return "ai.own." + provider.id() + ".auxModel";
    }

    public boolean isLocalMode() {
        return localMode;
    }

    /**
     * Raw trimmed value of {@code ai.own.active} in local mode, or empty string when using official AI
     * (or in server mode). Non-blank values include provider IDs unrecognized by this version.
     */
    public String rawActive() {
        if (!localMode) return "";
        return clean(settings.get(KEY_ACTIVE, ""));
    }

    /**
     * True whenever a personal AI account is selected — including when {@code ai.own.active} holds a
     * provider ID unrecognized by this version (must never silently fall back to official AI).
     */
    public boolean isActive() {
        return !rawActive().isEmpty();
    }

    /** True when {@code ai.own.active} is non-blank but unrecognized by this version. */
    public boolean hasUnknownActive() {
        String raw = rawActive();
        return !raw.isEmpty() && OwnAiProvider.fromId(raw).isEmpty();
    }

    /**
     * Currently active known own-AI provider, or empty when using official AI, in server mode,
     * or when the stored provider ID is unknown (check {@link #isActive()} / {@link #hasUnknownActive()}).
     * Never silently clears itself when the key disappears; callers fail explicitly with {@code no_key}.
     */
    public Optional<OwnAiProvider> activeProvider() {
        String raw = rawActive();
        if (raw.isEmpty()) return Optional.empty();
        return OwnAiProvider.fromId(raw);
    }

    public String modelOf(OwnAiProvider provider) {
        String stored = clean(settings.get(modelKey(provider), ""));
        if (!stored.isEmpty() && provider.supportsModel(stored)) {
            return provider.canonicalModelId(stored);
        }
        return provider.defaultModel();
    }

    public String auxModelOf(OwnAiProvider provider) {
        String stored = clean(settings.get(auxModelKey(provider), ""));
        if (!stored.isEmpty() && provider.supportsModel(stored)) {
            return provider.canonicalModelId(stored);
        }
        if (provider == OwnAiProvider.CUSTOM) {
            return modelOf(OwnAiProvider.CUSTOM);
        }
        return provider.defaultAuxModel();
    }

    public boolean askOnly(OwnAiProvider provider) {
        if (provider != OwnAiProvider.CUSTOM) return false;
        return accounts.find(OwnAiProvider.CUSTOM.id())
                .map(a -> OwnAiProvider.isLocalAddress(a.baseUrl()))
                .orElse(false);
    }

    public boolean hasUsableAccount(OwnAiProvider provider) {
        Optional<OwnAiAccounts.Account> opt = accounts.find(provider.id());
        if (opt.isEmpty()) return false;
        OwnAiAccounts.Account acc = opt.get();
        if (provider == OwnAiProvider.CUSTOM) {
            if (acc.baseUrl() == null || acc.baseUrl().isBlank()) return false;
            return OwnAiProvider.isLocalAddress(acc.baseUrl())
                    || (acc.apiKey() != null && !acc.apiKey().isBlank());
        }
        return acc.apiKey() != null && !acc.apiKey().isBlank();
    }

    public Snapshot snapshot() {
        Map<String, AccountView> views = new LinkedHashMap<>();
        for (OwnAiProvider p : OwnAiProvider.values()) {
            views.put(p.id(), new AccountView(
                    modelOf(p),
                    auxModelOf(p),
                    askOnly(p),
                    p.models()
            ));
        }
        String raw = rawActive();
        if (raw.isEmpty()) {
            return new Snapshot(null, accounts.received(), views, null);
        }
        Optional<OwnAiProvider> known = OwnAiProvider.fromId(raw);
        if (known.isPresent()) {
            return new Snapshot(known.get().id(), accounts.received(), views, null);
        }
        return new Snapshot(raw, accounts.received(), views, REASON_UNKNOWN_PROVIDER);
    }

    public Snapshot setActive(String rawProvider) {
        String previous = clean(settings.get(KEY_ACTIVE, ""));
        final String nextActive;
        if (rawProvider == null || rawProvider.isBlank()) {
            nextActive = "";
        } else {
            OwnAiProvider provider = OwnAiProvider.fromId(rawProvider).orElseThrow(() ->
                    new SelectionException(REASON_UNKNOWN_PROVIDER,
                            LangText.of("不支持的 AI 账户类型", "Unsupported AI provider")));
            if (!accounts.received()) {
                throw new SelectionException(REASON_NOT_READY,
                        LangText.of("个人 AI 账户正在准备中，请稍后重试", "Your AI accounts are still loading; retry shortly"));
            }
            if (!hasUsableAccount(provider)) {
                throw new SelectionException(REASON_NO_KEY,
                        LangText.of("尚未保存该账户密钥，保存后再切换", "No saved API key for this provider"));
            }
            if (provider == OwnAiProvider.CUSTOM && modelOf(OwnAiProvider.CUSTOM).isBlank()) {
                throw new SelectionException(REASON_MODEL_REQUIRED,
                        LangText.of("请先填写自定义服务的模型名称", "Enter a model name for the custom service"));
            }
            nextActive = provider.id();
        }
        if (!nextActive.equals(previous)) {
            // Revoke BEFORE publishing new active provider, then publish, then revoke again.
            fireActiveChangeListeners();
            settings.set(KEY_ACTIVE, nextActive);
            activeChangeVersion.incrementAndGet();
            fireActiveChangeListeners();
        } else {
            settings.set(KEY_ACTIVE, nextActive);
        }
        return snapshot();
    }

    public Snapshot setModels(String rawProvider, String rawModel, String rawAuxModel) {
        OwnAiProvider provider = OwnAiProvider.fromId(rawProvider).orElseThrow(() ->
                new SelectionException(REASON_UNKNOWN_PROVIDER,
                        LangText.of("不支持的 AI 账户类型", "Unsupported AI provider")));

        String model = clean(rawModel);
        String auxModel = clean(rawAuxModel);

        if (model.isEmpty()) {
            throw new SelectionException(REASON_MODEL_REQUIRED,
                    LangText.of("模型名称不能为空", "Model name is required"));
        }
        if (!isValidModelName(provider, model)) {
            throw new SelectionException(REASON_INVALID_MODEL,
                    LangText.of("所选主模型不可用", "Selected model is not supported for this provider"));
        }
        if (!auxModel.isEmpty() && !isValidModelName(provider, auxModel)) {
            throw new SelectionException(REASON_INVALID_MODEL,
                    LangText.of("所选辅助模型不可用", "Selected auxiliary model is not supported for this provider"));
        }

        String canonicalModel = provider.canonicalModelId(model);
        String canonicalAux = auxModel.isEmpty() ? "" : provider.canonicalModelId(auxModel);
        settings.set(modelKey(provider), canonicalModel);
        settings.set(auxModelKey(provider), canonicalAux);
        return snapshot();
    }

    private static boolean isValidModelName(OwnAiProvider provider, String model) {
        if (model.length() > MAX_MODEL_LENGTH) return false;
        for (int i = 0; i < model.length(); i++) {
            char c = model.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
        }
        return provider.supportsModel(model);
    }

    private static String clean(String v) {
        return v == null ? "" : v.trim();
    }
}
