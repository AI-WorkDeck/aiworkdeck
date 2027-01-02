// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * dev-board#3200: words that are still in the file, but that Word no longer shows or shows lying on their side. The
 * editor puts these back on export (docxBoxLook.js); this is what notices when it could not. Part of {@link DocxTextGuard},
 * which counts words only.
 *
 * <p>Only what the engine does by itself counts, never a change as such, so what the user sets passes:
 * <ul><li>the four margins of a vertical text box each under the name of the next side;
 * <li>vertical text in a group or in a turned box that became horizontal (the editor has no command for that);
 * <li>the sign of a note in Symbol or Wingdings that has its font in the text, but no longer in the note.</ul>
 * A box is known by its text. One whose text is gone or edited is not judged here.
 */
final class DocxLookGuard {
    private DocxLookGuard() {}

    /** A text box: the part it is in, its text without spaces and as it reads, "horz" or the direction, left/top/right/bottom margin in EMU, in a group or turned. */
    record Box(String story, String text, String shown, String direction, long[] margins, boolean held) {}

    /** The sign of a note without its font; story: footnotes or endnotes. */
    record Sign(String story, String text) {}

    /** What there is to compare: the text boxes, and the signs of notes that are without their font. */
    record Looks(List<Box> boxes, List<Sign> bareSigns) {
        static final Looks NONE = new Looks(List.of(), List.of());
    }

    private static final Pattern PARTS = Pattern.compile("word/(?:document|header\\d*|footer\\d*|footnotes|endnotes)\\.xml");
    private static final Set<String> SIGN_FONTS = Set.of("Symbol", "Webdings", "Wingdings", "Wingdings 2", "Wingdings 3", "Marlett");
    /** Margins are kept in hundredths of a millimetre (360 EMU) or twips (635 EMU) on the way. */
    private static final long ROUNDING = 700;

    static Looks read(ZipFile zip) throws IOException, XMLStreamException {
        List<Box> boxes = new ArrayList<>();
        Map<String, String> cited = new HashMap<>(), noted = new HashMap<>();
        List<Sign> bare = new ArrayList<>();
        List<String> notes = new ArrayList<>(), texts = new ArrayList<>();
        zip.stream().map(ZipEntry::getName).filter(name -> PARTS.matcher(name).matches()).forEach(name -> (name.endsWith("notes.xml") ? notes : texts).add(name));
        for (List<String> names : List.of(texts, notes)) {
            for (String name : names) {
                ZipEntry entry = zip.getEntry(name);
                // Most files have nothing of this; then the part is not parsed a second time.
                if (names == texts || cited.isEmpty()) try (InputStream in = zip.getInputStream(entry)) { if (!mentions(in)) continue; }
                Part part = new Part(name.replaceAll("^word/|\\d*\\.xml$", "").replace("document", "body"));
                try (InputStream in = zip.getInputStream(entry)) { part.read(in); }
                boxes.addAll(part.boxes);
                cited.putAll(part.cited);
                noted.putAll(part.noted);
                bare.addAll(part.bare);
            }
        }
        for (Map.Entry<String, String> sign : cited.entrySet()) {
            String note = noted.get(sign.getKey());
            // "s" + text: written as a sign; "t" + text: as an ordinary letter.
            if (note != null && note.startsWith("t" + sign.getValue())) bare.add(new Sign(storyOf(sign.getKey()), sign.getValue()));
        }
        return boxes.isEmpty() && bare.isEmpty() ? Looks.NONE : new Looks(boxes, bare);
    }

    private static String storyOf(String note) { return note.startsWith("endnote") ? "endnotes" : "footnotes"; }

    static List<DocxTextGuard.Loss> compare(Looks before, Looks after) {
        List<DocxTextGuard.Loss> losses = new ArrayList<>();
        for (Box was : before.boxes()) {
            if (was.direction().equals("horz") || was.text().isEmpty()) continue;
            boolean gone = false;
            for (Box now : after.boxes()) {
                if (!now.story().equals(was.story()) || !now.text().equals(was.text())) continue;
                gone = was.held() && now.direction().equals("horz") || turned(was, now);
                if (!gone) break;
            }
            if (gone) losses.add(new DocxTextGuard.Loss(was.story(), was.shown(), ""));
        }
        List<Sign> bare = new ArrayList<>(after.bareSigns());
        before.bareSigns().forEach(bare::remove);
        for (Sign sign : bare) losses.add(new DocxTextGuard.Loss(sign.story(), sign.text(), ""));
        return losses;
    }

