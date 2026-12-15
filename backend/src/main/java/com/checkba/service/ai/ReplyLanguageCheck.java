// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

/**
 * dev-board#2435: the user writes in a language without Han characters (English, German, …) but the AI's closing note
 * in the chat came back in Chinese, typically while it drafted a Chinese document (A-2255 en-US-1, 1 of 3 runs on
 * deepseek-v4-pro). The system prompt and the summary-round reminder already say "reply in the user's language"; the
 * model can still ignore them when it writes its own note. This check is deterministic and deliberately narrow:
 *
 * <ul>
 *   <li>only when the request has essentially no Han characters and the app language is not zh / ja / ko
 *       (those users may well want Han text back);</li>
 *   <li>only when the reply's visible text is <b>mostly</b> Han: Han share of (Han + Latin letters) above
 *       {@link #HAN_SHARE}, and at least {@link #MIN_HAN} Han characters. An English reply that quotes Chinese party
 *       names, statute titles or a short clause stays well below that.</li>
 * </ul>
 */
final class ReplyLanguageCheck {

    /** Han share of (Han + Latin letters) in the visible reply above which it counts as written in Chinese. */
    static final double HAN_SHARE = 0.6;
    /** Fewer Han characters than this never count (a name, a title, a short quote). */
    static final int MIN_HAN = 40;
    /** A request with at most this share of Han characters counts as written without them. */
    static final double REQUEST_HAN_MAX = 0.05;

    private ReplyLanguageCheck() {}

    /** True when the visible reply should be rewritten in the user's language. */
    static boolean needsRewrite(String userMessage, String appLocaleCode, String visibleReply) {
        String app = appLocaleCode == null ? "" : appLocaleCode.toLowerCase(java.util.Locale.ROOT);
        if (app.startsWith("zh") || app.startsWith("ja") || app.startsWith("ko")) return false;
        int[] req = count(userMessage);
        int reqLetters = req[0] + req[1];
        if (reqLetters == 0 || req[0] > REQUEST_HAN_MAX * reqLetters) return false;   // the user writes with Han, or nothing to go by
        int[] rep = count(visibleReply);
        int letters = rep[0] + rep[1];
        return rep[0] >= MIN_HAN && letters > 0 && rep[0] > HAN_SHARE * letters;
    }

    /** {Han characters, Latin letters}. */
    static int[] count(String text) {
        int han = 0, latin = 0;
        if (text == null) return new int[] {0, 0};
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) han++;
            else if (Character.isLetter(cp) && Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN) latin++;
        }
        return new int[] {han, latin};
    }
}
