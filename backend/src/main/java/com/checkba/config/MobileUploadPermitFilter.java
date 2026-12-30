// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import com.checkba.controller.AuthController;
import com.checkba.service.mobile.MobileUploadCountService;
import com.checkba.service.mobile.MobileUploadPolicyService;
import com.checkba.util.LogSafe;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Checks a phone's upload permit before the server takes the file out of the request (dev-board#484), so a refused photo
 * or recording is never written to disk here, not even as a temporary file. It must not ask for request parameters:
 * that would read the whole form. Without a permit the target is unknown until the form is read; the controller checks then.
 */
@Component
@Slf4j
public class MobileUploadPermitFilter extends OncePerRequestFilter implements Ordered {
    /** As much as one upload may hold; an older phone shows our message only once its file has been taken in. */
    private static final long MAX_DISCARDED = 210L * 1024 * 1024;

    private final MobileUploadPolicyService policy;
    private final MobileUploadCountService counts;
    private final ObjectMapper json;

    public MobileUploadPermitFilter(MobileUploadPolicyService policy, MobileUploadCountService counts, ObjectMapper json) {
        this.policy = policy;
        this.counts = counts;
        this.json = json;
    }

    /** After CORS and the request language: the refusal is text for the user. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 30;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !"/api/mobile/media".equals(UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Long user = AuthController.getUserIdFromSession(request.getHeader("X-Session-Id"));
        if (user == null) {
            chain.doFilter(request, response); // the controller answers as for any request without a login
            return;
        }
        String permit = request.getHeader(MobileUploadPolicyService.HEADER);
        try {
            counts.count(user, request.getHeader("User-Agent"), request.getHeader("Referer"), permit != null && !permit.isBlank());
        } catch (RuntimeException e) {
            log.warn("Upload not counted: {}", LogSafe.why(e));
        }
        MobileUploadPolicyService.Refusal refusal = policy.beforeReading(user, permit);
        if (refusal == null) {
            chain.doFilter(request, response);
            return;
        }
        discard(request.getInputStream());
        log.info("Phone upload refused before reading: {}", refusal.kind());
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getOutputStream(), refusal.envelope());
    }

    private static void discard(InputStream body) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long left = MAX_DISCARDED;
        for (int n; left > 0 && (n = body.read(buffer)) >= 0; ) left -= n;
    }
}
