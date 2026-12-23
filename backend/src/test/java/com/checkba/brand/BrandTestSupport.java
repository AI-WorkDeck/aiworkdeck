// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import org.springframework.core.env.MapPropertySource;

import java.nio.file.Path;

/** Runs test code with a test brand (brand/fixtures/acme or onesite) instead of the default one. */
public final class BrandTestSupport {

    private static final Path BRANDS = Path.of("../brand");

    public interface Code { void run() throws Exception; }

    private BrandTestSupport() { }

    public static void with(String testBrand, Code code) throws Exception {
        BrandConfig before = BrandConfig.use(BrandConfig.load(BRANDS.resolve("fixtures").resolve(testBrand)));
        try {
            code.run();
        } finally {
            BrandConfig.use(before);
        }
    }

    /** For tests that read application*.yml themselves: the ${brand.*} values it refers to. */
    public static MapPropertySource defaultBrandProperties() {
        return new MapPropertySource("brand", BrandConfig.load(BRANDS.resolve("aiworkdeck")).properties());
    }

    public static String defaultBrandProperty(String key) {
        return String.valueOf(defaultBrandProperties().getProperty(key));
    }
}
