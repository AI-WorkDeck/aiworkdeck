// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.PlatformUsageAccountant;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Whether content leaves the AI with the visible label "AI生成内容" (dev-board#3062), on the desktop app of the mainland
 * site: an answer copied or exported to Word from a conversation the platform's models took part in, and the files they
 * write ({@link AigcFileLabels}, {@link VisibleLabelFiles}).
 *
 * <p>The label is on unless the account asked for none. That request (AI 生成合成内容标识办法, article 9) holds for one
 * account and one version of the terms: another account, a withdrawal or new terms bring the label back. While the site
 * has no such terms in force nobody is asked and the label is always on. The implicit record in files is not affected.
 *
 * <p>The site keeps the request and its withdrawal ({@link VisibleLabelRecordSender}). What was copied or exported, and
 * when, stays on this computer ({@link AigcLabelLedger}).
 */
@Service
public class VisibleLabelService {

    static final String KEY_CHOICE = "ai.visibleLabel.choice.";
    static final String KEY_OUTBOX = "ai.visibleLabel.outbox.";
    static final String KEY_TERMS = "ai.visibleLabel.terms";
    public static final String OFF = "off", ON = "on";

    /** What the account answered last; {@code on} = keep the label. */
    record Choice(String answer, String at, String termsVersion) {}

    /** The terms in force on the site; an empty version = none. */
    record Terms(String version, String at) {}

    /** An answer for the site. {@code turn} keeps the order of two within a millisecond. */
    record Pending(String id, String answer, String answeredAt, String termsVersion, String account, int turn) {}

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VisibleLabelService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The site takes milliseconds only. */
    private static final DateTimeFormatter MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final AigcFileLabels labels;
    private final SystemSettingService settings;
    private final AccountService account;
    private final TokenUsageRepository usage;

    public VisibleLabelService(AigcFileLabels labels, SystemSettingService settings, AccountService account, TokenUsageRepository usage) {
        this.labels = labels;
        this.settings = settings;
        this.account = account;
        this.usage = usage;
        labels.noVisibleLabelWhen(this::turnedOff);
    }

    /** This app labels at all: the desktop app of the mainland site. */
    public boolean enabled() {
        return labels.enabled();
    }

    /**
     * null = no label is due: another edition, the user's own key or a model on this computer. One call through the
     * platform is enough: unlike the implicit record, the visible label names no company.
     */
    public Boolean labelFor(String conversationId) {
        return appliesTo(conversationId) ? !turnedOff() : null;
    }

    private boolean appliesTo(String conversationId) {
        return enabled() && conversationId != null && !conversationId.isBlank() && usage.findByConversationId(conversationId).stream()
                .anyMatch(c -> PlatformUsageAccountant.SOURCE_PLATFORM.equals(c.getCostSource()));
    }

    /** The account asked for no label under the terms in force now. */
    public boolean turnedOff() {
        String terms = termsVersion();
        Choice choice = choice(connectedAccount());
        return !terms.isEmpty() && choice != null && OFF.equals(choice.answer()) && terms.equals(choice.termsVersion());
    }

    /** The account can ask for no label and has not answered under the terms in force now. */
    boolean unanswered() {
        String terms = enabled() ? termsVersion() : "", who = enabled() ? connectedAccount() : null;
        Choice choice = choice(who);
        return !terms.isEmpty() && who != null && (choice == null || !terms.equals(choice.termsVersion()));
    }

    /** For the page: {@code conversationId} may be null (settings). */
    public Map<String, Object> status(String conversationId) {
        Map<String, Object> view = new LinkedHashMap<>();
        boolean enabled = enabled(), applies = appliesTo(conversationId);
        String terms = enabled ? termsVersion() : "", who = enabled ? connectedAccount() : null;
        boolean canTurnOff = !terms.isEmpty() && who != null;
        view.put("enabled", enabled);
        view.put("applies", applies);
        view.put("label", applies && !turnedOff());
        view.put("ask", applies && unanswered());
        view.put("canTurnOff", canTurnOff);
        view.put("off", enabled && turnedOff());
        view.put("termsVersion", terms);
        view.put("text", AigcVisibleMark.TEXT);
        return view;
    }

    /**
     * @param shownTerms the version the user was shown; a request under other terms does not count
     * @return false = nothing changed: no account, or the terms are not (or no longer) these
     */
    public synchronized boolean answer(boolean off, String shownTerms) {
        String who = enabled() ? connectedAccount() : null, terms = termsVersion();
        if (who == null || off && (terms.isEmpty() || !terms.equals(shownTerms))) return false;
        Choice before = choice(who);
        boolean wasOff = before != null && OFF.equals(before.answer());
        if (off && wasOff && terms.equals(before.termsVersion())) return true;
        String now = MILLIS.format(Instant.now());
        Map<String, String> updates = new LinkedHashMap<>();
        updates.put(KEY_CHOICE + who, write(new Choice(off ? OFF : ON, now, shownTerms == null ? "" : shownTerms)));
        // Keeping the label is no request, so there is nothing to tell the site unless it ends one.
        if (off || wasOff) {
            String id = UUID.randomUUID().toString();
            int turn = 1 + outbox().values().stream().mapToInt(Pending::turn).max().orElse(0);
            updates.put(KEY_OUTBOX + id, write(new Pending(id, off ? OFF : ON, now, off ? terms : before.termsVersion(), who, turn)));
        }
        settings.setMany(updates);
        return true;
    }

    /** An answer was copied, with or without the label. */
    public void copied(Long userId, String conversationId, boolean labelled) {
        if (appliesTo(conversationId)) labels.copiedAnswer(userId, conversationId, labelled);
    }

    String connectedAccount() {
        String id = account.currentAccountIdOrNull();
        return id == null || id.isBlank() ? null : id;
    }

    String termsVersion() {
        Terms terms = terms();
        return terms == null || terms.version() == null ? "" : terms.version();
    }

    Terms terms() {
        return read(settings.get(KEY_TERMS, ""), Terms.class);
    }

    void rememberTerms(String version) {
        settings.set(KEY_TERMS, write(new Terms(version, Instant.now().toString())));
    }

    private Choice choice(String who) {
        return who == null ? null : read(settings.get(KEY_CHOICE + who, ""), Choice.class);
    }

    /** Not delivered yet, in the order they were given. */
    Map<String, Pending> outbox() {
        List<Map.Entry<String, Pending>> found = new ArrayList<>();
        settings.getByPrefix(KEY_OUTBOX).forEach((key, value) -> {
            Pending p = read(value, Pending.class);
            if (p != null) found.add(Map.entry(key, p));
        });
        found.sort(Comparator.comparingInt(e -> e.getValue().turn()));
        Map<String, Pending> sorted = new LinkedHashMap<>();
        found.forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }

    private static <T> T read(String json, Class<T> type) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, type);
        } catch (JsonProcessingException e) {
            log.warn("a stored visible-label setting cannot be read, skipped");
            return null;
        }
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
