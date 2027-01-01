// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.service.ai.memory.document.MemoryDocumentService;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;

/**
 * Finds the lines of a memory file that link to a note of one conversation, reading the file as a stream: a line is
 * kept as its digest, so neither the file nor a long line is held in memory. The topic lists and links are those of
 * {@link MemoryDocumentService#withLinksOnlyTo}, which takes the same lines out on the receiving computer.
 */
final class PrivateLinks {

    /** An index holds at most 128 K characters, which is fewer than 3,000 lines of this kind. */
    static final int MAX_LINES = 20_000;
    private static final int PIECE = 32 * 1024;
    private static final String START = MemoryDocumentService.LINKS_START;
    private static final String END = MemoryDocumentService.LINKS_END;
    /** Longer than any marker or link, so each is whole in the piece that is looked at. */
    private static final int LOOK_AHEAD = MemoryDocumentService.MAX_LINK_CHARS + 1;

    /** Digests of the lines with a private link: those with one inside a topic list, and all of them. */
    record Found(Set<String> inTopicList, Set<String> anywhere) {
        static final Found NONE = new Found(Set.of(), Set.of());
    }

    static final class TooMany extends RuntimeException {
        TooMany() {
            super(null, null, false, false);
        }
    }

    private final Predicate<String> privateUid;
    private final Set<String> inTopicList = new HashSet<>();
    private final Set<String> anywhere = new HashSet<>();
    private final MessageDigest line;
    private final byte[] chars = new byte[8 * 1024];
    private boolean topics;
    private boolean linkInTopics;
    private boolean link;

    private PrivateLinks(Predicate<String> privateUid) {
        this.privateUid = privateUid;
        try {
            line = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Found in(InputStream file, Predicate<String> privateUid) throws IOException {
        return new PrivateLinks(privateUid).read(new InputStreamReader(file, StandardCharsets.UTF_8));
    }

    private Found read(Reader in) throws IOException {
        char[] buf = new char[PIECE];
        String rest = "";
        for (boolean more = true; more; ) {
            int n = in.read(buf);
            more = n >= 0;
            String text = more ? rest + new String(buf, 0, n) : rest;
            rest = text.substring(scan(text, more ? text.length() - LOOK_AHEAD : text.length()));
        }
        endOfLine();
        return anywhere.isEmpty() ? Found.NONE : new Found(inTopicList, anywhere);
    }

    /** Looks at the characters before {@code limit} and returns where it stopped. */
    private int scan(String text, int limit) {
        Matcher m = null;
        int i = 0, lineFrom = 0;
        while (i < limit) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                add(text, lineFrom, i);
                endOfLine();
                lineFrom = ++i;
            } else if (c == '<' && text.startsWith(START, i)) {
                topics = true;
                i += START.length();
            } else if (c == '<' && text.startsWith(END, i)) {
                topics = false;
                i += END.length();
            } else if (c == ']' && text.startsWith("](", i)) {
                if (m == null) m = MemoryDocumentService.NOTE_LINK.matcher(text);
                if (m.region(i, text.length()).lookingAt()) {
                    if ("conversation".equals(m.group(1)) || privateUid.test(m.group(2))) {
                        link = true;
                        linkInTopics |= topics;
                    }
                    i = m.end();
                } else {
                    i++;
                }
            } else {
                i++;
            }
        }
        add(text, lineFrom, i);
        return i;
    }

    private void add(String text, int from, int to) {
        int n = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            chars[n++] = (byte) (c >> 8);
            chars[n++] = (byte) c;
            if (n == chars.length) {
                line.update(chars, 0, n);
                n = 0;
            }
        }
        line.update(chars, 0, n);
    }

    private void endOfLine() {
        if (link) {
            String digest = Base64.getEncoder().encodeToString(line.digest());
            anywhere.add(digest);
            if (linkInTopics) inTopicList.add(digest);
            if (anywhere.size() > MAX_LINES) throw new TooMany();
        } else {
            line.reset();
        }
        link = linkInTopics = false;
    }
}
