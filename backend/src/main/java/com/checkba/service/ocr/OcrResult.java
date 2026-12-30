// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ocr;

public class OcrResult {
    private String text;
    private String raw;

    public OcrResult() {
    }

    public OcrResult(String text, String raw) {
        this.text = text;
        this.raw = raw;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Readable text for a RecognizeAllText result. Aliyun's {@code content} joins the whole page into
     * one space-separated line; {@code raw.subImages[].blockInfo.blockDetails[]} carries the same
     * text one line per block, so prefer it (sub-images separated by a blank line) and fall back to
     * {@code content} when raw has no blocks. Both tiers serialize raw with camelCase field names.
     */
    /** Aliyun writes thousands separators as full-width commas ("4，200，000"); restore "4,200,000". */
    private static final java.util.regex.Pattern DIGIT_GROUP_COMMA =
            java.util.regex.Pattern.compile("(?<=\\d)，(?=\\d{3}(?!\\d))");

    public static String digitGroups(String text) {
        return text == null ? null : DIGIT_GROUP_COMMA.matcher(text).replaceAll(",");
    }

    private static final java.util.regex.Pattern EAST_ASIAN =
            java.util.regex.Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]");
    private static final java.util.regex.Pattern LATIN_COMMA =
            java.util.regex.Pattern.compile("(?<=[!-~”’])，(?=\\s*[!-~“‘])");

    /**
     * {@link #digitGroups} plus the full-width commas Aliyun puts into English text ("March 12， 2026").
     * Those are only replaced on a line without any Chinese, Japanese or Korean character, so ordinary
     * punctuation of such text stays, also next to a Latin word or number.
     *
     * @param next the following line ("" when there is none): it decides about a comma ending this line
     */
    static String commas(String line, String next) {
        String text = digitGroups(line);
        if (text.endsWith("，") && (text.matches("(?s)(?:.*\\D)?\\d{1,3}，") && next.matches("(?s)\\d{3}(?!\\d).*")
                || isLatin(text) && isLatin(next))) {
            text = text.substring(0, text.length() - 1) + ",";
        }
        return isLatin(text) ? LATIN_COMMA.matcher(text).replaceAll(",") : text;
    }

    private static boolean isLatin(String line) {
        return line.chars().anyMatch(c -> c < 128 && Character.isLetter(c)) && !EAST_ASIAN.matcher(line).find();
    }

    /** Cleaned text of every entry of blockDetails, in the same order. */
    static java.util.List<String> blockTexts(com.fasterxml.jackson.databind.JsonNode blockDetails) {
        java.util.List<String> texts = new java.util.ArrayList<>();
        for (int i = 0; i < blockDetails.size(); i++) {
            texts.add(commas(blockDetails.path(i).path("blockContent").asText("").strip(),
                    blockDetails.path(i + 1).path("blockContent").asText("").strip()));
        }
        return texts;
    }

    public static String lines(String raw, String content) {
        String fallback = content == null ? "" : digitGroups(content);
        if (raw == null || raw.isBlank()) return fallback;
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = MAPPER.readTree(raw);
        } catch (Exception e) {
            return fallback;
        }
        java.util.List<String> images = new java.util.ArrayList<>();
        for (var image : root.path("subImages")) {
            java.util.List<String> lines = new java.util.ArrayList<>();
            for (String line : blockTexts(image.path("blockInfo").path("blockDetails"))) {
                if (!line.isEmpty()) lines.add(line);
            }
            if (!lines.isEmpty()) images.add(String.join("\n", lines));
        }
        return images.isEmpty() ? fallback : String.join("\n\n", images);
    }

    public String getRaw() {
        return raw;
    }

    public void setRaw(String raw) {
        this.raw = raw;
    }
}
