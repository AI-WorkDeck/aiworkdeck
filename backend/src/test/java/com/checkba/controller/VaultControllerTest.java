// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.vault.VaultService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VaultControllerTest {

    @Test
    void malformedNumbersAreBadRequestsNotServerErrors() {
        assertEquals(42L, VaultController.parseLong(" 42 "));
        for (String bad : new String[]{null, "", "abc", "1.5", "99999999999999999999"}) {
            VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> VaultController.parseLong(bad));
            assertEquals("invalid_request", e.code());
        }
    }
}
