// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import com.checkba.util.CapturedLogs;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;

import static com.checkba.util.CapturedLogs.MARK;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** 网页请求失败的日志：方法、路径模板、错误码与位置都在，数据库原话、文件名与原始路径不在；回给前端的话不变。 */
class GlobalExceptionHandlerLogTest {

    @RestController
    static class Failing {
        @GetMapping("/api/test-files/{name}/save")
        String save(@PathVariable("name") String name) {
            throw new DataIntegrityViolationException("could not execute statement [" + name + "]", new RuntimeException(
                    new SQLException("ERROR: duplicate key value violates unique constraint \"uk\"\n  Detail: Key (phone)=(" + name + ") already exists.", "23505")));
        }

        @GetMapping("/api/test-files/{name}/open")
        String open(@PathVariable("name") String name) {
            throw new IllegalArgumentException("文件不存在：" + name + ".docx");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Failing()).setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void aDatabaseErrorKeepsItsStateAndRouteAndNoValue() throws Exception {
        try (CapturedLogs logs = new CapturedLogs("com.checkba")) {
            mvc.perform(get("/api/test-files/{name}/save", MARK).param("q", MARK)).andExpect(jsonPath("$.code").value(1));
            logs.assertClean("ERROR", "GlobalExceptionHandler caught Exception: GET /api/test-files/{name}/save",
                    "DataIntegrityViolationException at GlobalExceptionHandlerLogTest.java:", "SQLState=23505 code=0");
        }
    }

    @Test
    void aRefusalNamingAFileLogsItsTypeAndLength() throws Exception {
        String words = "文件不存在：" + MARK + ".docx";
        try (CapturedLogs logs = new CapturedLogs("com.checkba")) {
            mvc.perform(get("/api/test-files/{name}/open", MARK)).andExpect(jsonPath("$.message").value(words));
            logs.assertClean("caught IllegalArgumentException: GET /api/test-files/{name}/open message=[" + words.length() + " chars]");
        }
    }
}
