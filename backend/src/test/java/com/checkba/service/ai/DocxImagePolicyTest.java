// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.SsrfGuard;
import com.sun.net.httpserver.HttpServer;
import com.vladsch.flexmark.ast.Image;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.ast.TextCollectingVisitor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/** 取图的整篇额度、内容类型、像素上限与地址钉定。拦什么、放什么见 WriteDocxAssistantImagesTest。 */
class DocxImagePolicyTest {

    /** 解析不出来的域名：能取到图，只可能是因为连的是闸交回的那个地址。 */
    private static final String HOST = "images.awd-test.invalid";

    private final AtomicInteger hits = new AtomicInteger();
    private byte[] png;
    private HttpServer server;
    private String base;
    private String nonProxyHosts;

    @BeforeEach
    void setUp() throws Exception {
        // 开发机可能配了系统代理：走代理时由代理解析域名，这里要测的是直连
        nonProxyHosts = System.getProperty("http.nonProxyHosts");
        System.setProperty("http.nonProxyHosts", HOST);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", out);
        png = out.toByteArray();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            String path = ex.getRequestURI().getPath();
            if (path.startsWith("/slow")) {
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String type = path.startsWith("/octet") ? "application/octet-stream" : path.startsWith("/s3") ? "binary/octet-stream"
                    : path.startsWith("/html") ? "text/html" : path.startsWith("/untyped") ? null : "image/png";
            if (type != null) ex.getResponseHeaders().add("Content-Type", type);
            byte[] body = path.endsWith("-junk") ? "not an image".getBytes(StandardCharsets.UTF_8) : png;
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        base = "http://" + HOST + ":" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        if (nonProxyHosts == null) System.clearProperty("http.nonProxyHosts");
        else System.setProperty("http.nonProxyHosts", nonProxyHosts);
    }

    private Document apply(String markdown, DocxImagePolicy.Limits limits) {
        Document document = Parser.builder().build().parse(markdown);
        try (MockedStatic<SsrfGuard> guard = mockStatic(SsrfGuard.class, CALLS_REAL_METHODS)) {
            guard.when(() -> SsrfGuard.check(startsWith(base + "/"), anyLong())).thenAnswer(i -> {
                java.net.URI.create(i.getArgument(0));   // 真闸用它解析，遇到没转义的 | { } 会抛
                return new SsrfGuard.Target(null, List.of(InetAddress.getLoopbackAddress()));
            });
            DocxImagePolicy.apply(document, limits);
        }
        return document;
    }

    private static long images(Document document) {
        long n = 0;
        for (Node node : document.getDescendants()) {
            if (node instanceof Image image && image.getUrl().startsWith("data:image/")) n++;
        }
        return n;
    }

    private static String text(Document document) {
        return new TextCollectingVisitor().collectAndGetText(document);
    }

    private static DocxImagePolicy.Limits limits(long imageMillis, long totalMillis, long bytes, int images) {
        return new DocxImagePolicy.Limits(TimeUnit.MILLISECONDS.toNanos(imageMillis),
                TimeUnit.MILLISECONDS.toNanos(totalMillis), bytes, images);
    }

    @Test
    void theDefaultLimitsAreForTheWholeDocument() {
        assertEquals(limits(10_000, 30_000, 50L * 1024 * 1024, 100), DocxImagePolicy.LIMITS);
    }

    @Test
    void theConnectionGoesToTheVerifiedAddress() {
        assertEquals(1, images(apply("![图](" + base + "/x.png)", DocxImagePolicy.LIMITS)));
        assertEquals(1, hits.get());
    }

    /** JDK 自带的服务器遇到没转义的 { | 直接回 400，所以这一条用最简单的 socket 服务。 */
    @Test
    void urlsWithBracesAndPipesAreFetched() throws Exception {
        try (ServerSocket raw = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> serveRaw(raw));
            t.setDaemon(true);
            t.start();
            base = "http://" + HOST + ":" + raw.getLocalPort();
            for (String tail : new String[]{"/c?c={type:'bar'}", "/c?a=1|2", "/c?ids[]=1"}) {
                assertEquals(1, images(apply("![图](" + base + tail + ")", DocxImagePolicy.LIMITS)), tail);
            }
        }
    }

