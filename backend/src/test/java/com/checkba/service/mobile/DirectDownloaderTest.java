// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2939：直连地址的核对、响应的核对，以及「哪个站点暂时别再试」。 */
class DirectDownloaderTest {
    private static final List<String> HOSTS = List.of("files-dl.example.com");
    private static final String GOOD = "https://files-dl.example.com/part?x-oss-signature=SYNTHETIC-SIGNATURE";
    private static final byte[] BYTES = "synthetic part".getBytes(StandardCharsets.UTF_8);

    @TempDir Path dir;
    private final AtomicLong now = new AtomicLong(1_000);
    private HttpServer server;
    private volatile int status = 200;
    private volatile String type = "application/octet-stream";
    private volatile byte[] body = BYTES;
    private volatile boolean chunked;
    private final AtomicInteger followed = new AtomicInteger();
    /** 地址照真的核，核过以后才改连本机。 */
    private final DirectDownloader downloader = new DirectDownloader(now::get) {
        @Override URI address(String url, Collection<String> hosts) throws IOException {
            URI real = super.address(url, hosts);
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + real.getRawPath() + "?" + real.getRawQuery());
        }
    };

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/followed", ex -> { followed.incrementAndGet(); ex.sendResponseHeaders(200, -1); ex.close(); });
        server.createContext("/part", ex -> {
            ex.getResponseHeaders().add("Content-Type", type);
            if (status == 302) ex.getResponseHeaders().add("Location", "/followed");
            ex.sendResponseHeaders(status, chunked ? 0 : body.length);
            try (var out = ex.getResponseBody()) { out.write(body); }
            ex.close();
        });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    private void fetch() throws IOException {
        downloader.fetch(GOOD, HOSTS, dir.resolve("part"), BYTES.length, sha(BYTES), () -> { });
    }

    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new AssertionError(e); }
    }

    @Test void onlyHttpsAddressesOfListedHostsAreUsedAndErrorsNeverShowTheAddress() throws Exception {
        var real = new DirectDownloader();
        assertEquals("files-dl.example.com", real.address(GOOD, HOSTS).getHost());
        assertDoesNotThrow(() -> real.address("https://FILES-DL.example.com:443/part?s=1", HOSTS));
        for (String bad : List.of("http://files-dl.example.com/SECRET", "https://files-dl.example.com:8443/SECRET",
                "https://SECRET@files-dl.example.com/part", "https://files-dl.example.com.evil.test/SECRET", "https://evil.test/SECRET",
                "https://x.files-dl.example.com/SECRET", "https://files-dl.example.com/ SECRET", "SECRET", "", "file:///SECRET")) {
            IOException e = assertThrows(IOException.class, () -> real.address(bad, HOSTS), bad);
            assertNull(e.getCause(), bad);
            assertFalse(e.toString().contains("SECRET"), e.toString());
        }
        assertThrows(IOException.class, () -> real.address(GOOD, List.of()), "清单为空时哪里都不连");
    }

    @Test void acceptsOnlyTheExactBytes() throws Exception {
        fetch();
        assertArrayEquals(BYTES, Files.readAllBytes(dir.resolve("part")));

        body = "synthetic pArt".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, this::fetch, "长度相同、内容不同");
        body = "short".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, this::fetch, "长度不符");
        body = BYTES;
        chunked = true;
        assertThrows(IOException.class, this::fetch, "没有声明长度");
        chunked = false;
        type = "text/html";
        assertThrows(IOException.class, this::fetch, "不是字节流");
        type = "application/octet-stream";
        status = 403;
        assertThrows(IOException.class, this::fetch);
        status = 302;
        assertThrows(IOException.class, this::fetch);
        assertEquals(0, followed.get(), "不跟随跳转");
    }

    @Test void theCallersCheckStopsTheDownloadWithItsOwnException() {
        assertThrows(IllegalArgumentException.class, () -> downloader.fetch(GOOD, HOSTS, dir.resolve("part"), BYTES.length, sha(BYTES),
                () -> { throw new IllegalArgumentException("account changed"); }));
    }

    @Test void threeFailuresInARowPauseOneSiteForHalfAnHour() {
        downloader.failed("a"); downloader.failed("a"); downloader.succeeded("a");
        downloader.failed("a"); downloader.failed("a");
        assertTrue(downloader.mayTry("a"), "中间成功过一次，不算连续");
        downloader.failed("a");
        assertFalse(downloader.mayTry("a"));
        assertTrue(downloader.mayTry("b"), "别的站点不受影响");
        now.addAndGet(DirectDownloader.PAUSE_MS - 1);
        assertFalse(downloader.mayTry("a"));
        now.incrementAndGet();
        assertTrue(downloader.mayTry("a"));
    }

    @Test void aSiteWithoutTheEndpointIsNotAskedAgain() {
        downloader.unsupported("a");
        now.addAndGet(100 * DirectDownloader.PAUSE_MS);
        assertFalse(downloader.mayTry("a"));
        assertTrue(downloader.mayTry("b"));
    }
}
