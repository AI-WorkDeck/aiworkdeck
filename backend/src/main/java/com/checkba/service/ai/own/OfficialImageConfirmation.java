// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.GeneratedFileLocation;
import com.checkba.util.ZhHantConverter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Confirmation card builder, 20-locale answer parser, AI notes, and replay approval handoff
 * for Official AI image generation when the user's active own AI account cannot generate images here
 * (INTERFACE.md Section 7).
 */
public final class OfficialImageConfirmation {

    public static final String CONFIRM_KIND = "official_image";
    public static final String TOOL_PPTX_GENERATE = "pptx_generate";
    public static final String TOOL_IMAGE_GENERATE = "image_generate_asset";
    public static final String TOOL_PPTX_OUTLINE = "pptx_outline";
    public static final String TOOL_PPTX_EXPORT_EDITABLE = "pptx_export_editable";

    public static final String REASON_OFFICIAL_PERMIT_INVALID = "official_permit_invalid";
    public static final String REASON_OFFICIAL_IMAGE_REQUIRED = "official_image_required";

    public static final String USE_OFFICIAL_ZH = "用官方 AI 做这一次（从余额扣费）";
    public static final String USE_OFFICIAL_EN = "Use Official AI once (charged to balance)";
    public static final String SWITCH_ACCOUNT_ZH = "换账户";
    public static final String SWITCH_ACCOUNT_EN = "Switch account";
    public static final String SLIDE_BY_SLIDE_ZH = "让 AI 在打开的 PPT 里逐页写";
    public static final String SLIDE_BY_SLIDE_EN = "Let AI write it slide by slide";

    private static final int MAX_TOPIC_CHARS = 40;

    private static final Map<String, Map<String, String>> I18N = loadI18n();
    private static final Set<String> USE_OFFICIAL_LABELS = allLabelForms("useOfficialLabel", USE_OFFICIAL_ZH, USE_OFFICIAL_EN);
    private static final Set<String> SWITCH_ACCOUNT_LABELS = allLabelForms("switchAccountLabel", SWITCH_ACCOUNT_ZH, SWITCH_ACCOUNT_EN);
    private static final Set<String> SLIDE_BY_SLIDE_LABELS = allLabelForms("slideBySlideLabel", SLIDE_BY_SLIDE_ZH, SLIDE_BY_SLIDE_EN);

    private record ApprovedReplay(OfficialImagePermits.Action action, String permitId) {
    }

    private static final ConcurrentHashMap<String, ApprovedReplay> APPROVED_REPLAYS = new ConcurrentHashMap<>();

    public enum Choice {
        USE_OFFICIAL_ONCE,
        SWITCH_ACCOUNT,
        SLIDE_BY_SLIDE,
        INVALID
    }

    private OfficialImageConfirmation() {
    }

