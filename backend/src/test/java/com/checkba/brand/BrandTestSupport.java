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

    /** Runs with a copy of a test brand whose brand.json was changed. */
    public static void withChange(String testBrand, java.util.function.Consumer<com.fasterxml.jackson.databind.node.ObjectNode> change,
            Code code) throws Exception {
        withChange(testBrand, change, copy -> { }, code);
    }

    /** The same, with a change of its files too. */
    public static void withChange(String testBrand, java.util.function.Consumer<com.fasterxml.jackson.databind.node.ObjectNode> change,
            Files files, Code code) throws Exception {
        Path copy = java.nio.file.Files.createTempDirectory("brand");
        BrandConfig before = BrandConfig.get();
        try {
            org.springframework.util.FileSystemUtils.copyRecursively(BRANDS.resolve("fixtures").resolve(testBrand), copy);
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            var brand = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(copy.resolve("brand.json").toFile());
            change.accept(brand);
            java.nio.file.Files.writeString(copy.resolve("brand.json"), brand.toString());
            files.change(copy);
            BrandConfig.use(BrandConfig.load(copy));
            code.run();
        } finally {
            BrandConfig.use(before);
            org.springframework.util.FileSystemUtils.deleteRecursively(copy);
        }
    }

    public interface Files { void change(Path brandFolder) throws Exception; }

    /** For tests that read application*.yml themselves: the ${brand.*} values it refers to. */
    public static MapPropertySource defaultBrandProperties() {
        return new MapPropertySource("brand", BrandConfig.load(BRANDS.resolve("aiworkdeck")).properties());
    }

    public static String defaultBrandProperty(String key) {
        return String.valueOf(defaultBrandProperties().getProperty(key));
    }
}