    private void serveRaw(ServerSocket raw) {
        while (!raw.isClosed()) {
            try (Socket s = raw.accept()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                for (String line = in.readLine(); line != null && !line.isEmpty(); ) line = in.readLine();
                s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nConnection: close\r\nContent-Length: "
                        + png.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                s.getOutputStream().write(png);
            } catch (IOException ignored) {
                // 连接断开或服务关闭
            }
        }
    }

    @Test
    void theSameUrlIsFetchedOnce() {
        Document d = apply("![图][r] ".repeat(20) + "\n\n[r]: " + base + "/x.png", DocxImagePolicy.LIMITS);
        assertEquals(20, images(d));
        assertEquals(1, hits.get());
        hits.set(0);
        apply(("![图](" + base + "/html) ").repeat(20), DocxImagePolicy.LIMITS);
        assertEquals(1, hits.get(), "a failure is remembered too");
    }

    @Test
    void theTimeLimitCoversTheWholeDocument() {
        StringBuilder md = new StringBuilder();
        for (int i = 0; i < 10; i++) md.append("![慢图").append(i).append("](").append(base).append("/slow").append(i).append(")\n\n");
        long start = System.nanoTime();
        Document d = apply(md.toString(), limits(500, 1_200, 1 << 20, 100));
        assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(2_800));
        assertTrue(hits.get() <= 3, "requests: " + hits.get());
        assertEquals(0, images(d));
        assertTrue(text(d).contains("慢图0") && text(d).contains("慢图9"), text(d));
    }

    @Test
    void theImageCountIsLimited() {
        StringBuilder md = new StringBuilder();
        for (int i = 0; i < 5; i++) md.append("![图").append(i).append("](").append(base).append("/x").append(i).append(")\n\n");
        Document d = apply(md.toString(), limits(10_000, 30_000, 1 << 20, 3));
        assertEquals(3, images(d));
        assertEquals(3, hits.get());
        assertTrue(text(d).contains("图4"), text(d));
        assertEquals(3, images(apply(("![图](" + base + "/x) ").repeat(5), limits(10_000, 30_000, 1 << 20, 3))));
    }

    @Test
    void theByteBudgetIsForTheWholeDocument() {
        StringBuilder md = new StringBuilder();
        for (int i = 0; i < 4; i++) md.append("![图").append(i).append("](").append(base).append("/x").append(i).append(")\n\n");
        DocxImagePolicy.Limits two = limits(10_000, 30_000, png.length * 2L + 1, 100);
        assertEquals(2, images(apply(md.toString(), two)));
        // 同一张反复用不再请求，但照样占额度
        assertEquals(2, images(apply(("![图](" + base + "/x) ").repeat(4), two)));
    }

    @Test
    void missingOrOctetStreamTypesAreDecidedByDecoding() {
        for (String path : new String[]{"/octet", "/s3", "/untyped"}) {
            assertEquals(1, images(apply("![图](" + base + path + ")", DocxImagePolicy.LIMITS)), path);
            assertEquals(0, images(apply("![图](" + base + path + "-junk)", DocxImagePolicy.LIMITS)), path);
        }
        assertEquals(0, images(apply("![图](" + base + "/html)", DocxImagePolicy.LIMITS)));
    }

    @Test
    void anEmbeddedImageWithAHugeCanvasIsReplacedByItsAltText() {
        String prefix = "data:image/png;base64,";
        assertEquals(1, images(apply("![图](" + prefix + Base64.getEncoder().encodeToString(png) + ")", DocxImagePolicy.LIMITS)));
        // 只有文件头是真的：声明 20000×20000，正文解不开——只读头部也必须认出来
        Document d = apply("![大画布](" + prefix + Base64.getEncoder().encodeToString(resized(png, 20_000)) + ")", DocxImagePolicy.LIMITS);
        assertEquals(0, images(d));
        assertTrue(text(d).contains("大画布"), text(d));
    }

    private static byte[] resized(byte[] png, int side) {
        byte[] copy = Arrays.copyOf(png, png.length);
        ByteBuffer b = ByteBuffer.wrap(copy);
        b.putInt(16, side).putInt(20, side);
        CRC32 crc = new CRC32();
        crc.update(copy, 12, 17);
        b.putInt(29, (int) crc.getValue());
        return copy;
    }
}
