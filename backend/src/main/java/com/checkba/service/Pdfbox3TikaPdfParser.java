// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.sax.XHTMLContentHandler;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/**
 * Tika 的 PDF 解析器换成 PDFBox 3 原生 API（dev-board#1976）。
 *
 * <p>Tika 2.9.x 自带的 PDFParser 编译于 PDFBox 2，调 {@code PDDocument.load(...)}；classpath 上是 PDFBox 3，
 * 那个方法不存在，zip、邮件等容器里的 PDF 一被 Tika 递归解析就抛 NoSuchMethodError（Error 不是 Exception，
 * 整轮 AI 对话随之中断）。本类经 META-INF/services 注册，Tika 的 DefaultParser 对同一类型优先用非 Tika 自带的解析器，
 * 所以所有 {@code new Tika()}（DocumentTextService、SessionTitleSuggester、langchain4j 的 ApacheTikaDocumentParser）
 * 遇到 PDF 都走这里。只抽文本层；扫描件得到空串，与 {@link DocumentTextService#parsePdf} 一致。
 */
public class Pdfbox3TikaPdfParser implements Parser {

    private static final Set<MediaType> TYPES = Set.of(MediaType.application("pdf"));

    @Override
    public Set<MediaType> getSupportedTypes(ParseContext context) {
        return TYPES;
    }

    @Override
    public void parse(InputStream stream, ContentHandler handler, Metadata metadata, ParseContext context)
            throws IOException, SAXException, TikaException {
        String text;
        try (PDDocument doc = Loader.loadPDF(stream.readAllBytes())) {
            text = new PDFTextStripper().getText(doc);
        } catch (IOException e) {
            // 一份坏的或加密的 PDF 只让这一个条目失败，不连累整个压缩包
            throw new TikaException("PDF could not be read: " + e.getMessage(), e);
        }
        metadata.set(Metadata.CONTENT_TYPE, "application/pdf");
        XHTMLContentHandler xhtml = new XHTMLContentHandler(handler, metadata);
        xhtml.startDocument();
        xhtml.startElement("div");
        xhtml.characters(text);
        xhtml.endElement("div");
        xhtml.endDocument();
    }
}
