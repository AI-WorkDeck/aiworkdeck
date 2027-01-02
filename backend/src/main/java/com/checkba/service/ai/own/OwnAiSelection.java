// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.own.plan.CodexAppServer;
import com.checkba.service.ai.own.plan.PlanErrorReason;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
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
    public static final String KEY_PLAN_AUTOCOMPLETE = "ai.own.plan.autocomplete.enabled";

    public static final String REASON_UNKNOWN_PROVIDER = "unknown_provider";
    public static final String REASON_NO_KEY = "no_key";
    public static final String REASON_NOT_READY = "not_ready";
    public static final String REASON_INVALID_MODEL = "invalid_model";
    public static final String REASON_MODEL_REQUIRED = "model_required";
    public static final String REASON_NOT_INSTALLED = "not_installed";
    public static final String REASON_OUTDATED = "outdated";
    public static final String REASON_SIGNED_OUT = "signed_out";
    public static final String REASON_BROKEN = "broken";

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

    public record AccountView(
            String model,
            String auxModel,
            boolean askOnly,
            List<OwnAiProvider.ModelOption> models,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean usageLimited,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long usageLimitResetAt) {
        public AccountView(String model, String auxModel, boolean askOnly,
                           List<OwnAiProvider.ModelOption> models) {
            this(model, auxModel, askOnly, models, null, null);
        }
    }

    public record Snapshot(
            String active,
            boolean ready,
            Map<String, AccountView> accounts,
            @JsonInclude(JsonInclude.Include.NON_NULL) String activeProblem,
            boolean planAutocompleteEnabled) {
        public Snapshot(String active, boolean ready, Map<String, AccountView> accounts) {
            this(active, ready, accounts, null, false);
        }

        public Snapshot(String active, boolean ready, Map<String, AccountView> accounts, String activeProblem) {
            this(active, ready, accounts, activeProblem, false);
        }
    }

    private final OwnAiAccounts accounts;
    private final SystemSettingService settings;
    private final boolean localMode;
    private final PlanPrograms planPrograms;
    private final CodexAppServer codexAppServer;
    private volatile CodexAppServer.ModelCatalog cachedCodexCatalog;
    private final AtomicLong activeChangeVersion = new AtomicLong(0);
    private final CopyOnWriteArrayList<Runnable> activeChangeListeners = new CopyOnWriteArrayList<>();

    public OwnAiSelection(OwnAiAccounts accounts,
                          SystemSettingService settings,
                          boolean localMode) {
        this(accounts, settings, localMode, null, null);
    }

    @Autowired
    public OwnAiSelection(OwnAiAccounts accounts,
                          SystemSettingService settings,
                          @Value("${security.local-mode:false}") boolean localMode,
                          @Autowired(required = false) PlanPrograms planPrograms,
                          @Autowired(required = false) CodexAppServer codexAppServer) {
        this.accounts = accounts;
        this.settings = settings;
        this.localMode = localMode;
        this.planPrograms = planPrograms;
        this.codexAppServer = codexAppServer;
        if (this.planPrograms != null) {
            this.planPrograms.addChangeListener(p -> {
                if (p == PlanProvider.CHATGPT_PLAN) {
                    this.cachedCodexCatalog = null;
                }
            });
        }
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
     * Global (non-conversation-scoped) trimmed value of {@code ai.own.active} in local mode,
     * or empty string when using official AI (or in server mode).
     */
    public String globalRawActive() {
        if (!localMode) return "";
        return clean(settings.get(KEY_ACTIVE, ""));
    }

    /**
     * Raw trimmed active own-AI provider ID in local mode, honoring any per-conversation
     * {@link OwnAiConversationScope} override before falling back to global {@code ai.own.active}.
     * Non-blank values include provider IDs unrecognized by this version (fail-closed).
     */
    public String rawActive() {
        if (!localMode) return "";
        OwnAiConversationScope.Binding scoped = OwnAiConversationScope.current();
        if (scoped != null) {
            return scoped.isOfficial() ? "" : scoped.providerId();
        }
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

    public boolean isPlanAutocompleteEnabled() {
        return "true".equalsIgnoreCase(clean(settings.get(KEY_PLAN_AUTOCOMPLETE, "false")));
    }

    public Snapshot setPlanAutocompleteEnabled(boolean enabled) {
        settings.set(KEY_PLAN_AUTOCOMPLETE, enabled ? "true" : "false");
        return snapshot();
    }

    public List<OwnAiProvider.ModelOption> modelsFor(OwnAiProvider provider) {
        if (provider == OwnAiProvider.CHATGPT_PLAN) {
            CodexAppServer.ModelCatalog cat = resolveCodexCatalog();
            return cat != null ? cat.models() : List.of();
        }
        return provider.models();
    }

    public String modelOf(OwnAiProvider provider) {
        String stored = clean(settings.get(modelKey(provider), ""));
        if (provider == OwnAiProvider.CHATGPT_PLAN) {
            CodexAppServer.ModelCatalog cat = resolveCodexCatalog();
            if (!stored.isEmpty()) {
                if (cat == null || cat.models().isEmpty()
                        || cat.models().stream().anyMatch(m -> m.id().equals(stored))) {
                    return stored;
                }
            }
            if (cat != null && cat.defaultModelId() != null && !cat.defaultModelId().isBlank()) {
                return cat.defaultModelId();
            }
            return "";
        }
        if (!stored.isEmpty() && provider.supportsModel(stored)) {
            return provider.canonicalModelId(stored);
        }
        return provider.defaultModel();
    }

    public String auxModelOf(OwnAiProvider provider) {
        String stored = clean(settings.get(auxModelKey(provider), ""));
        if (provider == OwnAiProvider.CHATGPT_PLAN) {
            CodexAppServer.ModelCatalog cat = resolveCodexCatalog();
            if (!stored.isEmpty()) {
                if (cat == null || cat.models().isEmpty()
                        || cat.models().stream().anyMatch(m -> m.id().equals(stored))) {
                    return stored;
                }
            }
            if (cat != null && cat.models().stream().anyMatch(m -> "gpt-6-luna".equals(m.id()))) {
                return "gpt-6-luna";
            }
            return modelOf(OwnAiProvider.CHATGPT_PLAN);
        }
        if (!stored.isEmpty() && provider.supportsModel(stored)) {
            return provider.canonicalModelId(stored);
        }
        if (provider == OwnAiProvider.CUSTOM) {
            return modelOf(OwnAiProvider.CUSTOM);
        }
        return provider.defaultAuxModel();
    }

    private CodexAppServer.ModelCatalog resolveCodexCatalog() {
        CodexAppServer.ModelCatalog existing = this.cachedCodexCatalog;
        if (existing != null) return existing;
        if (codexAppServer == null || planPrograms == null) return null;
        if (planPrograms.unusableReason(PlanProvider.CHATGPT_PLAN).isPresent()) return null;
        try {
            CodexAppServer.ModelCatalog fetched = codexAppServer.listModels();
            if (fetched != null && !fetched.models().isEmpty()) {
                this.cachedCodexCatalog = fetched;
                return fetched;
            }
        } catch (RuntimeException ignored) {
            // Never crash settings snapshot if Codex CLI fails during model discovery
        }
        return null;
    }

    public boolean askOnly(OwnAiProvider provider) {
        if (provider != OwnAiProvider.CUSTOM) return false;
        return accounts.find(OwnAiProvider.CUSTOM.id())
                .map(a -> OwnAiProvider.isLocalAddress(a.baseUrl()))
                .orElse(false);
    }

    public boolean hasUsableAccount(OwnAiProvider provider) {
        if (provider.isPlan()) {
            if (planPrograms == null) return false;
            return provider.toPlanProvider()
                    .map(pp -> planPrograms.unusableReason(pp).isEmpty())
                    .orElse(false);
        }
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
            Boolean usageLimited = null;
            Long usageLimitResetAt = null;
            if (p.isPlan()) {
                PlanPrograms.UsageLimitStatus status = planPrograms == null
                        ? PlanPrograms.UsageLimitStatus.NONE
                        : p.toPlanProvider()
                                .map(planPrograms::usageLimitOf)
                                .orElse(PlanPrograms.UsageLimitStatus.NONE);
                usageLimited = status.limited();
                usageLimitResetAt = status.limited() ? status.resetAtEpochSeconds() : null;
            }
            views.put(p.id(), new AccountView(
                    modelOf(p),
                    auxModelOf(p),
                    askOnly(p),
                    modelsFor(p),
                    usageLimited,
                    usageLimitResetAt
            ));
        }
        boolean ready = accounts.received() || (planPrograms != null && planPrograms.received());
        boolean planAuto = isPlanAutocompleteEnabled();
        String raw = rawActive();
        if (raw.isEmpty()) {
            return new Snapshot(null, ready, views, null, planAuto);
        }
        Optional<OwnAiProvider> known = OwnAiProvider.fromId(raw);
        if (known.isPresent()) {
            return new Snapshot(known.get().id(), ready, views, null, planAuto);
        }
        return new Snapshot(raw, ready, views, REASON_UNKNOWN_PROVIDER, planAuto);
    }

    /**
     * Validates that {@code rawProvider} (null/blank for Official AI, or a known own-AI provider ID)
     * is currently selectable and ready under #3216 M1 fail-closed rules.
     *
     * @return {@code ""} for Official AI, or the canonical provider ID
     */
    public String validateSelectable(String rawProvider) {
        if (rawProvider == null || rawProvider.isBlank()) {
            return "";
        }
        OwnAiProvider provider = OwnAiProvider.fromId(rawProvider).orElseThrow(() ->
                new SelectionException(REASON_UNKNOWN_PROVIDER,
                        LangText.of("不支持的 AI 账户类型", "Unsupported AI provider")));
        if (provider.isPlan()) {
            PlanProvider pp = provider.toPlanProvider().orElseThrow();
            if (planPrograms == null || !planPrograms.received()) {
                throw new SelectionException(REASON_NOT_READY,
                        LangText.of("个人 AI 套餐正在准备中，稍后重试", "Your AI plans are still loading; retry shortly"));
            }
            Optional<PlanErrorReason> problem = planPrograms.unusableReason(pp);
            if (problem.isPresent()) {
                throw selectionExceptionForPlan(problem.get());
            }
            return provider.id();
        }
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
        return provider.id();
    }

    /**
     * Non-throwing fail-closed usability check for a stored provider ID.
     * Returns {@code null} when usable (or while still loading), or a reason code such as
     * {@code unknown_provider}, {@code signed_out}, {@code not_installed}, {@code outdated},
     * {@code broken}, {@code no_key}, or {@code model_required}.
     */
    public String unusableReasonForProvider(String rawProvider) {
        String trimmed = clean(rawProvider);
        if (trimmed.isEmpty()) return null;
        Optional<OwnAiProvider> known = OwnAiProvider.fromId(trimmed);
        if (known.isEmpty()) return REASON_UNKNOWN_PROVIDER;
        OwnAiProvider provider = known.get();
        if (provider.isPlan()) {
            if (planPrograms == null || !planPrograms.received()) return null;
            PlanProvider pp = provider.toPlanProvider().orElse(null);
            if (pp == null) return REASON_UNKNOWN_PROVIDER;
            return planPrograms.unusableReason(pp).map(r -> switch (r) {
                case NOT_READY -> REASON_NOT_READY;
                case NOT_INSTALLED -> REASON_NOT_INSTALLED;
                case OUTDATED -> REASON_OUTDATED;
                case SIGNED_OUT -> REASON_SIGNED_OUT;
                default -> REASON_BROKEN;
            }).orElse(null);
        }
        if (!accounts.received()) return null;
        if (!hasUsableAccount(provider)) return REASON_NO_KEY;
        if (provider == OwnAiProvider.CUSTOM && modelOf(OwnAiProvider.CUSTOM).isBlank()) {
            return REASON_MODEL_REQUIRED;
        }
        return null;
    }

    public Snapshot setActive(String rawProvider) {
        String previous = clean(settings.get(KEY_ACTIVE, ""));
        final String nextActive = validateSelectable(rawProvider);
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

    private static SelectionException selectionExceptionForPlan(PlanErrorReason reason) {
        return switch (reason) {
            case NOT_READY -> new SelectionException(REASON_NOT_READY,
                    LangText.of("个人 AI 套餐正在准备中，稍后重试", "Your AI plans are still loading; retry shortly"));
            case NOT_INSTALLED -> new SelectionException(REASON_NOT_INSTALLED,
                    LangText.of("未找到对应的官方命令行程序", "Required CLI program is not installed"));
            case OUTDATED -> new SelectionException(REASON_OUTDATED,
                    LangText.of("命令行程序版本过低，需要更新后再使用", "CLI program version is outdated; update required"));
            case SIGNED_OUT -> new SelectionException(REASON_SIGNED_OUT,
                    LangText.of("尚未完成该套餐的连接，完成后再切换", "Plan session is not connected yet"));
            default -> new SelectionException(REASON_BROKEN,
                    LangText.of("命令行程序无法正常启动，可在设置中重新检查", "CLI program failed to start; recheck in settings"));
        };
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

    private boolean isValidModelName(OwnAiProvider provider, String model) {
        if (model.length() > MAX_MODEL_LENGTH) return false;
        for (int i = 0; i < model.length(); i++) {
            char c = model.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
        }
        if (provider == OwnAiProvider.CHATGPT_PLAN) {
            CodexAppServer.ModelCatalog cat = resolveCodexCatalog();
            if (cat != null && !cat.models().isEmpty()) {
                return cat.models().stream().anyMatch(m -> m.id().equals(model));
            }
            return true;
        }
        return provider.supportsModel(model);
    }

    private static String clean(String v) {
        return v == null ? "" : v.trim();
    }
}
