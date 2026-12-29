// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import com.checkba.testsupport.FakeDesktopServices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2226: what the backend makes of the desktop app's answers. */
class LocalServiceStarterTest {

    private FakeDesktopServices desktop;

    @BeforeEach
    void setUp() throws Exception {
        desktop = new FakeDesktopServices();
    }

    @AfterEach
    void tearDown() {
        desktop.close();
    }

    @Test
    void asksForEveryServiceWithTheLaunchToken() {
        assertNull(desktop.starter().ensure("mineru-service", "pptx-service"));
        assertEquals(List.of("mineru-service", "pptx-service"), desktop.asked);
        assertEquals(List.of("launch-token"), desktop.tokens);
    }

    @Test
    void aFailedStartReturnsTheSentenceForTheUser() {
        desktop.failsToStart("mineru-service", "This component could not start.");
        assertEquals("This component could not start.", desktop.starter().ensure("mineru-service", "pptx-service"));
    }

    @Test
    void aComponentThatIsNotInstalledIsNotAFailedStart() {
        desktop.notInstalled("mineru-service");
        assertNull(desktop.starter().ensure("mineru-service", "pptx-service"));
    }

    @Test
    void anUnusableAnswerLeavesTheDecisionToTheRequestItself() {
        desktop.status = 403;
        desktop.failsToStart("pptx-service", "ignored");
        LocalServiceStarter starter = desktop.starter();
        assertNull(starter.ensure("pptx-service"));
        desktop.close();
        assertNull(starter.ensure("pptx-service"));
    }

    @Test
    void aClickIsReportedWithTheTokenAndStartsNothing() {
        LocalServiceStarter starter = desktop.starter();
        starter.userAsked("asr-service");
        assertEquals(List.of("asr-service"), desktop.clicked);
        assertEquals(List.of("launch-token"), desktop.tokens);
        assertEquals(List.of(), desktop.asked);
        desktop.close();
        assertDoesNotThrow(() -> starter.userAsked("asr-service"), "the request itself then says what is wrong");
        assertDoesNotThrow(() -> LocalServiceStarter.NONE.userAsked("asr-service"));
    }

    @Test
    void withoutTheDesktopAppNothingIsAsked() {
        assertFalse(LocalServiceStarter.NONE.enabled());
        assertNull(LocalServiceStarter.NONE.ensure("pptx-service"));
    }

    @Test
    void leasesAreCountedPerServiceAndClosingTwiceCountsOnce() {
        LocalServiceStarter starter = desktop.starter();
        LocalServiceStarter.Lease first = starter.use("asr-service");
        LocalServiceStarter.Lease second = starter.use("asr-service");
        assertTrue(starter.inUse("asr-service"));
        assertFalse(starter.inUse("kokoro-service"));
        first.close();
        first.close();
        assertTrue(starter.inUse("asr-service"));
        second.close();
        assertFalse(starter.inUse("asr-service"));
    }
}
