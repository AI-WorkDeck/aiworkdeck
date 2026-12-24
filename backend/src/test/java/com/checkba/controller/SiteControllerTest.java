// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.site.SiteProfileService;
import com.checkba.service.site.SiteSwitchService;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class SiteControllerTest {

    /** 负责人决定不向客户端要时区（dev-board#2588）：回包里没有 requestTimeZone 这类开关。加字段时先核对这里。 */
    @Test
    void statusNeverAsksTheClientForItsTimeZone() {
        var status = new SiteController(mock(SiteProfileService.class), mock(SiteSwitchService.class)).status();
        assertEquals(Set.of("current", "pinned", "multiSite", "sites"), status.keySet());
    }
}
