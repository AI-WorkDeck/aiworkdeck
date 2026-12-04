// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.pack.BuildProfile;

import java.util.regex.Pattern;

/**
 * Build-profile switches inside prompt fragments (Clean Enterprise Build, dev-board#1941).
 * {@code <!--std-->…<!--/std-->} is kept in the standard build and dropped in the clean build;
 * {@code <!--clean-->…<!--/clean-->} is the other way round. The tags themselves never reach the model, so the
 * standard text is byte-identical to the fragment without tags.
 */
public final class PromptProfile {

    private static final Pattern STD = Pattern.compile("<!--std-->(.*?)<!--/std-->", Pattern.DOTALL);
    private static final Pattern CLEAN = Pattern.compile("<!--clean-->(.*?)<!--/clean-->", Pattern.DOTALL);

    public static String apply(String text) {
        return apply(text, BuildProfile.isClean());
    }

    static String apply(String text, boolean clean) {
        if (text == null || !text.contains("<!--")) return text;
        return clean
                ? CLEAN.matcher(STD.matcher(text).replaceAll("")).replaceAll("$1")
                : STD.matcher(CLEAN.matcher(text).replaceAll("")).replaceAll("$1");
    }

    private PromptProfile() {}
}
