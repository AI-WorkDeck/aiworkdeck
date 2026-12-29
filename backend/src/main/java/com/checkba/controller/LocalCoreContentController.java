// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.localcore.LocalCoreApplication;
import com.checkba.localcore.LocalCoreContentHttp;
import com.checkba.storage.ProjectStorageResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import javax.sql.DataSource;
import java.io.IOException;

/** Retains the exact content protocol after the public gateway hands ownership to Spring. */
@RestController
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class LocalCoreContentController {
    private final ObjectProvider<LocalCoreApplication> application;
    private final DataSource database;
    private final ProjectStorageResolver storage;
    public LocalCoreContentController(ObjectProvider<LocalCoreApplication> application, DataSource database,
                                      ProjectStorageResolver storage) {
        this.application = application; this.database = database; this.storage = storage;
    }

    @RequestMapping("/api/local-core/projects/{projectId}/files/{fileId}/content/**")
    public void content(HttpServletRequest request, HttpServletResponse response) throws IOException {
        LocalCoreApplication local = application.getIfAvailable();
        if (local != null && local.handleContent(request, response)) return;
        // dev-board#2891: with the local core off (the default), input recovery is still served here.
        if (!LocalCoreContentHttp.inputRecoveryOnly(database, storage.globalRoot(), new ObjectMapper())
                .handle(request, response)) response.setStatus(404);
    }
}
