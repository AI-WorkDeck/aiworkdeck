// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.service.LangText;

import java.io.IOException;
import java.io.InputStream;

/**
 * The files behind the first tasks on the Welcome tab. Every party and fact in them is invented.
 * Chinese interfaces get the Chinese files, all other languages the English ones.
 * Regenerate with {@code scripts/samples/}; don't hand-edit the binaries.
 */
public enum SampleDocuments {
    CONTRACT("contract", "docx", "示例-设备采购合同.docx", "Sample - Equipment Purchase Agreement.docx"),
    SCAN("scan", "pdf", "示例-催款函（扫描件）.pdf", "Sample - Demand for Payment (scan).pdf");

    private final String kind;
    private final String extension;
    private final String nameZh;
    private final String nameEn;

    SampleDocuments(String kind, String extension, String nameZh, String nameEn) {
        this.kind = kind;
        this.extension = extension;
        this.nameZh = nameZh;
        this.nameEn = nameEn;
    }

    public static SampleDocuments of(String kind) {
        for (SampleDocuments sample : values()) if (sample.kind.equals(kind)) return sample;
        throw new IllegalArgumentException(LangText.of("没有这份示例文件", "There is no such sample file"));
    }

    public String fileType() { return extension; }

    public String fileName() { return LangText.of(nameZh, nameEn); }

    public byte[] content() {
        String resource = "/samples/" + kind + LangText.of("-zh.", "-en.") + extension;
        try (InputStream in = SampleDocuments.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("bundled sample missing: " + resource);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }
}
