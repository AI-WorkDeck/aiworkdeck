// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.i18n;

import com.checkba.service.LocalIdentityService;
import com.checkba.service.ocr.OcrRoutingService;
import com.checkba.util.AppLocale;
import com.checkba.service.AppLanguageScope;
import com.checkba.util.ZhHantConverter;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#1911：设置页与 OCR 同意弹层里的识别说明、未登录时的「本机用户」，在全部 20 个界面语言下
 * 都是本语言文案（不再是英文/中文兜底）；zh-CN / en-US / zh-TW 与改动前逐字相同（识别说明的
 * VERSION 同意不失效）；阿拉伯语里的拉丁片段一律包在 FSI/PDI 里，RTL 下不跳位。
 */
class BackendUserTextLocalizationTest {

    private static final Pattern LATIN_RUN = Pattern.compile("[A-Za-z][A-Za-z .]*[A-Za-z]|[A-Za-z]");

    private static String in(AppLocale locale, Supplier<String> text) {
        return AppLanguageScope.call(locale.code(), text);
    }

    private static void assertEveryLocaleHasItsOwnText(Supplier<String> text, String zh, String en) {
        Set<String> seen = new HashSet<>();
        for (AppLocale locale : AppLocale.values()) {
            String value = in(locale, text);
            assertNotNull(value, locale.code());
            assertFalse(value.isBlank(), locale.code());
            switch (locale) {
                case ZH_CN -> assertEquals(zh, value, "zh-CN unchanged");
                case EN_US -> assertEquals(en, value, "en-US unchanged");
                case ZH_TW -> assertEquals(ZhHantConverter.toTraditional(zh), value, "zh-TW unchanged (converter)");
                default -> {
                    assertNotEquals(en, value, locale.code() + " must not fall back to English");
                    assertNotEquals(zh, value, locale.code() + " must not fall back to Chinese");
                }
            }
            assertTrue(seen.add(value), locale.code() + " duplicates another locale's text");
        }
    }

    @Test
    void ocrNoticeIsLocalizedForEveryInterfaceLanguage() {
        assertEveryLocaleHasItsOwnText(OcrRoutingService::notice, OcrRoutingService.NOTICE, OcrRoutingService.NOTICE_EN);
    }

    @Test
    void localUserNameIsLocalizedForEveryInterfaceLanguage() {
        assertEveryLocaleHasItsOwnText(() -> LocalIdentityService.displayNameOf(LocalIdentityService.LOCAL_DISPLAY_NAME),
                LocalIdentityService.LOCAL_DISPLAY_NAME, "Local user");
        assertEquals("张律师", in(AppLocale.AR_SA, () -> LocalIdentityService.displayNameOf("张律师")), "real names untouched");
        assertNull(LocalIdentityService.displayNameOf(null));
    }

    @Test
    void latinInsideArabicIsBidiIsolated() {
        String ar = in(AppLocale.AR_SA, OcrRoutingService::notice);
        Matcher m = LATIN_RUN.matcher(ar);
        int runs = 0;
        while (m.find()) {
            runs++;
            assertTrue(m.start() > 0 && ar.charAt(m.start() - 1) == '⁨', "FSI before '" + m.group() + "'");
            assertTrue(m.end() < ar.length() && ar.charAt(m.end()) == '⁩', "PDI after '" + m.group() + "'");
        }
        assertEquals(3, runs, "OCR, Alibaba Cloud OCR, BYOK");
        assertEquals(ar.chars().filter(c -> c == '⁨').count(), ar.chars().filter(c -> c == '⁩').count(), "balanced");
    }
}
