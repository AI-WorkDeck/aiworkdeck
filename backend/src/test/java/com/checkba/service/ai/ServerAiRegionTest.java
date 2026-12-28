// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiRegionProperties;
import com.checkba.model.entity.PlatformAiKey;
import com.checkba.repository.PlatformAiKeyRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.autoconfigure.web.embedded.TomcatWebServerFactoryCustomizer;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.checkba.service.ai.AiRegionPolicy.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Closed-weight models on our own international server (dev-board#2990): who gets them, and everyone who must not. */
class ServerAiRegionTest {
    private static final String OPUS = "anthropic/claude-opus-5.5";
    private static final long ANN = 7, BEN = 8;

    @TempDir Path dir;
    private final AiRegionProperties properties = new AiRegionProperties();
    private final PlatformAiKeyRepository keys = mock(PlatformAiKeyRepository.class);
    private final PlatformAiKey stored = new PlatformAiKey();
    private Instant now = Instant.parse("2026-12-28T00:00:00Z");
    private ServerAiRegion region;
    private AiRegionPolicy policy;

    @BeforeEach
    void setUp() throws Exception {
        properties.getServer().setFamilies(List.of("anthropic"));
        properties.getServer().setCountryDb(CountryMmdb.write(dir.resolve("c.mmdb"), now.minus(Duration.ofDays(3))).toString());
        stored.setClosedWeight("anthropic");
        when(keys.findByUserId(any())).thenReturn(Optional.of(stored));
        build();
    }

    private void build() {
        region = new ServerAiRegion(properties, keys);
        region.clock = () -> now;
        policy = AiRegionPolicy.withDefaults();
        policy.setLocalModeForTest(false);
        policy.setServerRegionForTest(region);
    }

    @AfterEach
    void tearDown() { RequestContextHolder.resetRequestAttributes(); }

    /** The way nginx hands a request on: loopback peer, the visitor's address in X-Real-IP. */
    private static MockHttpServletRequest from(String country) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");
        r.addHeader("X-Real-IP", CountryMmdb.ip(country));
        return r;
    }

    private void visit(long user, String country) { during(from(country), () -> region.saw(user)); }

    private static void during(MockHttpServletRequest request, Runnable work) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try { work.run(); } finally { RequestContextHolder.resetRequestAttributes(); }
    }

    /** As scheduled work, a chat-app reply or a running conversation asks: no web request on the thread. */
    private AiRegionPolicy.Verdict asks(long user) { return PlatformAiUserScope.call(user, () -> policy.platform(OPUS)); }

    @Test
    @DisplayName("seen in an allowed country: Claude, for this person and this family only")
    void allowed() {
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
        assertEquals(SWITCH_OFF, asks(BEN), "nothing is known about the other user");
        assertEquals(SWITCH_OFF, policy.platform(OPUS), "no user");
        assertEquals(SWITCH_OFF, PlatformAiUserScope.call(ANN, () -> policy.platform("openai/gpt-5.6-terra")));
        assertEquals(ALLOWED, PlatformAiUserScope.call(BEN, () -> policy.platform("deepseek/deepseek-v4-pro")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CN", "HK", "MO", "RU", "ZZ", "not in the file"})
    @DisplayName("mainland, Hong Kong, Macau, not on the list, unknown: no")
    void refused(String country) {
        visit(ANN, country);
        assertEquals(REGION, asks(ANN));
    }

    @Test
    @DisplayName("a server that does not switch it on stays as it was, whatever it sees")
    void offByDefault() {
        assertTrue(new AiRegionProperties().getServer().getFamilies().isEmpty());
        for (List<String> off : List.of(List.<String>of(), List.of(""), List.of("openai"))) {
            properties.getServer().setFamilies(off);
            build();
            visit(ANN, "US");
            assertEquals(SWITCH_OFF, asks(ANN), off.toString());
        }
        policy.setServerRegionForTest(null);
        assertEquals(SWITCH_OFF, asks(ANN));
    }

    @Test
    @DisplayName("no file, or one that is too old: nobody")
    void withoutTheFile() {
        visit(ANN, "US");
        now = now.plus(Duration.ofDays(60));
        visit(ANN, "US");
        assertEquals(REGION, asks(ANN), "too old");
        properties.getServer().setCountryDb("");
        build();
        visit(ANN, "US");
        assertEquals(REGION, asks(ANN), "none");
    }

    @Test
    @DisplayName("a country counts for six hours after the last request")
    void lifetime() {
        visit(ANN, "US");
        now = now.plus(Duration.ofHours(5));
        assertEquals(ALLOWED, asks(ANN));
        now = now.plus(Duration.ofHours(1));
        assertEquals(SWITCH_OFF, asks(ANN), "expired");
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
        properties.getServer().setLifetimeHours(-1);
        assertEquals(SWITCH_OFF, asks(ANN), "a senseless setting allows nobody");
    }

    @Test
    @DisplayName("moving to the mainland blocks at once, also when another device is still abroad; back abroad it takes six hours")
    void moving() {
        visit(ANN, "US");
        visit(ANN, "CN");
        assertEquals(REGION, asks(ANN));
        visit(ANN, "US");
        assertEquals(REGION, asks(ANN), "two devices, one in the mainland");
        now = now.plus(Duration.ofHours(6));
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
    }

    @Test
    @DisplayName("inside a web request that request's country counts too: a guest in the mainland on an account seen abroad")
    void aGuest() {
        visit(ANN, "US");
        during(from("CN"), () -> assertEquals(REGION, asks(ANN)));
        during(from("??"), () -> assertEquals(REGION, asks(ANN)));
        during(from("JP"), () -> assertEquals(ALLOWED, asks(ANN)));
        assertEquals(ALLOWED, asks(ANN), "the guest's country is not stored for the owner");
    }

    @Test
    @DisplayName("the website must have allowed Claude for the key; an unreadable record is a no")
    void theWebsiteDecidesToo() {
        visit(ANN, "US");
        for (String none : new String[]{null, "", "openai", "anthropic-x"}) {
            stored.setClosedWeight(none);
            assertEquals(SWITCH_OFF, asks(ANN), String.valueOf(none));
        }
        when(keys.findByUserId(any())).thenReturn(Optional.empty());
        assertEquals(SWITCH_OFF, asks(ANN));
        when(keys.findByUserId(any())).thenThrow(new IllegalStateException("database"));
        assertEquals(SWITCH_OFF, asks(ANN));
    }

    @Test
    @DisplayName("what is kept of the website's answer: the allowed families, nothing for a refused country")
    void theStoredAnswer() {
        assertEquals("anthropic", ServerAiRegion.allowedFamilies(AiRegionFixtures.aiRegion("SG", "anthropic")));
        assertEquals("anthropic,openai", ServerAiRegion.allowedFamilies(AiRegionFixtures.aiRegion("SG", "openai", "anthropic")));
        assertNull(ServerAiRegion.allowedFamilies(AiRegionFixtures.aiRegion("CN", "anthropic")));
        assertNull(ServerAiRegion.allowedFamilies(AiRegionFixtures.aiRegion("SG")));
        assertNull(ServerAiRegion.allowedFamilies(null));
        assertNull(ServerAiRegion.allowedFamilies("US"));
    }

    @Test
    @DisplayName("headers and fields a client can set change nothing")
    void forgedHeaders() {
        MockHttpServletRequest forged = from("CN");
        for (String h : new String[]{"CF-IPCountry", "X-Vercel-IP-Country", "CloudFront-Viewer-Country", "Ali-Cdn-Real-Country", "X-Geo-Country"}) forged.addHeader(h, "US");
        for (String h : new String[]{"X-Forwarded-For", "Forwarded", "True-Client-IP", "CF-Connecting-IP"}) forged.addHeader(h, CountryMmdb.ip("US"));
        forged.addParameter("country", "US");
        forged.addHeader("Accept-Language", "en-US");
        during(forged, () -> region.saw(ANN));
        assertEquals(REGION, asks(ANN));
    }

    @Test
    @DisplayName("through a real Tomcat set up like the cloud profile: the proxy's entry counts, not the ones a client put before it")
    void aForgedChainThroughTomcat() throws Exception {
        ServerProperties server = new ServerProperties();
        server.setForwardHeadersStrategy(ServerProperties.ForwardHeadersStrategy.NATIVE); // application-cloud.yml
        TomcatServletWebServerFactory tomcat = new TomcatServletWebServerFactory(0);
        tomcat.setBaseDirectory(dir.resolve("tomcat").toFile());
        tomcat.setAddress(java.net.InetAddress.getLoopbackAddress());
        new TomcatWebServerFactoryCustomizer(new MockEnvironment(), server).customize(tomcat);
        var running = tomcat.getWebServer(context -> context.addServlet("saw", new jakarta.servlet.http.HttpServlet() {
            @Override protected void doGet(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response) {
                RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
                try { region.saw(ANN); } finally { RequestContextHolder.resetRequestAttributes(); }
            }
        }).addMapping("/"));
        running.start();
        try {
            // nginx: X-Real-IP = $remote_addr, X-Forwarded-For = what the client sent + $remote_addr
            send(running.getPort(), CountryMmdb.ip("US"), CountryMmdb.ip("US"));
            assertEquals(ALLOWED, asks(ANN));
            build();
            send(running.getPort(), CountryMmdb.ip("CN"), CountryMmdb.ip("US") + ", 127.0.0.1, " + CountryMmdb.ip("CN"));
            assertEquals(REGION, asks(ANN));
        } finally { running.stop(); }
    }

    private static void send(int port, String realIp, String chain) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            var reply = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).header("X-Real-IP", realIp)
                    .header("X-Forwarded-For", chain).header("CF-IPCountry", "US").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, reply.statusCode());
        }
    }
}
