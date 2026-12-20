// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import org.apache.poi.hsmf.MAPIMessage;
import org.jsoup.Jsoup;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/** Local email parsing. Attachments are listed, never extracted, opened or recursively parsed. */
public final class EmailDocumentParser {
    static final int MAX_BYTES = 10 * 1024 * 1024;
    static final int MAX_PARTS = 256;
    static final int MAX_DEPTH = 12;
    static final int MAX_TEXT = 2_000_000;

    private EmailDocumentParser() {}

    public static String read(String extension, byte[] bytes) throws Exception {
        if (bytes == null || bytes.length == 0) throw new IOException("empty email");
        if (bytes.length > MAX_BYTES) throw new LimitException();
        return "msg".equals(extension) ? msg(bytes) : eml(bytes);
    }

    private static String eml(byte[] bytes) throws Exception {
        var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(bytes));
        if (message.getHeader("From") == null && message.getHeader("Subject") == null
                && message.getHeader("Content-Type") == null) throw new IOException("missing mail headers");
        StringBuilder result = new StringBuilder();
        for (String name : new String[]{"From", "To", "Cc", "Date", "Subject"}) {
            String value = message.getHeader(name, ", ");
            header(result, name, value == null ? "" : jakarta.mail.internet.MimeUtility.decodeText(value));
        }
        Budget budget = new Budget();
        String body = part(message, 0, budget);
        result.append('\n').append(body).append('\n').append(budget.attachments);
        return result.toString();
    }

    private static String part(Part part, int depth, Budget budget) throws Exception {
        if (depth > MAX_DEPTH || ++budget.parts > MAX_PARTS) throw new LimitException();
        String filename = part.getFileName();
        if (filename != null) filename = MimeUtility.decodeText(filename);
        if (filename != null || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())
                || part.isMimeType("message/*")
                || (!part.isMimeType("multipart/*") && !part.isMimeType("text/plain") && !part.isMimeType("text/html"))) {
            // Stream/count decoded bytes with a global bound; filenames remain inert text.
            long size = 0;
            try (var input = part.getInputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = input.read(buffer)) != -1;) {
                    size += n;
                    budget.consume(n);
                }
            }
            header(budget.attachments, "Attachment", (filename == null ? "(unnamed)" : filename) + " [bytes=" + size + "]");
            return "";
        }
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            if (multipart.getCount() > MAX_PARTS - budget.parts) throw new LimitException();
            boolean alternative = part.isMimeType("multipart/alternative");
            StringBuilder combined = new StringBuilder();
            String plain = null, fallback = "";
            for (int i = 0; i < multipart.getCount(); i++) {
                Part child = multipart.getBodyPart(i);
                String text = part(child, depth + 1, budget);
                if (alternative) {
                    if (child.isMimeType("text/plain") && !text.isBlank()) plain = text;
                    if (!text.isBlank()) fallback = text;
                } else combined.append(text).append('\n');
            }
            return alternative ? (plain == null ? fallback : plain) : combined.toString();
        }
        if (!part.isMimeType("text/plain") && !part.isMimeType("text/html")) return "";
        byte[] content;
        try (var input = part.getInputStream()) {
            content = input.readNBytes(MAX_TEXT + 1);
        }
        if (content.length > MAX_TEXT) throw new LimitException();
        budget.consume(content.length);
        String charset = new ContentType(part.getContentType()).getParameter("charset");
        String text = new String(content, bodyCharset(charset));
        String body = part.isMimeType("text/html") ? htmlText(text) : text;
        budget.textChars += body.length();
        if (budget.textChars > MAX_TEXT) throw new LimitException();
        return body;
    }

    private static Charset bodyCharset(String name) {
        if (name == null || name.isBlank()) return StandardCharsets.UTF_8;
        String javaName = MimeUtility.javaCharset(name.trim());
        if ("gb2312".equalsIgnoreCase(javaName) || "gbk".equalsIgnoreCase(javaName)) javaName = "GB18030";
        try {
            return Charset.forName(javaName);
        } catch (java.nio.charset.IllegalCharsetNameException | java.nio.charset.UnsupportedCharsetException e) {
            return StandardCharsets.UTF_8;
        }
    }

    private static String msg(byte[] bytes) throws Exception {
        try (var fs = new org.apache.poi.poifs.filesystem.POIFSFileSystem(new ByteArrayInputStream(bytes))) {
            inspectDirectory(fs.getRoot(), 0, new int[]{0});
            try (var message = new MAPIMessage(fs)) {
            message.setReturnNullOnMissingChunk(true);
            StringBuilder result = new StringBuilder();
            header(result, "From", message.getDisplayFrom());
            header(result, "To", message.getDisplayTo());
            header(result, "Cc", message.getDisplayCC());
            var date = message.getMessageDate();
            header(result, "Date", date == null ? "" : date.toInstant().toString());
            header(result, "Subject", message.getSubject());
            String body = message.getTextBody();
            if (body == null || body.isBlank()) body = htmlText(message.getHtmlBody());
            if (body.length() > MAX_TEXT) throw new LimitException();
            result.append('\n').append(body).append('\n');
            var attachments = message.getAttachmentFiles();
            if (attachments.length > MAX_PARTS) throw new LimitException();
            for (var attachment : attachments) {
                var name = attachment.getAttachLongFileName() != null ? attachment.getAttachLongFileName() : attachment.getAttachFileName();
                var data = attachment.getAttachData();
                header(result, "Attachment", (name == null ? "(unnamed)" : name.getValue())
                        + " [bytes=" + (data == null ? "unknown" : data.getValue().length) + "]");
            }
            return result.toString();
            }
        }
    }

    private static void inspectDirectory(org.apache.poi.poifs.filesystem.DirectoryEntry directory, int depth, int[] entries)
            throws LimitException {
        if (depth > MAX_DEPTH) throw new LimitException();
        for (var entry : directory) {
            if (++entries[0] > MAX_PARTS * 4) throw new LimitException();
            if (entry instanceof org.apache.poi.poifs.filesystem.DirectoryEntry child) inspectDirectory(child, depth + 1, entries);
        }
    }

    static String htmlText(String html) {
        if (html == null) return "";
        var doc = Jsoup.parse(html);
        doc.select("script,style,noscript,iframe,object,template").remove();
        return doc.text();
    }

    private static void header(StringBuilder out, String name, String value) {
        out.append(name).append(": ").append(value == null ? "" : value.replaceAll("[\\p{Cntrl}]", " ")).append('\n');
    }

    private static final class Budget {
        int parts;
        int textChars;
        long decoded;
        final StringBuilder attachments = new StringBuilder();
        void consume(int count) throws LimitException {
            decoded += count;
            if (decoded > MAX_BYTES) throw new LimitException();
        }
    }

    static final class LimitException extends IOException {}
}
