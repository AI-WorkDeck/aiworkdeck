// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Cloud OCR consent for AI file-reading paths (dev-board#1901).
 *
 * <p>The Explorer OCR ({@link FileOcrService}) and pdf_to_word honour the per-user「扫描件识别」preference
 * ({@link OcrRoutingService}); AI tools that read files (extract_file_text, read_file, casefile_crosscheck,
 * evidence checks, plugin OCR) used to call cloud OCR unconditionally, uploading page images and spending
 * Credits even when the user had chosen「每次询问」.
 *
 * <p>Only an explicit, current-version {@code cloud} preference lets an AI path upload on its own. Under
 * {@code ask}, a read inside an AI run records the file as pending for that conversation and returns a note;
 * after the tool returns the orchestrator {@link #drainPending drains} the batch into one in-chat prompt
 * (允许本次 / 始终允许云端识别 / 跳过). The user's choice ({@link #choose}) grants or skips exactly those files
 * for {@link #TTL}, and the frontend re-sends the original request so the tool reads them again.
 * {@code local} never asks (the user opted out of cloud) and no user in scope fails closed.
 */
@Component
public class OcrCloudConsent {
    public static final String CHOICE_ONCE = "once";
    public static final String CHOICE_ALWAYS = "always";
    public static final String CHOICE_SKIP = "skip";
    static final Duration TTL = Duration.ofMinutes(30);

    private record Key(Long user, String conversation) {}
    private record Decision(String id, Key key, Map<Long, String> files, Instant expires) {}
    private static final class Grants {
        final Map<Long, Instant> allowed = new HashMap<>();
        final Map<Long, Instant> skipped = new HashMap<>();
    }

    private final SystemSettingService settings;
    private final Clock clock;
    private final Map<Key, LinkedHashMap<Long, String>> pending = new HashMap<>();
    private final Map<Key, Grants> grants = new HashMap<>();
    private final Map<String, Decision> decisions = new HashMap<>();
    /**
     * Which client the conversation runs in. Only the workbench chat (desktop LOWA, web) renders the prompt card;
     * Office/WPS task panes and plain chat clients (mobile, IM) get the advice note instead of a turn that stops
     * on a card they cannot show. Null in unit tests = workbench.
     */
    private com.checkba.service.ai.ClientCapabilityService clients;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setClientCapabilities(com.checkba.service.ai.ClientCapabilityService clients) {
        this.clients = clients;
    }

    /**
     * Conversation scopes that run in a panel with no chat to show the prompt card (QA N7, rc-0.94.0): a Charts run
     * stopped on a card that appeared nowhere and ended as "Diagram not completed".
     */
    private com.checkba.service.ai.ConversationIssuanceService issuance;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    void setConversationIssuance(com.checkba.service.ai.ConversationIssuanceService issuance) {
        this.issuance = issuance;
    }

    private boolean inPanel(String conversation) {
        return issuance != null && issuance.scopeOf(conversation) != null;
    }

    private boolean canPrompt(String conversation) {
        if (inPanel(conversation)) return false;
        if (clients == null) return true;
        com.checkba.service.ai.ClientCapabilityService.Capability capability = clients.capabilityOf(conversation);
        return capability == com.checkba.service.ai.ClientCapabilityService.Capability.LOWA
                || capability == com.checkba.service.ai.ClientCapabilityService.Capability.WEB;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OcrCloudConsent(SystemSettingService settings) {
        this(settings, Clock.systemUTC());
    }

    OcrCloudConsent(SystemSettingService settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    private String choice(Long user) {
        return user == null || user <= 0 ? "ask" : OcrRoutingService.choice(settings, user);
    }

    private static String currentConversation() {
        ToolContext context = ToolContextHolder.get();
        String conversation = context == null ? null : context.conversationId();
        return conversation == null || conversation.isBlank() ? null : conversation;
    }

    private void expire() {
        Instant now = clock.instant();
        decisions.values().removeIf(d -> !d.expires().isAfter(now));
        grants.values().forEach(g -> {
            g.allowed.values().removeIf(t -> !t.isAfter(now));
            g.skipped.values().removeIf(t -> !t.isAfter(now));
        });
        grants.values().removeIf(g -> g.allowed.isEmpty() && g.skipped.isEmpty());
    }

    /** Same as {@link #blockedReason(Long, Long, String)} for reads that have no project file id. */
    public String blockedReason(Long user, String fileName) {
        return blockedReason(user, null, fileName);
    }

    /**
     * @return null when cloud OCR may run for this read; otherwise a note for the model to return instead of the text
     */
    public synchronized String blockedReason(Long user, Long fileId, String fileName) {
        String choice = choice(user);
        if ("cloud".equals(choice)) return null;
        String name = fileName == null ? "" : fileName;
        String conversation = currentConversation();
        if (conversation != null && fileId != null && user != null && user > 0) {
            expire();
            Key key = new Key(user, conversation);
            Grants granted = grants.get(key);
            if (granted != null && granted.allowed.containsKey(fileId)) return null;
            if ("ask".equals(choice) && !com.checkba.service.mobile.RemoteTurnPolicy.inRemoteCall() && canPrompt(conversation)) {
                if (granted != null && granted.skipped.containsKey(fileId)) return skippedNote(name);
                pending.computeIfAbsent(key, k -> new LinkedHashMap<>()).put(fileId, name);
                return askingNote(name);
            }
        }
        // 从手机或网页发起的一轮不弹同意（dev-board#1918）：不登记、不上传，请用户到电脑上完成
        if ("ask".equals(choice) && com.checkba.service.mobile.RemoteTurnPolicy.inRemoteCall()) return remoteNote(name);
        if ("ask".equals(choice) && conversation != null && inPanel(conversation)) return panelNote(name);
        return "local".equals(choice) ? localNote(name) : askNote(name);
    }

    /**
     * User-facing wording for background checks (evidence verification, due diligence) that cannot ask in chat.
     *
     * @return null when cloud OCR is allowed for this user
     */
    public String userNote(Long user, String fileName) {
        String choice = choice(user);
        if ("cloud".equals(choice)) return null;
        String name = fileName == null ? "" : fileName;
        String setting = "local".equals(choice) ? LangText.of("准备本地引擎", "Prepare local engine")
                : LangText.of("每次询问", "Ask every time");
        return LangText.of(
                "「" + name + "」是图片或扫描件，因“扫描件识别”设置为“" + setting + "”未做云端识别，本次未读取。"
                        + "可在资源管理器中右键该文件选择“识别文字（OCR）”后重新核查，"
                        + "或在“设置 → AI 功能设置 → 扫描件识别”中改为“允许云端识别并计费”。",
                "\"" + name + "\" is an image or scan and was not read: Scanned Document Recognition is set to \"" + setting
                        + "\", so it was not sent to cloud OCR. Right-click the file in the Explorer and choose "
                        + "\"Recognize text (OCR)\", then check again, or set Settings → AI → Scanned Document Recognition "
                        + "to \"Allow cloud recognition and billing\".");
    }

    /**
     * Turns the files this run could not read into one in-chat prompt.
     *
     * @return client-action fields for {@code ocr_consent_required}, or null when nothing is pending
     */
    public synchronized Map<String, Object> drainPending(Long user, String conversation) {
        if (user == null || conversation == null) return null;
        LinkedHashMap<Long, String> files = pending.remove(new Key(user, conversation));
        if (files == null || files.isEmpty()) return null;
        expire();
        Decision decision = new Decision(UUID.randomUUID().toString(), new Key(user, conversation),
                new LinkedHashMap<>(files), clock.instant().plus(TTL));
        decisions.put(decision.id(), decision);
        List<Map<String, Object>> list = new ArrayList<>();
        files.forEach((id, name) -> list.add(Map.of("id", id, "name", name)));
        return Map.of("decisionId", decision.id(), "conversationId", conversation, "files", list,
                "notice", OcrRoutingService.notice(),
                "version", OcrRoutingService.VERSION);
    }

    /**
     * Records the user's answer to one prompt. {@link #CHOICE_ALWAYS} is saved as the user's preference by the caller
     * ({@link OcrRoutingService#savePreference}); here it also grants the listed files like {@link #CHOICE_ONCE}.
     */
    public synchronized void choose(Long user, String conversation, String decisionId, String choice) {
        expire();
        Decision decision = decisionId == null ? null : decisions.get(decisionId);
        if (decision == null) throw new IllegalArgumentException(LangText.of(
                "此选择已过期，请重新发起任务", "This choice has expired; please start the task again"));
        if (!Objects.equals(decision.key().user(), user) || !Objects.equals(decision.key().conversation(), conversation))
            throw new IllegalArgumentException(LangText.of("此选择不属于当前会话", "This choice does not belong to the current conversation"));
        boolean allow = CHOICE_ONCE.equals(choice) || CHOICE_ALWAYS.equals(choice);
        if (!allow && !CHOICE_SKIP.equals(choice))
            throw new IllegalArgumentException(LangText.of("识别方式无效", "Invalid OCR mode"));
        decisions.remove(decisionId);
        Grants granted = grants.computeIfAbsent(decision.key(), k -> new Grants());
        Instant until = clock.instant().plus(TTL);
        for (Long fileId : decision.files().keySet()) {
            if (allow) { granted.allowed.put(fileId, until); granted.skipped.remove(fileId); }
            else { granted.skipped.put(fileId, until); granted.allowed.remove(fileId); }
        }
    }

    private static String askingNote(String name) {
        return LangText.of(
                "「" + name + "」是图片或扫描件，需要云端文字识别（会上传页面图片并按页计费）。用户的“扫描件识别”设置为“每次询问”，"
                        + "已在对话里请用户确认，本次未识别、未上传、未计费；用户选择后会自动重新执行本任务。不要自行改用其它方式识别。",
                "\"" + name + "\" is an image or scan and needs cloud OCR (page images are uploaded and billed per page). "
                        + "Scanned Document Recognition is set to \"Ask every time\", so the user has been asked in the chat; nothing was "
                        + "recognized, uploaded or billed yet, and the task will run again after the user chooses. Do not try another way to recognize it.");
    }

    private static String skippedNote(String name) {
        return LangText.of(
                "用户选择跳过「" + name + "」的云端文字识别，本次未读取该文件。如实告诉用户这份材料没有参与。",
                "The user chose to skip cloud OCR for \"" + name + "\", so it was not read. Tell the user this file was not included.");
    }

    private static String localNote(String name) {
        return LangText.of(
                "「" + name + "」是图片或扫描件，需要文字识别才能读取；用户的“设置 → AI 功能设置 → 扫描件识别”为“准备本地引擎”，"
                        + "AI 读取不会改用云端识别，本次未识别、未上传、未计费。请告诉用户：可在资源管理器中右键该文件选择“识别文字（OCR）”"
                        + "（识别结果会直接供 AI 读取），或把该设置改为“允许云端识别并计费”。不要自行改用其它方式识别。",
                "\"" + name + "\" is an image or scan and needs OCR to be read. The user's Settings → AI → Scanned Document "
                        + "Recognition is set to \"Prepare local engine\", so AI reads do not fall back to cloud OCR; nothing was "
                        + "recognized, uploaded or billed. Tell the user they can right-click the file in the Explorer and choose "
                        + "\"Recognize text (OCR)\" (the result is then available to the AI), or change the setting to "
                        + "\"Allow cloud recognition and billing\". Do not try another way to recognize it.");
    }

    private static String panelNote(String name) {
        return LangText.of(
                "「" + name + "」是图片或扫描件，需要云端文字识别（会上传页面图片并按页计费）；用户的“扫描件识别”设置为“每次询问”，"
                        + "而本次任务在面板里运行、无法向用户询问，所以本次未识别、未上传、未计费。不要再尝试读取它，用其余材料继续完成任务，"
                        + "并在交付说明里如实写明这份材料没有参与，以及如何纳入：在资源管理器中右键该文件选择“识别文字（OCR）”后重新生成，"
                        + "或把“设置 → AI 功能设置 → 扫描件识别”改为“允许云端识别并计费”。",
                "\"" + name + "\" is an image or scan and needs cloud OCR (page images are uploaded and billed per page). Scanned "
                        + "Document Recognition is set to \"Ask every time\", and this task runs in a panel that cannot ask the user, so "
                        + "nothing was recognized, uploaded or billed. Do not try to read it again: finish the task with the other "
                        + "materials, and in your delivery note say plainly that this file was not included and how to include it: "
                        + "right-click it in the Explorer, choose \"Recognize text (OCR)\" and generate again, or set Settings → AI → "
                        + "Scanned Document Recognition to \"Allow cloud recognition and billing\".");
    }

    private static String remoteNote(String name) {
        return LangText.of(
                "「" + name + "」是图片或扫描件，需要云端文字识别（会上传页面图片并按页计费），还没有在电脑上同意过。"
                        + "这条消息是从手机或网页发来的，不能在这里同意，本次未识别、未上传、未计费。"
                        + "请告诉用户：回到电脑上打开这个案件，对该文件选择“识别文字（OCR）”，或再让 AI 读一次并在提示里同意。"
                        + "不要重试，也不要自行改用其它方式识别。",
                "\"" + name + "\" is an image or scan and needs cloud OCR (page images are uploaded and billed per page), which has not been "
                        + "agreed to on the computer. This message was sent from a phone or the web, where it cannot be agreed to; nothing was "
                        + "recognized, uploaded or billed. Tell the user to open this matter on the computer and choose \"Recognize text (OCR)\" "
                        + "for the file, or to ask the AI to read it again there and agree when prompted. Do not retry, and do not try another way to recognize it.");
    }

    private static String askNote(String name) {
        return LangText.of(
                "「" + name + "」是图片或扫描件，需要云端文字识别（会上传页面图片并按页计费）；用户的“设置 → AI 功能设置 → 扫描件识别”"
                        + "为“每次询问”，AI 读取不会在未经确认时上传，本次未识别、未上传、未计费。请告诉用户：可在资源管理器中右键该文件选择"
                        + "“识别文字（OCR）”（会先请其确认，识别结果会直接供 AI 读取），或把该设置改为“允许云端识别并计费”。"
                        + "若是按路径读取且知道文件 ID，改用 extract_file_text 读取会在对话里请用户确认。不要自行改用其它方式识别。",
                "\"" + name + "\" is an image or scan and needs cloud OCR (page images are uploaded and billed per page). The user's "
                        + "Settings → AI → Scanned Document Recognition is set to \"Ask every time\", so AI reads never upload without "
                        + "confirmation; nothing was recognized, uploaded or billed. Tell the user they can right-click the file in the "
                        + "Explorer and choose \"Recognize text (OCR)\" (which asks for confirmation; the result is then available to the AI), "
                        + "or change the setting to \"Allow cloud recognition and billing\". If you read it by path and know its file ID, "
                        + "extract_file_text asks the user in the chat. Do not try another way to recognize it.");
    }
}
