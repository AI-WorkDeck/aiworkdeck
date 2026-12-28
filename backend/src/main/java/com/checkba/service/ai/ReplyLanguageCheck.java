// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

/**
 * dev-board#2435 / #2872: the closing note is Chinese although the user asked in another language. The check stays
 * deliberately narrow: explicit requests for CJK text, Japanese/Korean writing and messages too thin to identify a
 * language are left alone. In a zh / ja / ko interface, any Han sentence written by the user wins even when a long
 * English paste makes its Han share small, and the request needs four Latin words and a question, request opener or
 * declarative verb; identifiers and bare pasted legal clauses do not qualify. Elsewhere a Chinese note is wrong anyway.
 * Only a visible reply with at least {@link #MIN_HAN} Han characters and a Han share above {@link #HAN_SHARE} is
 * rewritten, so Chinese names and quoted clauses in an English answer remain untouched.
 */
final class ReplyLanguageCheck {

    /** Han share of (Han + Latin letters) in the visible reply above which it counts as written in Chinese. */
    static final double HAN_SHARE = 0.6;
    /** Fewer Han characters than this never count (a name, a title, a short quote). */
    static final int MIN_HAN = 40;
    /** A request with at most this share of Han characters counts as written without them. */
    static final double REQUEST_HAN_MAX = 0.05;

    private static final java.util.regex.Pattern LATIN_WORD = java.util.regex.Pattern.compile(
            "\\p{IsLatin}+(?:['’]\\p{IsLatin}+)?");
    private static final java.util.regex.Pattern REQUEST_START = java.util.regex.Pattern.compile(
            "(?iu)^(?:please|bitte)?\\s*(?:what|when|where|which|who|whom|whose|why|how|is|are|was|were|do|does|did|can|could|should|would|will|shall|may|might|draft|explain|summari[sz]e|review|analy[sz]e|list|compare|describe|tell|show|write|prepare|create|translate|check|assess|evaluate|identify|find|give|provide|help|revise|amend|redraft|rewrite|read|extract|calculate|compute|advise|recommend|clarify|outline|discuss|define|answer|respond|entwirf|erkl[aä]r\\w*|pr[uü]f\\w*)\\b");
    private static final java.util.regex.Pattern DECLARATIVE = java.util.regex.Pattern.compile(
            "(?iu)^(?:i|you|we|they|he|she|it|this|that|these|those|there)\\b[^.!?\\n]{0,100}?\\b(?:am|is|are|was|were|be|been|being|have|has|had|seem|seems|seemed|need|needs|want|wants|like|likes|mean|means|allow|allows|contain|contains|require|requires|provide|provides|state|states|apply|applies|govern|governs)\\b");
    private static final java.util.regex.Pattern PASTED_LEGAL_TEXT = java.util.regex.Pattern.compile(
            "(?iu)(?:^|\\n)\\s*(?:article|section|clause)\\s+\\d|\\b(?:party\\s+[ab]|seller|buyer|lessor|lessee|whereas|shall)\\b");
    private static final java.util.regex.Pattern CJK_TARGET = java.util.regex.Pattern.compile(
            "(?iu)\\b(?:in|into)\\s+(?:simplified\\s+|traditional\\s+)?(?:chinese|mandarin|japanese|korean)\\b"
                    + "|(?:用|以|使用)\\s*(?:中文|汉语|漢語|日文|日语|日語|韓文|韓語|韩语)"
                    + "|(?:中文|汉语|漢語|日本語|韓国語|한국어|한글)\\s*(?:回答|回覆|回复|作答|撰写|撰寫|书写|書寫|翻译|翻譯|で|로)"
                    + "|日本語で|韓国語で|한국어로|한글로");
    private static final java.util.regex.Pattern CHINESE_DRAFT = java.util.regex.Pattern.compile(
            "(?iu)\\b(?:draft|write|prepare|compose|create)\\s+(?:a|an|the)?\\s*(?:\\p{IsLatin}+[-\\s]+){0,2}?"
                    + "(?:chinese|mandarin)(?!\\s+(?:law|legal|jurisdiction|market|party|company|client))\\b");
    private static final java.util.regex.Pattern DRAFT_STRUCTURE = java.util.regex.Pattern.compile(
            "(?:^|\\n)\\s*(?:第[一二三四五六七八九十百0-9]+[条章节]|[一二三四五六七八九十]+、)");
    private static final java.util.regex.Pattern HAN_SENTENCE = java.util.regex.Pattern.compile(
            "\\p{IsHan}{2,}\\s*[。！？!?]|请|請|帮|幫|麻烦|煩|分析|审查|審查|解释|解釋|总结|總結|翻译|翻譯|起草|撰写|撰寫|回答|回复|回覆|说明|說明|比较|比較|列出|提取|修改|润色|潤色|检查|檢查|评估|評估|判断|判斷|阅读|閱讀|是否|什么|什麼|怎么|怎麼|为什么|為什麼|能否|可否|需要|应该|應該|一下|这份|這份|这个|這個|以下|下面|上述|根据|根據|按照|告诉我|告訴我|我方|我们|我們|我要|我想|请你|請你|可以|把");
    /** Words that exist in English only, not in French, German, Dutch or Spanish ("clause", "die", "is" would mislead). */
    private static final java.util.regex.Pattern ENGLISH_ONLY = java.util.regex.Pattern.compile(
            "(?iu)\\b(?:the|this|these|those|please|what|why|how|when|where|which|who|does|did|could|should|would|shall|with|and|our|their|your|into|from|between|about)\\b");

