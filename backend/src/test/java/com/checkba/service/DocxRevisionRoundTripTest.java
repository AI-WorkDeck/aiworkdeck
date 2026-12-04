// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Backend DOCX read/write path that touches tracked changes (dev-board#1939): redaction
 * (SensitiveOoxml + the POI re-save in SensitiveService.writeDocx) and restore. Lawyers redact
 * drafts that carry pending revisions, so both directions must keep every revision: same kind,
 * author, date (the backend never re-stamps dates, so they must match exactly) and order;
 * redacted text must not survive inside w:delText either; and restore must give back the
 * original revisions exactly. The LOWA engine counterpart is frontend/tests/lowa-e2e/revision-roundtrip.mjs.
 */
class DocxRevisionRoundTripTest {
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final Set<String> TRACKED = Set.of("ins", "del", "moveFrom", "moveTo");
    private static final String PASSWORD = "test-passphrase-2026";
    /** Terms inside insertions (one crossing into untracked text), a nested deletion, a table cell and a comment of the synthetic fixture. */
    private static final List<String> TERMS = List.of("应于三十日", "临时插入", "含税", "付款账户", "新增的通知", "甲方");

    @TempDir Path dir;
    private final SensitiveService service = new SensitiveService();

    @ParameterizedTest
    @ValueSource(strings = {
            "../fixtures/contracts/revision-roundtrip.docx",
            "../fixtures/contracts/with-revisions.docx",
            "src/test/resources/merge/b13-rc086/other.docx",
            "../frontend/tests/lowa-e2e/fixtures/merge/b13b-real/main.docx",
            "../frontend/tests/lowa-e2e/fixtures/comment-batch-revisions.docx",
    })
    void redactionAndRestoreKeepEveryRevision(String fixture) throws Exception {
        Path source = dir.resolve("source.docx");
        Files.copy(Path.of(fixture), source);
        List<String[]> before = records(source);
        assertFalse(before.isEmpty(), "fixture must carry tracked changes");

        var redacted = service.processFile(source.toString(),
                new SensitiveService.Options(List.of(), "TOKEN", TERMS, List.of(), PASSWORD));
        List<String[]> masked = records(Path.of(redacted.path()));
        assertEquals(shape(before), shape(masked), "redaction must keep kind/author/date/order of every revision");
        for (String[] r : masked) for (String term : TERMS) {
            assertFalse(r[5].contains(term), "redacted term left inside a " + r[0] + ": " + r[5]);
        }
        for (String c : comments(Path.of(redacted.path()))) for (String term : TERMS) assertFalse(c.contains(term), c);

        if (redacted.recoveryKit().isEmpty()) return; // nothing matched in this fixture
        var restored = service.restoreFile(redacted.path(), redacted.recoveryKit(), PASSWORD);
        assertEquals(List.of(), restored.unresolved(), "every placeholder restores");
        assertEquals(text(before), text(records(Path.of(restored.path()))), "restore gives back the original revisions exactly");
        assertEquals(comments(source), comments(Path.of(restored.path())));
    }

