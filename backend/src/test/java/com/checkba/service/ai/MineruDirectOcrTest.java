// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ocr.MineruOcrClient;
import com.checkba.service.pack.BuildProfile;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Local scanned OCR without pptx-service (Clean Enterprise Build, dev-board#1941): the backend talks to
 * mineru-service directly. The standard build keeps going through pptx-service, unchanged.
 */
class MineruDirectOcrTest {

    private HttpServer mineru;
    private HttpServer pptx;
    private final List<String> hits = new ArrayList<>();
    private String lastForm = "";

    private static final String MIDDLE = "{\"pdf_info\":[{\"page_idx\":1,\"page_size\":[600,800],\"para_blocks\":[{\"lines\":[{\"bbox\":[1,2,3,4],\"spans\":[{\"content\":\"第二页\"}]}]}]},"
            + "{\"page_idx\":0,\"page_size\":[595,842],\"para_blocks\":[{\"type\":\"table\",\"blocks\":[{\"lines\":[{\"bbox\":[10,20,30,40],"
            + "\"spans\":[{\"content\":\"合同\"},{\"html\":\"<table><tr><td>甲方</td></tr></table>\"}]}]}]},"
            + "{\"lines\":[{\"bbox\":[],\"spans\":[{\"content\":\"no box\"}]}]}]}]}";

    @BeforeEach
    void start() throws Exception {
        mineru = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mineru.createContext("/docs", ex -> { hits.add("mineru:/docs"); ex.sendResponseHeaders(200, -1); ex.close(); });
        mineru.createContext("/file_parse", ex -> {
            hits.add("mineru:/file_parse");
            lastForm = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            String middle = MIDDLE.replace("\"", "\\\"");
            String body = "{\"error\":null,\"results\":{\"scan\":{\"md_content\":\"# 合同\\n![](images/a.jpg)\\n![](images/missing.jpg)\","
                    + "\"middle_json\":\"" + middle + "\",\"images\":{\"a.jpg\":\"data:image/jpeg;base64,QUJD\"}}}}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mineru.start();
        pptx = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pptx.createContext("/", ex -> {
            hits.add("pptx:" + ex.getRequestURI().getPath());
            byte[] b = "{\"data\":{\"markdown\":\"from pptx-service\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        pptx.start();
    }

    @AfterEach
    void stop() {
        mineru.stop(0);
        pptx.stop(0);
        System.clearProperty(BuildProfile.PROPERTY);
    }

    private String mineruUrl() { return "http://127.0.0.1:" + mineru.getAddress().getPort(); }

    private PptxServiceClient client() {
        PptxServiceClient c = new PptxServiceClient();
        c.setBaseUrl("http://127.0.0.1:" + pptx.getAddress().getPort());
        c.setMineruBaseUrl(mineruUrl());
        c.setTimeoutSeconds(10);
        return c;
    }

    @Test
    @DisplayName("client: layout output has sorted pages with boxed lines, table text from html, referenced images and warnings")
    void layoutResult(@TempDir Path tmp) throws Exception {
        Path pdf = Files.writeString(tmp.resolve("s.pdf"), "%PDF-1.7");
        var data = new MineruOcrClient(mineruUrl(), 30).ocrPdf(pdf.toString(), true);

        assertTrue(data.getStr("markdown").startsWith("# 合同"));
        var pages = data.getJSONArray("pages");
        assertEquals(2, pages.size());
        assertEquals(595, pages.getJSONObject(0).getInt("width"), "page_idx order, not array order");
        var lines = pages.getJSONObject(0).getJSONArray("lines");
        assertEquals(1, lines.size(), "a line without a box is dropped");
        assertEquals("合同甲方", lines.getJSONObject(0).getStr("text"));
        assertEquals("第二页", pages.getJSONObject(1).getJSONArray("lines").getJSONObject(0).getStr("text"));
        assertEquals("QUJD", data.getJSONObject("images").getStr("images/a.jpg"));
        assertEquals(1, data.getJSONArray("warnings").size(), "the image the service did not return is reported");
        assertTrue(lastForm.contains("return_images") && lastForm.contains("return_middle_json") && lastForm.contains("pipeline"));
    }

    @Test
    @DisplayName("client: text-only call asks for no images and returns markdown only; health and errors")
    void textOnlyAndErrors(@TempDir Path tmp) throws Exception {
        Path pdf = Files.writeString(tmp.resolve("s.pdf"), "%PDF-1.7");
        var data = new MineruOcrClient(mineruUrl(), 30).ocrPdf(pdf.toString(), false);
        assertEquals(1, data.size());
        assertFalse(lastForm.contains("return_images"));
        assertTrue(new MineruOcrClient(mineruUrl(), 5).isHealthy());
        assertFalse(new MineruOcrClient("", 5).isHealthy());
        assertFalse(new MineruOcrClient("http://127.0.0.1:1", 5).isHealthy());
        assertThrows(IllegalStateException.class, () -> new MineruOcrClient("", 5).ocrPdf(pdf.toString(), false));
        assertThrows(IllegalStateException.class, () -> MineruOcrClient.parse("{\"results\":{\"x\":{\"md_content\":\"\"}}}", false));
        assertThrows(IllegalStateException.class, () -> MineruOcrClient.parse("{\"error\":\"boom\"}", false));
    }

    @Test
    @DisplayName("clean build: PptxServiceClient OCR goes to mineru-service and never touches pptx-service")
    void cleanRoutesToMineru(@TempDir Path tmp) throws Exception {
        System.setProperty(BuildProfile.PROPERTY, "clean");
        Path pdf = Files.writeString(tmp.resolve("s.pdf"), "%PDF-1.7");
        PptxServiceClient c = client();

        assertTrue(c.isLocalOcrHealthy());
        assertTrue(c.ocrPdfToMarkdown(pdf.toString()).startsWith("# 合同"));
        assertTrue(c.ocrPdfLocal(pdf.toString(), true).containsKey("pages"));
        assertTrue(hits.stream().noneMatch(h -> h.startsWith("pptx:")), hits.toString());
    }

    @Test
    @DisplayName("standard build: unchanged, OCR still goes through pptx-service")
    void standardRoutesToPptx(@TempDir Path tmp) throws Exception {
        if (System.getenv(BuildProfile.ENV) != null) return;
        Path pdf = Files.writeString(tmp.resolve("s.pdf"), "%PDF-1.7");
        PptxServiceClient c = client();

        assertEquals("from pptx-service", c.ocrPdfToMarkdown(pdf.toString()));
        assertTrue(hits.contains("pptx:/api/pdf/ocr-markdown-local"), hits.toString());
        assertTrue(hits.stream().noneMatch(h -> h.startsWith("mineru:")), hits.toString());
    }
}