    /**
     * Whether the margins have moved on to other sides of the box, and that makes a difference. Each save moves them one
     * side further, so a file saved more than once may have them two or three sides on.
     */
    private static boolean turned(Box was, Box now) {
        long[] m = was.margins();
        if (same(now.margins(), m)) return false;
        for (int by = 1; by < 4; by++) {
            if (same(now.margins(), new long[]{m[by], m[(by + 1) % 4], m[(by + 2) % 4], m[(by + 3) % 4]})) return true;
        }
        return false;
    }

    private static boolean same(long[] a, long[] b) {
        for (int i = 0; i < 4; i++) if (Math.abs(a[i] - b[i]) > ROUNDING) return false;
        return true;
    }

    private static final byte[][] SOUGHT = {":bodyPr".getBytes(StandardCharsets.US_ASCII), "layout-flow".getBytes(StandardCharsets.US_ASCII),
            "customMarkFollows".getBytes(StandardCharsets.US_ASCII)};

    /** Whether a part has a text box (of any direction: a vertical one may have come out horizontal) or a note with a sign of its own. */
    private static boolean mentions(InputStream in) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int kept = 0;
        for (int n; (n = in.readNBytes(buffer, kept, buffer.length - kept)) > 0;) {
            int size = kept + n;
            for (int i = 0; i < size; i++) {
                if (buffer[i] != ':' && buffer[i] != 'l' && buffer[i] != 'c') continue;
                for (byte[] sought : SOUGHT) {
                    if (at(buffer, i, size, sought)) return true;
                }
            }
            // The end may hold the start of one: seen again with what follows.
            kept = Math.min(size, 32);
            System.arraycopy(buffer, size - kept, buffer, 0, kept);
        }
        return false;
    }

    private static boolean at(byte[] in, int from, int size, byte[] sought) {
        if (from + sought.length > size) return false;
        for (int i = 0; i < sought.length; i++) if (in[from + i] != sought[i]) return false;
        return true;
    }

    /** One part, read once. */
    private static final class Part {
        final List<Box> boxes = new ArrayList<>();
        /** Kind and id of a note -> its sign in the text; -> what the note starts with. */
        final Map<String, String> cited = new HashMap<>(), noted = new HashMap<>();
        final List<Sign> bare = new ArrayList<>();

        private static final class Open {
            final StringBuilder text = new StringBuilder();
            String direction = "horz";
            long[] margins = {91440, 45720, 91440, 45720};
            boolean held;
        }

        private final String story;
        private final Deque<Open> open = new ArrayDeque<>();
        private int groups;
        private String note, reference, font, otherFont;
        private boolean properties, inText, signed;
        private final StringBuilder run = new StringBuilder();

        Part(String story) { this.story = story; }

        void read(InputStream in) throws XMLStreamException {
            XMLStreamReader r = DocxTextGuard.XML.createXMLStreamReader(in);
            int skip = 0;
            while (r.hasNext()) {
                int event = r.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    // The old copy beside a drawing; the font a run had before a tracked change of format.
                    if (skip > 0 || r.getLocalName().equals("Fallback") || r.getLocalName().equals("rPrChange")) skip++;
                    else start(r);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (skip > 0) skip--; else end(r.getLocalName());
                } else if (event == XMLStreamConstants.CHARACTERS && inText && skip == 0) {
                    run.append(r.getText());
                    if (!open.isEmpty()) open.peek().text.append(r.getText());
                }
            }
        }

        private void start(XMLStreamReader r) {
            switch (r.getLocalName()) {
                case "wgp", "group" -> groups++;
                case "wsp" -> open();
                case "textbox" -> {
                    Open box = open();
                    String style = attr(r, "style"), inset = attr(r, "inset");
                    if (style != null && style.replace(" ", "").contains("layout-flow:vertical")) {
                        box.direction = style.contains("bottom-to-top") ? "vert270" : style.contains("ideographic") ? "eaVert" : "vert";
                    }
                    String[] sides = inset == null ? new String[0] : inset.split(",", -1);
                    for (int i = 0; i < 4 && i < sides.length; i++) box.margins[i] = emu(sides[i], box.margins[i]);
                }
                case "xfrm" -> {
                    String turn = attr(r, "rot");
                    if (!open.isEmpty() && turn != null && !turn.equals("0")) open.peek().held = true;
                }
                case "bodyPr" -> {
                    if (open.isEmpty()) return;
                    Open box = open.peek();
                    String direction = attr(r, "vert");
                    if (direction != null) box.direction = direction;
                    String[] names = {"lIns", "tIns", "rIns", "bIns"};
                    for (int i = 0; i < 4; i++) box.margins[i] = number(attr(r, names[i]), box.margins[i]);
                }
                case "footnote", "endnote" -> note = attr(r, "id");
                case "r" -> { run.setLength(0); font = otherFont = null; reference = null; signed = false; }
                case "rPr" -> properties = true;
                case "rFonts" -> { if (properties) { font = attr(r, "ascii"); otherFont = attr(r, "hAnsi"); } }
                case "footnoteReference", "endnoteReference" -> {
                    String own = attr(r, "customMarkFollows");
                    if (own == null || own.equals("0") || own.equals("false") || own.equals("off")) return;
                    reference = r.getLocalName().replace("Reference", "") + ":" + attr(r, "id");
                    run.setLength(0);
                }
                case "sym" -> {
                    String code = attr(r, "char");
                    if (code == null) return;
                    try { run.append((char) Integer.parseInt(code, 16)); } catch (NumberFormatException ignored) { return; }
                    signed |= isSignFont(attr(r, "font"));
                }
                case "t" -> inText = true;
                default -> { }
            }
        }

        private void end(String name) {
            switch (name) {
                case "wgp", "group" -> groups--;
                case "wsp", "textbox" -> {
                    if (open.isEmpty()) return;
                    Open box = open.pop();
                    String shown = box.text.toString().strip();
                    boxes.add(new Box(story, shown.replaceAll("[\\s\\u00A0]+", ""), shown.length() > 80 ? shown.substring(0, 80) + "…" : shown, box.direction, box.margins, box.held));
                }
                case "footnote", "endnote" -> note = null;
                case "rPr" -> properties = false;
                case "t" -> inText = false;
                case "r" -> run();
                default -> { }
            }
        }

        /** A sign counts the same from the private range or as the letter on its key. */
        private void run() {
            String text = run.toString();
            StringBuilder plain = new StringBuilder();
            boolean fromPrivate = false;
            for (char c : text.toCharArray()) {
                boolean its = c >= '\uF000' && c <= '\uF0FF';
                fromPrivate |= its;
                plain.append(its ? (char) (c - 0xF000) : c);
            }
            // Word takes the font of the private range from hAnsi, that of a plain letter from ascii.
            boolean sign = signed || isSignFont(font) || fromPrivate && isSignFont(otherFont);
            if (reference != null && !text.isEmpty()) {
                if (sign) cited.put(reference, plain.toString()); else if (fromPrivate) bare.add(new Sign(storyOf(reference), plain.toString()));
            }
            if (note != null && !text.isBlank()) noted.putIfAbsent(story.replace("notes", "note") + ":" + note, (sign ? "s" : "t") + plain);
            reference = null;
            run.setLength(0);
        }

        private static boolean isSignFont(String name) { return name != null && SIGN_FONTS.contains(name); }

        private Open open() {
            Open box = new Open();
            box.held = groups > 0;
            open.push(box);
            return box;
        }

        private static String attr(XMLStreamReader r, String local) {
            for (int i = 0; i < r.getAttributeCount(); i++) if (local.equals(r.getAttributeLocalName(i))) return r.getAttributeValue(i);
            return null;
        }

        private static long number(String value, long otherwise) {
            try { return value == null ? otherwise : Long.parseLong(value.trim()); } catch (NumberFormatException odd) { return otherwise; }
        }

        private static final Pattern LENGTH = Pattern.compile("(-?[\\d.]+)(pt|mm|cm|in|)");

        private static long emu(String value, long otherwise) {
            Matcher m = LENGTH.matcher(value.trim());
            if (!m.matches()) return otherwise;
            int unit = switch (m.group(2)) { case "pt" -> 12700; case "mm" -> 36000; case "cm" -> 360000; case "in" -> 914400; default -> 1; };
            try { return Math.round(Double.parseDouble(m.group(1)) * unit); } catch (NumberFormatException odd) { return otherwise; }
        }
    }
}