    /**
     * A term that crosses a tracked-change edge (「应于」 untracked + 「三十日」 a pending insertion,
     * found 2026-12-04) is still recognised as one term, but each part is replaced inside its own
     * revision: the insertion keeps a placeholder of its own, no part of the term survives, and
     * restore puts every part back into the revision it came from. MASK and TOKEN alike.
     */
    @ParameterizedTest
    @ValueSource(strings = {"TOKEN", "MASK"})
    void termAcrossARevisionEdgeStaysInsideEachRevision(String mode) throws Exception {
        Path source = dir.resolve("source.docx");
        Files.copy(Path.of("../fixtures/contracts/revision-roundtrip.docx"), source);
        List<String[]> before = records(source);
        var redacted = service.processFile(source.toString(),
                new SensitiveService.Options(List.of(), mode, List.of("应于三十日"), List.of(), PASSWORD));
        Path out = Path.of(redacted.path());
        List<String[]> masked = records(out);
        assertEquals(shape(before), shape(masked));
        String first = masked.get(0)[5];
        assertEquals("ins", masked.get(0)[0]);
        assertFalse(first.isEmpty(), "the insertion keeps its own placeholder");
        assertFalse(first.contains("三十日"), first);
        String body = new String(part(out, "word/document.xml").getDocumentElement().getTextContent());
        assertFalse(body.contains("应于"), "untracked part redacted");
        assertFalse(body.contains("三十日"), "inserted part redacted");
        if (mode.equals("MASK")) return;
        var restored = service.restoreFile(redacted.path(), redacted.recoveryKit(), PASSWORD);
        assertEquals(List.of(), restored.unresolved());
        assertEquals(text(before), text(records(Path.of(restored.path()))));
        assertTrue(part(Path.of(restored.path()), "word/document.xml").getDocumentElement().getTextContent().contains("甲方应于三十日"));
    }

    private static List<String> shape(List<String[]> records) {
        return records.stream().map(r -> String.join("|", r[0], r[1], r[2], r[3], r[4])).toList();
    }

    private static List<String> text(List<String[]> records) {
        return records.stream().map(r -> String.join("|", r)).toList();
    }

    /** kind, where (run / mark / row), nested, author, date, covered text — document order. */
    static List<String[]> records(Path docx) throws Exception {
        List<String[]> out = new ArrayList<>();
        walk(part(docx, "word/document.xml").getDocumentElement(), out);
        return out;
    }

    private static void walk(Node node, List<String[]> out) {
        for (Node c = node.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (!(c instanceof Element e) || !W.equals(e.getNamespaceURI())) continue;
            String local = e.getLocalName();
            if (TRACKED.contains(local) || local.equals("rPrChange") || local.equals("pPrChange")) {
                Node parent = e.getParentNode();
                String where = "rPr".equals(parent.getLocalName()) && "pPr".equals(parent.getParentNode().getLocalName()) ? "mark"
                        : "trPr".equals(parent.getLocalName()) ? "row" : "run";
                boolean nested = false;
                for (Node p = parent; p != null; p = p.getParentNode()) {
                    if (W.equals(p.getNamespaceURI()) && ("ins".equals(p.getLocalName()) || "del".equals(p.getLocalName()))) nested = true;
                }
                String text = TRACKED.contains(local) ? textOf(e) : "";
                out.add(new String[]{local, where, String.valueOf(nested), e.getAttributeNS(W, "author"), e.getAttributeNS(W, "date"), text});
                if (!TRACKED.contains(local)) continue;
            }
            walk(e, out);
        }
    }

    private static String textOf(Element e) {
        StringBuilder s = new StringBuilder();
        var all = e.getElementsByTagNameNS(W, "*");
        for (int i = 0; i < all.getLength(); i++) {
            String l = all.item(i).getLocalName();
            if (l.equals("t") || l.equals("delText")) s.append(all.item(i).getTextContent());
        }
        return s.toString();
    }

    private static List<String> comments(Path docx) throws Exception {
        List<String> out = new ArrayList<>();
        try (ZipFile zip = new ZipFile(docx.toFile())) {
            if (zip.getEntry("word/comments.xml") == null) return out;
        }
        var list = part(docx, "word/comments.xml").getElementsByTagNameNS(W, "comment");
        for (int i = 0; i < list.getLength(); i++) {
            Element c = (Element) list.item(i);
            out.add(c.getAttributeNS(W, "author") + "|" + textOf(c));
        }
        return out;
    }

    private static org.w3c.dom.Document part(Path docx, String name) throws Exception {
        byte[] bytes;
        try (ZipFile zip = new ZipFile(docx.toFile()); var in = zip.getInputStream(zip.getEntry(name))) {
            bytes = in.readAllBytes();
        }
        var factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }
}
