// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.aiworkdeck.plugins.baoqingtian;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Properties;

/** Name and data folder of the app. It tells them since 0.98; for older apps official-plugins/brand_zip.py packs them. */
final class HostBrand {
    private static final Properties PACKED = packed();
    private HostBrand() { }

    private static Properties packed() {
        Properties out = new Properties();
        try (var in = HostBrand.class.getResourceAsStream("/awd-host.properties")) {
            if (in != null) out.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (java.io.IOException ignored) { }
        return out;
    }

    static String name() {
        return System.getProperty("awd.host.name", PACKED.getProperty("name", ""));
    }

    /** "请先登录 <产品名>" */
    static String signIn() {
        return ("请先登录 " + name()).strip();
    }

    static Path dataDir() {
        String told = System.getProperty("awd.host.data-dir"), folder = PACKED.getProperty("dataDir");
        if (told != null) return Path.of(told);
        // A build without packed values (tests, development): the working folder, which is the data folder of a packaged app
        return folder == null ? Path.of(System.getProperty("user.dir")) : Path.of(System.getProperty("user.home"), folder);
    }
}
