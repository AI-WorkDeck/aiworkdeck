// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.config.CorsConfig;
import com.checkba.config.SourceCodeNoticeFilter;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.vault.VaultOnboardingService;
import com.checkba.service.vault.sync.VaultSyncService;
import com.checkba.util.ProductIdentity;
import com.checkba.version.OfficialCloudEndpoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.FileSystemUtils;


import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * The default brand gives the backend the values it had before the brand folder existed. The expected file was recorded
 * from that older code, and the commit that brought it passed this test on it (git log of the file), so nothing in it
 * comes from brand/ or from BrandConfig, and this test cannot write it. After a wanted change, edit the file by hand and say why in
 * the PR. A missing file fails the test. Keys are kept as fingerprints.
 */
class BrandSnapshotTest {

    private static final Path GOLDEN = Path.of("../brand/fixtures/golden/backend/properties.json");
    private static final Pattern PEM = Pattern.compile("-----BEGIN PUBLIC KEY-----(.*?)-----END PUBLIC KEY-----", Pattern.DOTALL);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void theDefaultBrandIsUnchanged() throws Exception {
        Map<String, Map<String, String>> now = current("default", "desktop", "cloud", "case");
        assertEquals(List.of(), differences(now));
    }


    /** The comparison must notice a wrong setting, or an equal result proves nothing. */
    @Test
    void aChangedHostIsNoticed(@TempDir Path dir) throws Exception {
        assertEquals(List.of("desktop: ai.account.sites.cn.feedback-ingest-url"), differencesWith(dir, "desktop",
                "https://addin.aiworkdeck.com/api/feedback/ingest", "https://addin.example.com/api/feedback/ingest"));
    }

    @Test
    void aChangedSmsTemplateIsNoticed(@TempDir Path dir) throws Exception {
        assertEquals(List.of("cloud: sms.template-code"), differencesWith(dir, "cloud", "SMS_483655011", "SMS_483655012"));
    }

    @Test
    void aChangedDataFolderIsNoticed(@TempDir Path dir) throws Exception {
        List<String> differences = differencesWith(dir, "desktop", "\"dataDirName\": \".aiworkdeck\"", "\"dataDirName\": \".otherdesk\"");
        assertTrue(differences.containsAll(List.of("desktop: spring.datasource.url", "java: vault sync folder")), differences.toString());
    }

    private static List<String> differencesWith(Path dir, String profile, String value, String other) throws Exception {
        FileSystemUtils.copyRecursively(Path.of("../brand/aiworkdeck"), dir);
        String json = Files.readString(dir.resolve("brand.json"));
        assertTrue(json.contains(value), value);
        Files.writeString(dir.resolve("brand.json"), json.replace(value, other));
        BrandConfig before = BrandConfig.use(BrandConfig.load(dir));
        try {
            return differences(current(profile));
        } finally {
            BrandConfig.use(before);
        }
    }

    /** By profile the resolved properties, and under "java" what the code answers with. */
    private static Map<String, Map<String, String>> current(String... profiles) throws Exception {
        Map<String, Map<String, String>> now = new TreeMap<>();
        for (String profile : profiles) {
            Map<String, String> values = profile.equals("default") ? ResolvedProperties.of() : ResolvedProperties.of(profile);
            values.replaceAll((key, value) -> fingerprints(value));
            now.put(profile, values);
        }
        now.put("java", java());
        return now;
    }

    private static Map<String, String> java() throws Exception {
        Map<String, String> out = new TreeMap<>();
        String version = System.getProperty("awd.app.version");
        System.setProperty("awd.app.version", "1.2.3");
        try {
            out.put("User-Agent", ProductIdentity.userAgent("x"));
            out.put("application in documents", ProductIdentity.applicationName());
        } finally {
            if (version == null) System.clearProperty("awd.app.version");
            else System.setProperty("awd.app.version", version);
        }
        out.put("X-Source-Code", answer(new SourceCodeNoticeFilter(), null).getHeader("X-Source-Code"));
        for (String host : List.of("addin.aiworkdeck.com", "addin.workdeck.ai", "www.aiworkdeck.com", "www.workdeck.ai", "example.com")) {
            Filter cors = new CorsConfig.CorsPreflightFilter(Set.of(), false, true);
            out.put("desktop answers a page of " + host,
                    String.valueOf(answer(cors, "https://" + host).getHeader("Access-Control-Allow-Origin")));
        }
        for (String site : List.of("https://www.aiworkdeck.com", "https://www.workdeck.ai", "https://example.com")) {
            out.put("case library of " + site, String.valueOf(OfficialCloudEndpoint.resolve("", site)));
        }
        Class<?> exchange = Class.forName("com.checkba.service.account.AccountLoginExchange");
        out.put("support address", AppLanguageScope.call("zh-CN",
                () -> ReflectionTestUtils.<String>invokeMethod(exchange, "errorMessage", "phone_binding_required")));
        out.put("vault sync folder", folder(VaultSyncService.class, "syncHome"));
        out.put("vault onboarding file", folder(VaultOnboardingService.class, "jobFile"));
        return out;
    }

    private static MockHttpServletResponse answer(Filter filter, String origin) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/x");
        if (origin != null) request.addHeader("Origin", origin);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    private static String folder(Class<?> type, String method) {
        Path path = ReflectionTestUtils.invokeMethod(type, method);
        return path.toString().replace(System.getProperty("user.home"), "~").replace('\\', '/');
    }

    private static String fingerprints(String value) {
        return PEM.matcher(value).replaceAll(key -> Matcher.quoteReplacement("sha256:" + sha256(key.group(1).replaceAll("\\s", ""))));
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(java.util.Base64.getDecoder().decode(text)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Values that differ from the expected file, for the profiles given. */
    private static List<String> differences(Map<String, Map<String, String>> now) throws Exception {
        List<String> out = new ArrayList<>();
        Map<?, ?> golden = JSON.readValue(GOLDEN.toFile(), Map.class);
        now.forEach((profile, values) -> ((Map<?, ?>) golden.get(profile)).forEach((key, value) -> {
            if (!value.equals(values.get(key))) out.add(profile + ": " + key);
        }));
        return out;
    }
}
