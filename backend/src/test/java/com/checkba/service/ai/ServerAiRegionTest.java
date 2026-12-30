// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiRegionProperties;
import com.checkba.service.ai.AiRegionPolicy.Family;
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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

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
    private final PlatformAiKeyService keys = mock(PlatformAiKeyService.class);
    /** What the website was told, in order: "user countries". */
    private final List<String> told = new CopyOnWriteArrayList<>();
    private Instant now = Instant.parse("2026-12-28T00:00:00Z");
    private ServerAiRegion region;
    private AiRegionPolicy policy;

    @BeforeEach
    void setUp() throws Exception {
        properties.getServer().setFamilies(List.of("anthropic"));
        properties.getServer().setCountryDb(CountryMmdb.write(dir.resolve("c.mmdb"), now.minus(Duration.ofDays(3))).toString());
        when(keys.fingerprintOrNull(any())).thenReturn("key-1");
        when(keys.alignRegion(any(), any())).thenAnswer(i -> website(i.getArgument(0), i.getArgument(1)));
        build();
    }

    private void build() {
        region = new ServerAiRegion(properties, keys);
        region.pool = Runnable::run;
        region.clock = () -> now;
        policy = AiRegionPolicy.withDefaults();
        policy.setLocalModeForTest(false);
        policy.setServerRegionForTest(region);
    }

    /** The website: Claude, unless a country is unknown or on no list. */
    private Set<Family> website(Long user, String countries) {
        told.add(user + " " + countries);
        boolean fine = !countries.matches(".*(unknown|CN|HK|MO|RU).*");
        return fine ? Set.of(Family.ANTHROPIC) : Set.of();
    }

    /** Waits for the background requests. */
    private void toldInTheEnd(String... expected) throws Exception {
        for (int i = 0; i < 200 && told.size() < expected.length; i++) Thread.sleep(10);
        Thread.sleep(30);
        assertEquals(List.of(expected), told);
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

    private void visit(long user, String country) { during(from(country), () -> region.asked(user)); }
    /** Any other signed-in request: polling, or another server using the person's token. */
    private void traffic(long user, String country) { during(from(country), () -> region.saw(user)); }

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
        properties.getServer().setLifetimeHours(48);
        now = now.plus(Duration.ofHours(6));
        assertEquals(SWITCH_OFF, asks(ANN), "never longer than the privacy text says");
    }

    @Test
    @DisplayName("deleted within six hours, also when nobody visits any more")
    void deleted() {
        visit(ANN, "US");
        traffic(BEN, "CN");
        now = now.plus(Duration.ofHours(5));
        region.sweep();
        assertEquals(2, region.kept());
        assertEquals(ALLOWED, asks(ANN));
        now = now.plus(Duration.ofMinutes(57));
        region.sweep();
        assertEquals(0, region.kept());
    }

    @Test
    @DisplayName("cleaning up never forgets a mainland request that still counts")
    void sweepKeepsWhatCounts() {
        visit(ANN, "CN");
        for (int minute = 1; minute < 6 * 60; minute++) {
            now = now.plus(Duration.ofMinutes(1));
            visit(ANN, "US");
            var before = asks(ANN);
            region.sweep();
            assertEquals(before, asks(ANN), "minute " + minute);
            if (minute < 5 * 60 + 55) assertEquals(REGION, before, "minute " + minute);
        }
        assertEquals(ALLOWED, asks(ANN));
    }

    @Test
    @DisplayName("polling, or a server passing on the person's token, never makes them eligible and never prolongs it, but it can block")
    void trafficThatIsNotAQuestion() {
        traffic(ANN, "US");
        assertEquals(SWITCH_OFF, asks(ANN));
        visit(ANN, "US");
        for (int hour = 0; hour < 6; hour++) {
            assertEquals(ALLOWED, asks(ANN));
            now = now.plus(Duration.ofHours(1));
            traffic(ANN, "US");
        }
        assertEquals(SWITCH_OFF, asks(ANN));
        visit(ANN, "US");
        traffic(ANN, "CN");
        assertEquals(REGION, asks(ANN));
    }

    @Test
    @DisplayName("a client asks on the lawyer's account: both must be allowed, also later on another thread")
    void aClientOnTheLawyersAccount() throws Exception {
        visit(ANN, "US");
        assertEquals(SWITCH_OFF, askedByBen(), "nothing known about the client");
        visit(BEN, "JP");
        assertEquals(ALLOWED, askedByBen());
        visit(BEN, "CN");
        assertEquals(REGION, askedByBen());
        assertEquals(ALLOWED, asks(ANN), "the lawyer's own questions are not touched");
        Runnable[] later = new Runnable[1];
        AiRegionPolicy.Verdict[] verdict = new AiRegionPolicy.Verdict[1];
        PlatformAiUserScope.callAskedBy(BEN, () -> PlatformAiUserScope.call(ANN, () -> later[0] = PlatformAiUserScope.wrap(() -> { verdict[0] = policy.platform(OPUS); })));
        Thread worker = new Thread(later[0]);
        worker.start();
        worker.join();
        assertEquals(REGION, verdict[0]);
        assertNull(PlatformAiUserScope.asker());
    }

    private AiRegionPolicy.Verdict askedByBen() { return PlatformAiUserScope.callAskedBy(BEN, () -> asks(ANN)); }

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
    @DisplayName("the website must allow Claude for the person's countries; no answer, no key or an error is a no")
    void theWebsiteDecidesToo() {
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
        for (Set<Family> none : new java.util.ArrayList<>(java.util.Arrays.asList(null, Set.<Family>of(), Set.of(Family.OPENAI)))) {
            build();
            org.mockito.Mockito.doReturn(none).when(keys).alignRegion(any(), any());
            visit(ANN, "US");
            assertEquals(SWITCH_OFF, asks(ANN), String.valueOf(none));
        }
        build();
        org.mockito.Mockito.doThrow(new IllegalStateException("website")).when(keys).alignRegion(any(), any());
        visit(ANN, "US");
        assertEquals(SWITCH_OFF, asks(ANN));
        org.mockito.Mockito.doReturn(Set.of(Family.ANTHROPIC)).when(keys).alignRegion(any(), any());
        assertEquals(SWITCH_OFF, asks(ANN), "not asked again at once");
        now = now.plus(Duration.ofMinutes(1));
        assertEquals(ALLOWED, asks(ANN), "asked again after a minute");
        when(keys.fingerprintOrNull(any())).thenReturn(null);
        assertEquals(SWITCH_OFF, asks(ANN), "no key");
        when(keys.fingerprintOrNull(any())).thenThrow(new IllegalStateException("database"));
        assertEquals(SWITCH_OFF, asks(ANN));
        visit(ANN, "US"); // must not throw either
    }

    @Test
    @DisplayName("the key follows the person: told at the question, again when a country is added, a new key or ten minutes later")
    void theKeyFollowsThePerson() throws Exception {
        visit(ANN, "US");
        toldInTheEnd("7 US");
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
        toldInTheEnd("7 US");
        traffic(ANN, "CN"); // another device, no question asked
        toldInTheEnd("7 US", "7 CN,US");
        now = now.plus(Duration.ofHours(6));
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
        toldInTheEnd("7 US", "7 CN,US", "7 US");
        now = now.plus(Duration.ofMinutes(10));
        assertEquals(ALLOWED, asks(ANN));
        toldInTheEnd("7 US", "7 CN,US", "7 US", "7 US");
        when(keys.fingerprintOrNull(any())).thenReturn("key-2");
        assertEquals(ALLOWED, asks(ANN));
        toldInTheEnd("7 US", "7 CN,US", "7 US", "7 US", "7 US");
    }

    @Test
    @DisplayName("an unknown country is told as unknown, never left out")
    void unknownIsTold() throws Exception {
        visit(ANN, "US");
        visit(ANN, "not in the file");
        toldInTheEnd("7 US", "7 unknown");
    }

    @Test
    @DisplayName("every family off: earlier keys still follow the person, nothing is kept beyond the answer; without a country file nothing is sent")
    void offStillCorrectsEarlierKeys() throws Exception {
        properties.getServer().setFamilies(List.of());
        build();
        traffic(ANN, "US");
        visit(ANN, "CN");
        toldInTheEnd("7 CN");
        now = now.plus(Duration.ofMinutes(15));
        region.sweep();
        assertEquals(0, region.kept());
        properties.getServer().setCountryDb("");
        build();
        visit(ANN, "US");
        toldInTheEnd("7 CN");
        during(from("US"), () -> assertEquals("unknown", policy.personCountries(ANN)));
    }

    @Test
    @DisplayName("a slow older request cannot take effect after a newer one, and one that was overtaken is not sent")
    void inOrder() throws Exception {
        region.pool = java.util.concurrent.ForkJoinPool.commonPool();
        CountDownLatch release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(i -> {
            if (told.isEmpty()) { told.add("slow"); release.await(); return Set.of(Family.ANTHROPIC); }
            return website(i.getArgument(0), i.getArgument(1));
        }).when(keys).alignRegion(any(), any());
        visit(ANN, "US");
        toldInTheEnd("slow");
        visit(ANN, "JP");
        visit(ANN, "CN");
        now = now.plus(Duration.ofHours(1));
        region.sweep(); // keeps the queue
        toldInTheEnd("slow");
        release.countDown();
        toldInTheEnd("slow", "7 CN,JP,US");
        assertEquals(REGION, asks(ANN));
    }

    @Test
    @DisplayName("an answer that was replaced while a check waited for it does not count, and neither does where the person was before")
    void replacedWhileWaiting() throws Exception {
        for (String next : List.of("JP", "CN")) {
            told.clear();
            build();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            region.pool = pool;
            CountDownLatch release = new CountDownLatch(1), second = new CountDownLatch(1);
            org.mockito.Mockito.doAnswer(i -> {
                told.add(i.getArgument(0) + " " + i.getArgument(1));
                if (!"US".equals(i.getArgument(1))) { second.countDown(); return Set.of(); }
                release.await();
                return Set.of(Family.ANTHROPIC);
            }).when(keys).alignRegion(any(), any());
            visit(ANN, "US");
            var waiting = java.util.concurrent.CompletableFuture.supplyAsync(() -> asks(ANN));
            Thread.sleep(200);
            traffic(ANN, next);
            release.countDown();
            assertEquals("CN".equals(next) ? REGION : SWITCH_OFF, waiting.get(4, java.util.concurrent.TimeUnit.SECONDS), next);
            // The request about both countries starts only after the answer above. A call to the mock from another thread
            // while the next round sets its answer takes that answer, so this round has to be over first.
            assertTrue(second.await(4, java.util.concurrent.TimeUnit.SECONDS), next);
            pool.shutdown();
            assertTrue(pool.awaitTermination(4, java.util.concurrent.TimeUnit.SECONDS), next);
        }
    }

    @Test
    @DisplayName("a key handed out again, even the same one, is asked about again and the earlier answer does not count meanwhile")
    void aKeyHandedOutAgain() throws Exception {
        policy.record(ANN, null);
        toldInTheEnd(); // nothing was asked before, nothing to correct
        visit(ANN, "US");
        assertEquals(ALLOWED, asks(ANN));
        org.mockito.Mockito.doAnswer(i -> { website(i.getArgument(0), i.getArgument(1)); return Set.of(); }).when(keys).alignRegion(any(), any());
        policy.record(ANN, AiRegionFixtures.aiRegion("US"));
        toldInTheEnd("7 US", "7 US");
        assertEquals(SWITCH_OFF, asks(ANN));
    }

    @Test
    @DisplayName("while a renewal is on its way the earlier answer counts, but no longer than fifteen minutes in all")
    void anEarlierAnswerEnds() {
        visit(ANN, "US");
        List<Runnable> queue = new java.util.ArrayList<>();
        region.pool = queue::add;
        now = now.plus(Duration.ofMinutes(10));
        assertEquals(ALLOWED, asks(ANN));
        now = now.plus(Duration.ofMinutes(4));
        assertEquals(ALLOWED, asks(ANN));
        now = now.plus(Duration.ofMinutes(1));
        assertEquals(SWITCH_OFF, asks(ANN));
        assertEquals(1, queue.size());
        queue.get(0).run();
        assertEquals(ALLOWED, asks(ANN));
    }

    @Test
    @DisplayName("an earlier answer does not count either once the renewal it belongs to was replaced")
    void replacedWhileTheEarlierAnswerIsRead() {
        visit(ANN, "US");
        region.pool = work -> { }; // the renewal stays on its way
        now = now.plus(Duration.ofMinutes(10));
        assertEquals(ALLOWED, asks(ANN));
        boolean[] moved = {false};
        region.clock = () -> {
            String reader = StackWalker.getInstance().walk(calls -> calls.skip(1).findFirst().orElseThrow().getMethodName());
            if (!moved[0] && reader.equals("allowedByWebsite")) { // it has the answer and looks at the time
                moved[0] = true;
                traffic(ANN, "JP");
            }
            return now;
        };
        assertEquals(SWITCH_OFF, asks(ANN));
        assertTrue(moved[0]);
    }

    @Test
    @DisplayName("what the website is told: at sign-in the request counts, for a firm's call everyone behind it; a desktop says nothing")
    void statements() {
        during(from("US"), () -> assertEquals("US", policy.personCountries(ANN), "first sign-in"));
        assertEquals("unknown", policy.personCountries(ANN), "no request and nothing known");
        visit(ANN, "US");
        during(from("JP"), () -> assertEquals("JP,US", policy.personCountries(ANN)));
        assertEquals("unknown", policy.personCountriesForCall(), "nobody");
        assertEquals("US", PlatformAiUserScope.call(ANN, policy::personCountriesForCall));
        java.util.function.Supplier<String> forBen = () -> PlatformAiUserScope.callAskedBy(BEN, () -> PlatformAiUserScope.call(ANN, policy::personCountriesForCall));
        assertEquals("unknown", forBen.get(), "nothing is known about the client who asks");
        visit(BEN, "CN");
        assertEquals("CN,US", forBen.get());
        during(from("HK"), () -> assertEquals("HK,US", PlatformAiUserScope.call(ANN, policy::personCountriesForCall)));
        during(from("??"), () -> assertEquals("unknown", PlatformAiUserScope.call(ANN, policy::personCountriesForCall)));
        policy.setServerRegionForTest(null);
        assertEquals("unknown", policy.personCountries(ANN));
        policy.setLocalModeForTest(true);
        assertNull(policy.personCountries(ANN));
        assertNull(policy.personCountriesForCall());
    }

    @Test
    @DisplayName("what is read from the website's answer: switched on and allowed")
    void theWebsitesAnswer() {
        assertEquals(Set.of(Family.ANTHROPIC), AiRegionPolicy.allowedFamilies(AiRegionFixtures.aiRegion("SG", "anthropic")));
        assertEquals(Set.of(), AiRegionPolicy.allowedFamilies(AiRegionFixtures.aiRegion("CN", "anthropic")));
        assertEquals(Set.of(), AiRegionPolicy.allowedFamilies(AiRegionFixtures.aiRegion("SG")));
        assertEquals(Set.of(), AiRegionPolicy.allowedFamilies(null));
        assertEquals(Set.of(), AiRegionPolicy.allowedFamilies("US"));
    }

    @Test
    @DisplayName("headers and fields a client can set change nothing")
    void forgedHeaders() {
        MockHttpServletRequest forged = from("CN");
        for (String h : new String[]{"CF-IPCountry", "X-Vercel-IP-Country", "CloudFront-Viewer-Country", "Ali-Cdn-Real-Country", "X-Geo-Country"}) forged.addHeader(h, "US");
        for (String h : new String[]{"X-Forwarded-For", "Forwarded", "True-Client-IP", "CF-Connecting-IP"}) forged.addHeader(h, CountryMmdb.ip("US"));
        forged.addParameter("country", "US");
        forged.addHeader("Accept-Language", "en-US");
        during(forged, () -> region.asked(ANN));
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
                try { region.asked(ANN); } finally { RequestContextHolder.resetRequestAttributes(); }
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
        var reply = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).header("X-Real-IP", realIp)
                .header("X-Forwarded-For", chain).header("CF-IPCountry", "US").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode());
    }
}
