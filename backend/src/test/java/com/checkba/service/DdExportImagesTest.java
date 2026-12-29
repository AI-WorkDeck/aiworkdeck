// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.service.ai.StyleProfileResolver;
import com.checkba.util.SsrfGuard;
import com.checkba.util.style.StyleProfiles;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 尽调交付件的 docx 也走 flexmark，表格内容来自文件名、段落标题与报告正文：里面的 Markdown 图片同样
 * 不能读本机文件、不能请求内网。{@code /public/} 下的地址放行、代表公网，其余走真的 SsrfGuard。
 */
class DdExportImagesTest {

    @TempDir Path dir;
    final AtomicInteger internalHits = new AtomicInteger();
    HttpServer server;
    DdExportService service;
    Path evidence;
    String base;
    String dataUrl;

    record Result(long images, boolean fileRead, int internalRequests, String text) {}

    @BeforeEach
    void setUp() throws Exception {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        evidence = Files.write(dir.toRealPath().resolve("evidence.png"), png.toByteArray());
        dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            if (!path.startsWith("/public/")) internalHits.incrementAndGet();
            if (path.equals("/public/to-internal")) {
                ex.getResponseHeaders().add("Location", "/x.png");
                ex.sendResponseHeaders(302, -1);
            } else {
                ex.getResponseHeaders().add("Content-Type", "image/png");
                ex.sendResponseHeaders(200, png.size());
                ex.getResponseBody().write(png.toByteArray());
            }
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        StyleProfileResolver styles = mock(StyleProfileResolver.class);
        when(styles.resolve(any(), any())).thenReturn(StyleProfiles.houseDefault());
        service = new DdExportService(null, null, null, null, null, null, styles, null, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    Result render(String markdown) throws Exception {
        internalHits.set(0);
        // 有没有读过看访问时间，不用 JFR（原因见 WriteDocxAssistantImagesTest）：拨到修改时间之前，之后的第一次读取会更新它
        FileTime longAgo = FileTime.fromMillis(1_000_000_000_000L), dayAfter = FileTime.fromMillis(1_000_086_400_000L);
        BasicFileAttributeView times = Files.getFileAttributeView(evidence, BasicFileAttributeView.class);
        times.setTimes(dayAfter, longAgo, null);
        byte[] docx;
        try (MockedStatic<SsrfGuard> guard = mockStatic(SsrfGuard.class, CALLS_REAL_METHODS)) {
            guard.when(() -> SsrfGuard.check(startsWith(base + "/public/"), anyLong()))
                    .thenReturn(new SsrfGuard.Target(null, java.util.List.of(java.net.InetAddress.getLoopbackAddress())));
            docx = ReflectionTestUtils.invokeMethod(service, "renderDocx", 1L, "底稿目录", markdown);
        }
        boolean read = !times.readAttributes().lastAccessTime().equals(longAgo);
        long images = 0;
        String text = "";
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(docx))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.getName().startsWith("word/media/")) images++;
                if (e.getName().equals("word/document.xml")) text = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return new Result(images, read, internalHits.get(), text);
    }

    /** 真实入口的形状：值经 groupDocket / docketMarkdown 落进表格单元格。 */
    String docket(String value) {
        return ReflectionTestUtils.invokeMethod(service, "docketMarkdown", List.of(new DdExportService.DocketRow(
                "一", 1L, "执照.pdf", "pdf", "", "一/（一）", value, "引文", "written_review", "active")));
    }

    @Test
    void localAndInternalImagesNeverGoIn() throws Exception {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("file:///", docket("![证据图](file://" + evidence + ")"));
        m.put("file:/", docket("![证据图](file:" + evidence + ")"));
        m.put("entity-escaped", docket("![证据图](&#102;ile://" + evidence + ")"));
        m.put("http", docket("![证据图](" + base + "/x.png)"));
        m.put("redirect to internal", docket("![证据图](" + base + "/public/to-internal)"));
        m.put("reference file", "![证据图][r]\n\n[r]: file://" + evidence);
        m.put("reference http", "![证据图][r]\n\n[r]: " + base + "/x.png");
        for (Map.Entry<String, String> e : m.entrySet()) {
            Result r = render(e.getValue());
            assertEquals(0, r.images(), e.getKey());
            assertFalse(r.fileRead(), e.getKey());
            assertEquals(0, r.internalRequests(), e.getKey());
            assertTrue(r.text().contains("证据图"), e.getKey());
        }
    }

    /** 上面的「没读过」不是因为访问时间在这个文件系统上不更新。 */
    @Test
    void aReadOfTheEvidenceIsNoticed() throws Exception {
        StyleProfileResolver reading = mock(StyleProfileResolver.class);
        when(reading.resolve(any(), any())).thenAnswer(i -> {
            Files.readAllBytes(evidence);
            return StyleProfiles.houseDefault();
        });
        service = new DdExportService(null, null, null, null, null, null, reading, null, new ObjectMapper());
        assertTrue(render("正文").fileRead());
    }

    @Test
    void publicAndDataImagesStillGoIn() throws Exception {
        assertEquals(1, render(docket("![图](" + base + "/public/x.png)")).images());
        assertEquals(1, render(docket("![图](" + dataUrl + ")")).images());
    }
}
