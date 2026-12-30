// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.brand.BrandConfig;
import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * What to say when the credit is used up. "Top up and try again" only helps where the brand sells top-up (pricing.json,
 * the rule that also decides about orders); elsewhere the text of i18n/no-top-up.json names the operator of the service.
 */
public final class TopUp {

    private static final Map<String, Map<String, String>> WITHOUT = load();

    /** The site of the user; set by SiteProfileService of the running application. null means the default site. */
    private static volatile Supplier<String> site = () -> null;

    private TopUp() { }

    public static void register(Supplier<String> currentSite) {
        site = currentSite;
    }

    public static boolean offered() {
        return BrandConfig.get().sells(site.get(), "topUp");
    }

    /** The given text where top-up is sold, else the one under this key. */
    public static String text(String key, String zh, String en) {
        return offered() ? LangText.of(zh, en) : without(key);
    }

    /** The same for a text of a message file. */
    public static String text(String key, Map<String, String> withTopUp) {
        return LangText.of(offered() || !WITHOUT.containsKey(key) ? withTopUp : WITHOUT.get(key));
    }

    public static String without(String key) {
        return LangText.of(WITHOUT.get(key));
    }

    /** All languages of a text for brands without top-up; empty when there is none under this key. */
    public static Map<String, String> allLanguages(String key) {
        return WITHOUT.getOrDefault(key, Map.of());
    }

    /** Whether an error message says that the credit is used up, in any language: some callers only have the message. */
    public static boolean isUsedUp(String message) {
        if (message == null) return false;
        String text = message.toLowerCase(Locale.ROOT);
        return Stream.of("creditsUsedUp", "turnStopped", "balanceTooLowForRequest")
                .flatMap(key -> allLanguages(key).values().stream()).anyMatch(used -> text.contains(used.toLowerCase(Locale.ROOT)));
    }

    private static Map<String, Map<String, String>> load() {
        try (var in = TopUp.class.getResourceAsStream("/i18n/no-top-up.json")) {
            if (in == null) throw new IllegalStateException("i18n/no-top-up.json is missing");
            return new ObjectMapper().readValue(in, new TypeReference<>() { });
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
