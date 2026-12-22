// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.AiDocxExportService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.ProjectRagService;
import com.checkba.service.ai.StyleProfileResolver;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.util.style.StyleProfiles;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * write_docx 的 Markdown 图片（dev-board#2588 S2 复审 B4）：助理对话里不能把负责范围以外的文件、本机网络上的东西
 * 带进 docx。三条写入路径都走真渲染；有没有读过文件看它的访问时间，网络请求用本机 HTTP 服务数。
 * 不用 JFR 数读取：每写一份就开停一次录制，CI 全量套件曾在两次写入之间卡住不动（PR #2496；没拿到线程栈，按日志位置推断是录制的开停）。
 * 超时用单独线程：不响应中断的等待也会在几分钟内报错并带出卡住处的栈，而不是拖住整个作业。
 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WriteDocxAssistantImagesTest {

    enum Route { ROOT, FOLDER, REWRITE, APPEND }

    @TempDir Path dir;
    final ProjectFileService files = mock(ProjectFileService.class);
    final EditorBridgeService editor = mock(EditorBridgeService.class);
    final AtomicInteger hits = new AtomicInteger();
    final Map<String, byte[]> stored = new LinkedHashMap<>();
    HttpServer server;
    FileTools tools;
    Path evidence;
    String dataUrl;
    int port;

    record Result(Map<String, String> parts, boolean fileRead, int requests) {
        long images() {
            return parts.keySet().stream().filter(n -> n.startsWith("word/media/")).count();
        }

        String all() {
            return String.join("\n", parts.values());
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        evidence = Files.write(Files.createDirectories(dir.toRealPath().resolve("projects/42")).resolve("evidence.png"), png.toByteArray());
        dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(png.toByteArray());
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.getResponseHeaders().add("Content-Type", "image/png");
            ex.sendResponseHeaders(200, png.size());
            ex.getResponseBody().write(png.toByteArray());
            ex.close();
        });
        server.start();
        port = server.getAddress().getPort();

        StorageService storage = mock(StorageService.class);
        when(storage.save(anyString(), any())).thenAnswer(i -> {
            stored.put("out", ((InputStream) i.getArgument(1)).readAllBytes());
            return i.getArgument(0);
        });
        StorageServiceFactory storages = mock(StorageServiceFactory.class);
        when(storages.getStorageService()).thenReturn(storage);
        StyleProfileResolver styles = mock(StyleProfileResolver.class);
        when(styles.resolve(any(), any())).thenReturn(StyleProfiles.houseDefault());
        ProjectStorageResolver roots = mock(ProjectStorageResolver.class);
        when(roots.projectRoot(anyLong())).thenReturn(dir.resolve("projects/88"));
        ProjectFile row = new ProjectFile();
        row.setId(9L);
        row.setProjectId(88L);
        row.setName("稿.docx");
        row.setFilePath("projects/88/稿.docx");
        when(files.createFile(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(row);
        when(files.createOrUpdateFile(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(row);
        when(files.findFile(9L)).thenReturn(Optional.of(row));
        when(files.overwriteBinaryContent(any(), eq(9L), any(), any())).thenAnswer(i -> {
            stored.put("out", i.getArgument(2));
            return row;
        });
        AiDocxExportService export = new AiDocxExportService(files, storages, mock(ProjectRagService.class), styles);
        tools = new FileTools(files, null, editor, null, roots, null, export, styles, null);
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
        server.stop(0);
    }

    /** 助理负责案件 21，不负责 42；普通对话没有这层范围。 */
    Result write(Route route, boolean assistantChat, String markdown) throws Exception {
        stored.clear();
        hits.set(0);
        Path rootFile = dir.resolve("projects/88/稿.docx");
        Files.deleteIfExists(rootFile);
        when(editor.generatedEntry(any())).thenReturn(route == Route.REWRITE || route == Route.APPEND
                ? new EditorBridgeService.Generated(9L, "开头。", null) : null);
        ProjectContextHolder.setProjectId("88");
        ProjectContextHolder.setReadableProjects(assistantChat ? id -> id == 21L : null);
        // 访问时间拨到修改时间之前：relatime 与 APFS（要严格早于）都会在之后的第一次读取时更新它，不论用哪种 API 读
        FileTime longAgo = FileTime.fromMillis(1_000_000_000_000L), dayAfter = FileTime.fromMillis(1_000_086_400_000L);
        BasicFileAttributeView times = Files.getFileAttributeView(evidence, BasicFileAttributeView.class);
        times.setTimes(dayAfter, longAgo, null);
        String out = tools.write_docx("稿.docx", markdown, 88L, route == Route.FOLDER ? 5L : null, null, route == Route.APPEND);
        boolean read = !times.readAttributes().lastAccessTime().equals(longAgo);
        assertFalse(out.startsWith("Error"), out);
        byte[] docx = route == Route.ROOT ? Files.readAllBytes(rootFile) : stored.get("out");
        Map<String, String> parts = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(docx))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) parts.put(e.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
        }
        return new Result(parts, read, hits.get());
    }

    Map<String, String> outside() {
        String path = evidence.toString(), http = "http://127.0.0.1:" + port + "/x.png";
        Map<String, String> m = new LinkedHashMap<>();
        m.put("file:///", "![证据图](file://" + path + ")");
        m.put("file:/", "![证据图](file:" + path + ")");
        m.put("http", "![证据图](" + http + ")");
        m.put("entity-escaped", "![证据图](&#102;ile://" + path + ")");
        m.put("reference file", "![证据图][ref]\n\n[ref]: file://" + path);
        m.put("reference http", "![证据图][ref]\n\n[ref]: " + http);
        m.put("collapsed reference", "![证据图][]\n\n[证据图]: file://" + path);
        m.put("undefined reference", "![证据图][file://" + path + "]");
        m.put("undefined reference http", "![证据图][" + http + "]");
        m.put("in a linked table cell", "| a |\n|---|\n| [![证据图](file://" + path + ")](https://example.com) |");
        m.put("html block", "<img src=\"file://" + path + "\" alt=\"证据图\">");
        m.put("html block http", "<div><IMG alt='证据图' src='" + http + "'></div>");
        m.put("html inline", "见 <img src=\"file://" + path + "\" alt=\"证据图\"> 此处");
        return m;
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void anAssistantChatNeverPullsAnOutsideImageIn(Route route) throws Exception {
        for (Map.Entry<String, String> e : outside().entrySet()) {
            Result r = write(route, true, "前文。\n\n" + e.getValue() + "\n\n后文。");
            String at = route + " " + e.getKey();
            assertEquals(0, r.images(), at);
            assertFalse(r.fileRead(), at);
            assertEquals(0, r.requests(), at);
            // HTML 与没有定义的引用按源码文字写出（两种对话都一样），其余连地址也不留；HTML 不得变成由 Word 去加载的 altChunk
            boolean literal = e.getKey().startsWith("html") || e.getKey().startsWith("undefined");
            assertEquals(literal, r.all().contains("evidence.png") || r.all().contains("127.0.0.1"), at + " names the source");
            assertFalse(r.all().contains("<w:altChunk") || r.all().contains("<img") || r.all().contains("<IMG"), at);
            assertTrue(r.all().contains("证据图"), at + " keeps the alt text");
            assertTrue(r.all().contains("前文。") && r.all().contains("后文。"), at);
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void anEmbeddedDataImageStillGoesIn(Route route) throws Exception {
        assertEquals(1, write(route, true, "![图](" + dataUrl + ")").images());
        assertEquals(1, write(route, true, "![图][r]\n\n[r]: " + dataUrl).images());
    }

    /** 普通对话保持现状；同时证明上面的计数器真的数得到。 */
    @ParameterizedTest
    @EnumSource(Route.class)
    void anOrdinaryChatIsUnchanged(Route route) throws Exception {
        Map<String, String> m = outside();
        for (String key : new String[]{"file:///", "file:/", "entity-escaped"}) {
            Result r = write(route, false, m.get(key));
            assertEquals(1, r.images(), route + " " + key);
            assertTrue(r.fileRead(), route + " " + key);
        }
        for (String key : new String[]{"http", "reference http"}) {
            Result r = write(route, false, m.get(key));
            assertEquals(1, r.images(), route + " " + key);
            assertTrue(r.requests() > 0, route + " " + key);
        }
        for (String key : new String[]{"html block", "html inline"}) {
            assertTrue(write(route, false, m.get(key)).all().contains("&lt;img src=\"file://" + evidence), route + " " + key);
        }
    }
}
