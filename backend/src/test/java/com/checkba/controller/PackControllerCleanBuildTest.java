// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.pack.BuildProfile;
import com.checkba.service.pack.ModelPresence;
import com.checkba.service.pack.NativePackService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** Clean Enterprise Build: the optional-components endpoint offers no card for an excluded sidecar (dev-board#1941). */
class PackControllerCleanBuildTest {

    @AfterEach
    void standardProfile() {
        System.clearProperty(BuildProfile.PROPERTY);
    }

    @Test
    @DisplayName("clean: cards for mineru and asr only; pptx and kokoro are listed as excluded, so nothing prompts a download")
    void cleanListsTwoCardsAndNamesTheExcluded() {
        System.setProperty(BuildProfile.PROPERTY, "clean");
        NativePackService packs = mock(NativePackService.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        List<Map<String, Object>> cards = PackController.optionalComponentViews(packs, mock(ModelPresence.class));
        assertEquals(List.of("mineru-runtime", "asr-runtime"), cards.stream().map(c -> c.get("packId")).toList());
        List<Map<String, Object>> excluded = PackController.excludedComponentViews();
        assertEquals(List.of("pptx-runtime", "kokoro-runtime"), excluded.stream().map(c -> c.get("packId")).toList());
        assertEquals("pptx-service", excluded.get(0).get("service"));
    }

    @Test
    @DisplayName("standard: four cards and nothing excluded")
    void standardIsUnchanged() {
        System.clearProperty(BuildProfile.PROPERTY);
        if (System.getenv(BuildProfile.ENV) != null) return; // a CI shell that sets the variable would change the answer
        NativePackService packs = mock(NativePackService.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        assertEquals(4, PackController.optionalComponentViews(packs, mock(ModelPresence.class)).size());
        assertEquals(0, PackController.excludedComponentViews().size());
    }
}