    private ReplyLanguageCheck() {}

    /** True when the visible reply should be rewritten in the user's language. */
    static boolean needsRewrite(String userMessage, String appLocaleCode, String visibleReply) {
        String app = appLocaleCode == null ? "" : appLocaleCode.toLowerCase(java.util.Locale.ROOT);
        boolean cjkUi = app.startsWith("zh") || app.startsWith("ja") || app.startsWith("ko");
        if (CJK_TARGET.matcher(userMessage == null ? "" : userMessage).find() || cjkUi && hasHanSentence(userMessage)) return false;
        int[] req = count(userMessage);
        int reqLetters = req[0] + req[1];
        if (reqLetters == 0 || req[0] > REQUEST_HAN_MAX * reqLetters || req[2] > 0 || req[3] > 0
                || cjkUi && !hasLanguageBearingRequest(userMessage)) return false;
        int[] rep = count(visibleReply);
        int letters = rep[0] + rep[1];
        boolean chineseReply = rep[0] >= MIN_HAN && letters > 0 && rep[0] > HAN_SHARE * letters;
        return chineseReply && !isChineseDraftAnswer(userMessage, visibleReply);
    }

    private static boolean isChineseDraftAnswer(String message, String visibleReply) {
        return message != null && visibleReply != null && CHINESE_DRAFT.matcher(message).find()
                && DRAFT_STRUCTURE.matcher(visibleReply).find();
    }

    private static boolean hasHanSentence(String message) {
        return message != null && HAN_SENTENCE.matcher(message).find();
    }

    private static boolean hasLanguageBearingRequest(String message) {
        if (message == null) return false;
        String text = message.strip();
        var words = LATIN_WORD.matcher(text);
        int count = 0;
        while (words.find()) count++;
        if (count < 4) return false;
        boolean request = REQUEST_START.matcher(text).find();
        boolean question = text.indexOf('?') >= 0 || text.indexOf('？') >= 0;
        if (!request && !question && (PASTED_LEGAL_TEXT.matcher(text).find() || text.contains("\n") || text.contains("\r"))) return false;
        return request || question || DECLARATIVE.matcher(text).find();
    }

    /** "English" when the message clearly is; null = do not name a language, a wrong name is worse than none. */
    static String requestLanguageName(String userMessage) {
        return userMessage != null && ENGLISH_ONLY.matcher(userMessage).results().count() >= 2 ? "English" : null;
    }

    /** {Han characters, Latin letters, kana, Hangul}; the first two positions are also used by chat suggestions. */
    static int[] count(String text) {
        int han = 0, latin = 0, kana = 0, hangul = 0;
        if (text == null) return new int[] {0, 0, 0, 0};
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            if (script == Character.UnicodeScript.HAN) han++;
            else if (Character.isLetter(cp) && script == Character.UnicodeScript.LATIN) latin++;
            else if (script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA) kana++;
            else if (script == Character.UnicodeScript.HANGUL) hangul++;
        }
        return new int[] {han, latin, kana, hangul};
    }
}