    private static Map<String, Map<String, String>> loadI18n() {
        try (InputStream in = OfficialImageConfirmation.class.getResourceAsStream("/i18n/official-image-confirm.json")) {
            if (in == null) {
                throw new IllegalStateException("Missing /i18n/official-image-confirm.json");
            }
            return new ObjectMapper().readValue(in, new TypeReference<>() {});
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static Set<String> allLabelForms(String key, String fallbackZh, String fallbackEn) {
        Set<String> forms = new LinkedHashSet<>();
        forms.add(fallbackZh);
        forms.add(ZhHantConverter.toTraditional(fallbackZh));
        forms.add(fallbackEn);
        Map<String, String> localized = I18N.get(key);
        if (localized != null) {
            for (String v : localized.values()) {
                if (v != null && !v.isBlank()) {
                    forms.add(v.strip());
                }
            }
        }
        return Collections.unmodifiableSet(forms);
    }

    private static String text(String key, String fallbackZh, String fallbackEn) {
        String localized = LangText.of(I18N.get(key));
        return (localized != null && !localized.isBlank()) ? localized : LangText.of(fallbackZh, fallbackEn);
    }

    /** True when the user's own account is active and cannot generate images here (including unknown/plan accounts). */
    public static boolean isOwnAccountWithoutImage(OwnAiRouting routing) {
        if (routing == null || !routing.active()) return false;
        return routing.activeProvider().map(p -> !p.hasImageModel()).orElse(true);
    }

    public static boolean isOfficialImageTool(String toolName) {
        return TOOL_PPTX_GENERATE.equals(toolName) || TOOL_IMAGE_GENERATE.equals(toolName);
    }

    public static boolean isDesktopOnlyConfirm(String confirmKind) {
        return CONFIRM_KIND.equals(confirmKind);
    }

    public static boolean requiresConfirmation(String toolName, OwnAiRouting routing) {
        return requiresConfirmation(toolName, null, routing, null);
    }

    /**
     * Whether {@code toolName} should pause on the {@code official_image} confirmation card.
     * For {@code image_generate_asset}, returns {@code false} when {@code requestKey} already exists
     * so repeated calls return the existing task without re-prompting or charging.
     */
    public static boolean requiresConfirmation(String toolName, String argsJson, OwnAiRouting routing,
                                               Predicate<String> hasExistingImageRequestKey) {
        if (!isOwnAccountWithoutImage(routing)) return false;
        if (TOOL_PPTX_GENERATE.equals(toolName)) return true;
        if (TOOL_IMAGE_GENERATE.equals(toolName)) {
            if (hasExistingImageRequestKey != null) {
                String requestKey = extractStringArg(argsJson, "requestKey");
                if (requestKey != null && !requestKey.isBlank() && hasExistingImageRequestKey.test(requestKey)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Builds the {@code ask_user} confirmation card (3 buttons for {@code pptx_generate},
     * 2 buttons for {@code image_generate_asset}).
     */
    public static AskUserQuestion question(String toolName, String argsJson, String providerId, String id) {
        boolean deck = TOOL_PPTX_GENERATE.equals(toolName);
        String providerName = providerDisplayName(providerId);
        String questionText;
        if (deck) {
            String topic = truncateTopic(extractStringArg(argsJson, "topic"));
            if (topic.isEmpty()) {
                questionText = LangText.of(
                        "用你自己的 " + providerName + " 账户，暂时不能在这里生成图片。要生成整份 PPT，请选择处理方式：",
                        "Your own " + providerName + " account cannot generate images here yet. Choose how to generate the full presentation:");
            } else {
                questionText = LangText.of(
                        "用你自己的 " + providerName + " 账户，暂时不能在这里生成图片。要生成整份 PPT「" + topic + "」，请选择处理方式：",
                        "Your own " + providerName + " account cannot generate images here yet. Choose how to generate the full presentation \"" + topic + "\":");
            }
        } else {
            questionText = LangText.of(
                    "用你自己的 " + providerName + " 账户，暂时不能在这里生成图片。要生成图片素材，请选择处理方式：",
                    "Your own " + providerName + " account cannot generate images here yet. Choose how to generate this image asset:");
        }

        JSONArray options = new JSONArray();
        options.add(new JSONObject()
                .set("label", text("useOfficialLabel", USE_OFFICIAL_ZH, USE_OFFICIAL_EN))
                .set("description", text("useOfficialDesc",
                        "这次的内容会发给官方 AI；只对这一次有效",
                        "This request’s content will be sent to Official AI; valid for this one time only")));
        options.add(new JSONObject()
                .set("label", text("switchAccountLabel", SWITCH_ACCOUNT_ZH, SWITCH_ACCOUNT_EN))
                .set("description", text("switchAccountDesc",
                        "打开设置，由你来选；现在什么都不会改",
                        "Open Settings so you can choose; nothing changes right now")));
        if (deck) {
            options.add(new JSONObject()
                    .set("label", text("slideBySlideLabel", SLIDE_BY_SLIDE_ZH, SLIDE_BY_SLIDE_EN))
                    .set("description", text("slideBySlideDesc",
                            "用你自己的账户，没有 AI 配图",
                            "Uses your own account without AI-generated images")));
        }

        String header = text("header", "图片生成", "Image generation");
        return AskUserQuestion.of(questionText, options.toString(), false, header, id)
                .withoutOther()
                .withConfirmKind(CONFIRM_KIND);
    }

    /**
     * Parses a user's {@code <ask_user_answer>} against all 20 locales' button labels.
     * Strictly requires a single selected option and zero free-text {@code Other:} input.
     */
    public static Choice parseAnswer(String answerMessage, boolean allowSlideBySlide) {
        if (answerMessage == null || answerMessage.isBlank()) return Choice.INVALID;
        int other = answerMessage.indexOf("\nOther:");
        if (other >= 0 && !answerMessage.substring(other + 7).strip().isEmpty()) {
            return Choice.INVALID;
        }
        int sel = answerMessage.indexOf("Selected:");
        if (sel < 0) return Choice.INVALID;
        String tail = other >= 0 && other > sel
                ? answerMessage.substring(sel + 9, other)
                : answerMessage.substring(sel + 9);
        String first = null;
        // Plain line scan, no regex: the text comes from the user and may be long.
        for (String line : tail.lines().toList()) {
            if (!line.startsWith("-")) continue;
            // Multiple selections are invalid
            if (first != null) return Choice.INVALID;
            first = line.substring(1).strip();
        }
        if (first == null) return Choice.INVALID;
        if (USE_OFFICIAL_LABELS.contains(first)) return Choice.USE_OFFICIAL_ONCE;
        if (SWITCH_ACCOUNT_LABELS.contains(first)) return Choice.SWITCH_ACCOUNT;
        if (allowSlideBySlide && SLIDE_BY_SLIDE_LABELS.contains(first)) return Choice.SLIDE_BY_SLIDE;
        return Choice.INVALID;
    }

    public static String switchAccountNote() {
        return LangText.of(
                "用户要换账户，等他。未执行该操作，不要重试或改用官方 AI。",
                "The user wants to switch accounts; wait for them. The operation was NOT run; do not retry or use Official AI.");
    }

    public static String slideBySlideNote() {
        return LangText.of(
                "用户选择用自己的账户逐页编写 PPT。未调用官方生图；请用你自己的账户新建 PPT 文件，再用 slide_* 工具逐页编写（不含 AI 配图）。",
                "The user chose to write the presentation slide by slide using their own account. Official image generation was NOT called; create a new PPT file with the user's own account and write it slide by slide with slide_* tools (without AI-generated images).");
    }

    public static String cancelledNote() {
        return LangText.of(
                "该确认已作废，未执行生成图片操作。不要重试或改用官方 AI。",
                "This confirmation is no longer valid; image generation was NOT run. Do not retry or switch to Official AI.");
    }

    /** Shown to the user as it is: the consent came after the time the approval lasts. */
    public static String consentTimedOutNotice() {
        return LangText.of(
                "等待同意的时间过了，这次没有生成，也没有扣费。还需要的话，再说一次就行。",
                "The time to give your consent ran out, so nothing was made and nothing was charged. If you still need it, just ask again.");
    }

    /** The user did say yes, but the card had ended in the meantime; the AI must not call that a cancellation. */
    public static String cardNoLongerValidNote() {
        return LangText.of(
                "用户点了同意，但这张确认卡已经失效：对话停止过、账户变了，或者应用重启过。这次没有执行，也没有扣费。"
                        + "这不是用户取消，不要说成用户取消了。用户还要做，就重新调用这个工具，会再出一张确认卡。",
                "The user agreed, but this confirmation card is no longer valid: the conversation was stopped, the account "
                        + "changed, or the app was restarted. Nothing was run or charged. The user did NOT cancel, so do not say "
                        + "they did. If the user still wants it, call this tool again; it shows a new confirmation card.");
    }

    public static String nonInteractiveRefusal(String providerId) {
        String providerName = providerDisplayName(providerId);
        return LangText.of(
                "用你自己的 " + providerName + " 账户，暂时不能在这里生成图片，这一步没做。",
                "Your own " + providerName + " account cannot generate images here yet, so this step was not run.");
    }

    public static String outlineOrEditableRefusal(String providerId) {
        String providerName = providerDisplayName(providerId);
        return LangText.of(
                "用你自己的 " + providerName + " 账户，暂时不能在这里生成图片；要用官方 AI，请先生成整份 PPT 或换账户。",
                "Your own " + providerName + " account cannot generate images here yet. To use Official AI, generate a full PPT first or switch accounts.");
    }

    public static String permitInvalidMessage() {
        return LangText.of(
                "这次官方 AI 许可无效、已过期或与请求内容不一致，未启动生成且未扣费，请重新确认。",
                "This Official AI permit is invalid, expired, or does not match the request. Nothing was started or charged; confirm again.");
    }

    public static String retryImageRequiredMessage(String providerId) {
        String providerName = providerDisplayName(providerId);
        return LangText.of(
                "用你自己的 " + providerName + " 账户，暂时不能在这里生成图片。如需用官方 AI 补齐缺页（从余额扣费），请确认后再试。",
                "Your own " + providerName + " account cannot generate images here yet. Confirm if you want to use Official AI once (charged to balance) to regenerate the missing slides.");
    }

    /** Registers a one-shot replay permit for {@code conversationId} right before replaying an approved tool call. */
    public static void approveReplay(String conversationId, OfficialImagePermits.Action action, String permitId) {
        if (conversationId != null && action != null && permitId != null && !permitId.isBlank()) {
            APPROVED_REPLAYS.put(conversationId, new ApprovedReplay(action, permitId));
        }
    }

    public static void withdrawReplay(String conversationId) {
        if (conversationId != null) {
            APPROVED_REPLAYS.remove(conversationId);
        }
    }

    static void withdrawReplaysByPermitIds(Set<String> revokedPermitIds) {
        if (revokedPermitIds == null || revokedPermitIds.isEmpty()) return;
        APPROVED_REPLAYS.entrySet().removeIf(e -> revokedPermitIds.contains(e.getValue().permitId()));
    }

    static void clearAllReplays() {
        APPROVED_REPLAYS.clear();
    }

    /** Atomically takes the approved replay permit for {@code conversationId}; returns null if absent or wrong action. */
    public static String takeApprovedPermit(String conversationId, OfficialImagePermits.Action expectedAction) {
        if (conversationId == null || expectedAction == null) return null;
        ApprovedReplay replay = APPROVED_REPLAYS.remove(conversationId);
        if (replay == null || replay.action() != expectedAction) return null;
        return replay.permitId();
    }

    /**
     * Normalized effective parameters for {@code pptx_generate} after alias resolution and
     * {@link GeneratedFileLocation#resolve} (with the run's frozen default output folder).
     * Root folder {@code 0L} and {@code null} normalize to {@code null}; non-zero folder IDs stay exact.
     */
    public record DeckArgs(String topic, Long parentId, String fileName, String style, String language) {
        public DeckArgs {
            parentId = OfficialImagePermits.normalizeRootFolderId(parentId);
        }

        /**
         * Canonical JSON representation for freezing a pending tool call before confirmation.
         * Writes {@code parentId: 0} for project root so replaying later never re-inherits a different default folder.
         */
        public String toArgsJson() {
            JSONObject obj = new JSONObject();
            if (topic != null) obj.set("topic", topic);
            obj.set("parentId", parentId == null ? 0L : parentId);
            if (fileName != null) obj.set("fileName", fileName);
            if (style != null) obj.set("style", style);
            if (language != null) obj.set("language", language);
            return obj.toString();
        }
    }

    /**
     * Normalized effective parameters for {@code image_generate_asset} after alias resolution and
     * root-folder canonicalization ({@code 0L -> null}).
     */
    public record ImageArgs(String requestKey, String prompt, String aspectRatio, Long parentFolderId) {
        public ImageArgs {
            parentFolderId = OfficialImagePermits.normalizeRootFolderId(parentFolderId);
        }

        /** Canonical JSON representation with explicit {@code parentFolderId} ({@code 0} for root). */
        public String toArgsJson() {
            JSONObject obj = new JSONObject();
            if (requestKey != null) obj.set("requestKey", requestKey);
            if (prompt != null) obj.set("prompt", prompt);
            if (aspectRatio != null) obj.set("aspectRatio", aspectRatio);
            obj.set("parentFolderId", parentFolderId == null ? 0L : parentFolderId);
            return obj.toString();
        }
    }

    /**
     * Normalizes raw {@code pptx_generate} arguments once using the exact same alias lookup, type conversion,
     * and {@link GeneratedFileLocation#resolve} folder resolution used by {@link ToolRegistry}.
     * Freeze the returned {@link DeckArgs} (e.g. via {@link DeckArgs#toArgsJson()}) at confirmation time so
     * permit issuance and tool replay always use identical effective arguments.
     */
    public static DeckArgs normalizeDeckArgs(String argsJson, ProjectFileService files,
                                             Long projectId, Long defaultOutputFolderId) {
        JSONObject args = parseArgs(argsJson);
        String topic = (String) ToolRegistry.convert(resolveRawArg(args, "topic"), String.class);
        String fileName = (String) ToolRegistry.convert(resolveRawArg(args, "fileName"), String.class);
        String style = (String) ToolRegistry.convert(resolveRawArg(args, "style"), String.class);
        String language = (String) ToolRegistry.convert(resolveRawArg(args, "language"), String.class);
        Long requestedParent = (Long) ToolRegistry.convert(resolveRawArg(args, "parentId"), Long.class);
        Long resolvedParent = files != null
                ? GeneratedFileLocation.resolve(files, projectId, requestedParent, defaultOutputFolderId)
                : OfficialImagePermits.normalizeRootFolderId(
                        requestedParent != null ? requestedParent : defaultOutputFolderId);
        return new DeckArgs(topic, resolvedParent, fileName, style, language);
    }

    /**
     * Normalizes raw {@code image_generate_asset} arguments once using the exact same alias lookup and
     * type conversion used by {@link ToolRegistry}, with root folder {@code 0 -> null}.
     */
    public static ImageArgs normalizeImageArgs(String argsJson) {
        JSONObject args = parseArgs(argsJson);
        String requestKey = (String) ToolRegistry.convert(resolveRawArg(args, "requestKey"), String.class);
        String prompt = (String) ToolRegistry.convert(resolveRawArg(args, "prompt"), String.class);
        String aspectRatio = (String) ToolRegistry.convert(resolveRawArg(args, "aspectRatio"), String.class);
        Long parentFolderId = (Long) ToolRegistry.convert(resolveRawArg(args, "parentFolderId"), Long.class);
        return new ImageArgs(requestKey, prompt, aspectRatio, parentFolderId);
    }

    /** Issues a deck permit bound to normalized effective {@code pptx_generate} arguments. */
    public static String issueDeckPermit(OfficialImagePermits permits, Long userId, Long projectId,
                                         String conversationId, String providerId, DeckArgs args) {
        Objects.requireNonNull(args, "args");
        return issueDeckPermit(permits, userId, projectId, conversationId, providerId,
                args.topic(), args.parentId(), args.fileName(), args.style(), args.language());
    }

    /** Issues a deck permit bound to normalized effective {@code pptx_generate} parameters (never raw argsJson). */
    public static String issueDeckPermit(OfficialImagePermits permits, Long userId, Long projectId,
                                         String conversationId, String providerId,
                                         String topic, Long parentId, String fileName,
                                         String style, String language) {
        Objects.requireNonNull(permits, "permits");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                userId, projectId, conversationId, providerId,
                topic, parentId, fileName, style, language);
        return permits.issue(scope);
    }

    /** Issues an image-asset permit bound to normalized effective {@code image_generate_asset} arguments. */
    public static String issueImagePermit(OfficialImagePermits permits, Long userId, Long projectId,
                                          String conversationId, String providerId, ImageArgs args) {
        Objects.requireNonNull(args, "args");
        return issueImagePermit(permits, userId, projectId, conversationId, providerId,
                args.requestKey(), args.prompt(), args.aspectRatio(), args.parentFolderId());
    }

    /** Issues an image-asset permit bound to normalized effective {@code image_generate_asset} parameters (never raw argsJson). */
    public static String issueImagePermit(OfficialImagePermits permits, Long userId, Long projectId,
                                          String conversationId, String providerId,
                                          String requestKey, String prompt,
                                          String aspectRatio, Long parentFolderId) {
        Objects.requireNonNull(permits, "permits");
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forImage(
                userId, projectId, conversationId, providerId,
                requestKey, prompt, aspectRatio, parentFolderId);
        return permits.issue(scope);
    }

    private static Object resolveRawArg(JSONObject args, String paramName) {
        Object raw = args.get(paramName);
        if (raw == null) {
            for (String alias : ToolRegistry.aliasesFor(paramName)) {
                Object aliased = args.get(alias);
                if (aliased != null) {
                    return aliased;
                }
            }
        }
        return raw;
    }

    private static String providerDisplayName(String providerId) {
        return OwnAiProvider.fromId(providerId)
                .map(OwnAiProvider::displayName)
                .orElseGet(() -> (providerId == null || providerId.isBlank())
                        ? LangText.of("个人 AI", "personal AI")
                        : providerId.trim());
    }

    private static JSONObject parseArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return new JSONObject();
        try {
            return JSONUtil.parseObj(argsJson);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String extractStringArg(String argsJson, String key) {
        Object val = parseArgs(argsJson).get(key);
        return val == null ? null : String.valueOf(val);
    }

    private static String truncateTopic(String raw) {
        if (raw == null) return "";
        String oneLine = raw.replaceAll("\\s+", " ").strip();
        if (oneLine.length() <= MAX_TOPIC_CHARS) return oneLine;
        return oneLine.substring(0, MAX_TOPIC_CHARS) + "…";
    }
}
