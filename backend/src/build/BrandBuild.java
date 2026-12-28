// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Run by pom.xml in every build, not part of the jar: BrandBuild (chosen brand folder) (default brand folder) (output file).
 * Writes "otherBrand=(id)" when the chosen brand.json has another id than the default brand, else "otherBrand=". BrandConfig
 * lifts the free limits only when this id is also the one in the packaged brand.json. So the class needs no name of the
 * default brand, which would be in the jar of every other brand, and no missing or old file can lift our own limits.
 */
public class BrandBuild {

    /** A JSON string with the colon after it if there is one, or a bracket. */
    private static final Pattern PART = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"(\\s*:)?|([{\\[])|([}\\]])");

    public static void main(String[] args) throws IOException {
        String chosen = id(Path.of(args[0]));
        boolean ours = chosen.equalsIgnoreCase(id(Path.of(args[1])));
        Path out = Path.of(args[2]);
        Files.createDirectories(out.getParent());
        Files.writeString(out, "otherBrand=" + (ours ? "" : chosen) + "\n");
    }

    /** The "id" of the outer object; those of inner objects do not count. */
    private static String id(Path brand) throws IOException {
        Matcher part = PART.matcher(Files.readString(brand.resolve("brand.json")));
        int depth = 0;
        for (boolean next = false; part.find(); ) {
            if (part.group(3) != null) depth++;
            else if (part.group(4) != null) depth--;
            else if (next && part.group(2) == null && !part.group(1).isBlank()) return part.group(1);
            next = depth == 1 && part.group(2) != null && part.group(1).equals("id");
        }
        throw new IOException(brand.resolve("brand.json") + " has no \"id\"");
    }
}
