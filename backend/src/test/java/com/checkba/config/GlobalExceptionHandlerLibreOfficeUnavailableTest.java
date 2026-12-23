// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import com.checkba.service.LibreOfficePdfConverter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2608：没有 LibreOffice 时，转 PDF 的失败信封带 reason，前端据此直接走内置引擎。 */
class GlobalExceptionHandlerLibreOfficeUnavailableTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @TempDir Path dir;

    @Test
    @DisplayName("LibreOffice 未安装 → code=1 + message + reason=libreoffice_unavailable")
    void notInstalledCarriesReason() {
        var converter = new LibreOfficePdfConverter();
        ReflectionTestUtils.setField(converter, "configuredExecutable", dir.resolve("missing").toString());
        var error = assertThrows(LibreOfficePdfConverter.ConversionException.class,
                () -> converter.convert(new byte[]{1}, "docx"));
        assertEquals(LibreOfficePdfConverter.Failure.NOT_INSTALLED, error.failure);

        Map<String, Object> body = handler.handleLibreOfficeConversion(error).getBody();
        assertEquals(1, body.get("code"));
        assertEquals(error.getMessage(), body.get("message"));
        assertEquals("libreoffice_unavailable", body.get("reason"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @DisplayName("文档自身导致的失败（如退出码非零）不带 reason，前端照旧提示错误")
    void documentFailureHasNoReason() throws Exception {
        var script = dir.resolve("soffice");
        java.nio.file.Files.writeString(script, "#!/bin/sh\nexit 3\n");
        script.toFile().setExecutable(true);
        var converter = new LibreOfficePdfConverter();
        ReflectionTestUtils.setField(converter, "configuredExecutable", script.toString());
        ReflectionTestUtils.setField(converter, "timeoutSeconds", 5L);
        var error = assertThrows(LibreOfficePdfConverter.ConversionException.class,
                () -> converter.convert(new byte[]{1}, "docx"));
        assertEquals(LibreOfficePdfConverter.Failure.EXIT_FAILED, error.failure);

        Map<String, Object> body = handler.handleLibreOfficeConversion(error).getBody();
        assertEquals(1, body.get("code"));
        assertFalse(body.containsKey("reason"));
    }
}
