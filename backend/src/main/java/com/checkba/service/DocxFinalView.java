// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 「转为 PDF」导出最终稿视图（dev-board#1967）：DOCX 里有未处理的修订时，给一份**临时副本**的
 * word/settings.xml 写上 {@code <w:revisionView w:markup="0" w:insDel="0" w:formatting="0"/>}，
 * LibreOffice 按「不显示修订」装载，PDF 里是接受后的正文：没有删除线、彩色下划线和页边修订线。
 * 源文件一个字节不动，修订本身也不被接受或丢弃；只影响这次排版的显示方式。
 */
final class DocxFinalView {
    private DocxFinalView() { }

    /** 修订标记：插入、删除、移动（格式修订 *PrChange 不计数，它们不会显示成删改文字）。 */
    private static final Pattern REVISION = Pattern.compile("<w:(?:ins|del|moveFrom|moveTo)[\\s>]");
    private static final Pattern STORY = Pattern.compile("word/(?:document|header\\d*|footer\\d*|footnotes|endnotes)\\.xml");
    private static final Pattern EXISTING_VIEW = Pattern.compile("<w:revisionView\\b[^>]*/>|<w:revisionView\\b[^>]*>.*?</w:revisionView>", Pattern.DOTALL);
    private static final Pattern SETTINGS_OPEN = Pattern.compile("<w:settings\\b[^>]*>");
    static final String FINAL_VIEW = "<w:revisionView w:markup=\"0\" w:insDel=\"0\" w:formatting=\"0\"/>";

    record Result(byte[] bytes, int revisions) { }

    /** 读不懂（不是 zip、没有 settings.xml）时原样返回，交给转换器按原样排版。 */
    static Result apply(byte[] docx) {
        int revisions = 0;
        boolean hasSettings = false;
        try (var in = new ZipInputStream(new ByteArrayInputStream(docx))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (STORY.matcher(e.getName()).matches()) {
                    Matcher m = REVISION.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    while (m.find()) revisions++;
                } else if ("word/settings.xml".equals(e.getName())) {
                    hasSettings = true;
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            return new Result(docx, 0);
        }
        if (revisions == 0 || !hasSettings) return new Result(docx, revisions);
        try (var in = new ZipInputStream(new ByteArrayInputStream(docx));
             var buf = new ByteArrayOutputStream(docx.length + 256)) {
            try (var out = new ZipOutputStream(buf)) {
                for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                    byte[] data = in.readAllBytes();
                    if ("word/settings.xml".equals(e.getName())) data = withFinalView(data);
                    out.putNextEntry(new ZipEntry(e.getName()));
                    out.write(data);
                    out.closeEntry();
                }
            }
            return new Result(buf.toByteArray(), revisions);
        } catch (IOException | IllegalArgumentException e) {
            return new Result(docx, revisions);
        }
    }

    private static byte[] withFinalView(byte[] settingsXml) {
        String xml = EXISTING_VIEW.matcher(new String(settingsXml, StandardCharsets.UTF_8)).replaceAll("");
        Matcher open = SETTINGS_OPEN.matcher(xml);
        if (!open.find()) return settingsXml;
        return (xml.substring(0, open.end()) + FINAL_VIEW + xml.substring(open.end())).getBytes(StandardCharsets.UTF_8);
    }
}
