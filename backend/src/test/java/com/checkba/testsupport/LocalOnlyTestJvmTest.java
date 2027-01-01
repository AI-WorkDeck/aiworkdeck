// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settings of pom.xml that keep the tests on this computer are there and work. */
class LocalOnlyTestJvmTest {

    @Test
    void onlyThisComputerCanBeReached() {
        assertEquals("true", System.getProperty(LocalAddressesEnvironmentPostProcessor.SWITCH));
        assertEquals("false", System.getProperty("java.net.useSystemProxies"));
        for (String name : new String[]{"http.proxyHost", "https.proxyHost", "socksProxyHost"}) assertEquals("", System.getProperty(name, ""));
        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("www.aiworkdeck.com"));
        assertThrows(UnknownHostException.class, () -> InetAddress.getByName("example.com"));
        assertTrue(assertDoesNotThrow(() -> InetAddress.getByName("localhost")).isLoopbackAddress());
    }
}
