// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.tabular;

import com.checkba.service.tabular.TabularShareException;
import com.checkba.service.tabular.TabularShareService;
import com.checkba.util.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public read-only endpoints and hardened HTML entry for External Scoped Tabular Review Shares
 * (dev-board#2558). Strictly read-only, no-store, no-referrer, noindex, frame-ancestors 'none'.
 */
@Controller
public class TabularSharePublicController {

    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' data:; font-src 'self'; connect-src 'self'; object-src 'none'; "
            + "base-uri 'self'; frame-ancestors 'none'";

    private final TabularShareService shareService;

    public TabularSharePublicController(TabularShareService shareService) {
        this.shareService = shareService;
    }

    /** Serves the hardened static Obsidian Pine read-only share web view for /share/tabular/{token}. */
    @GetMapping({"/share/tabular/{token}", "/share/tabular/{token}/"})
    public String viewPage(@PathVariable String token, HttpServletResponse response) {
        applySecurityHeaders(response);
        response.setHeader("Content-Security-Policy", CSP);
        return "forward:/tabular-share/index.html";
    }

    /** Public share metadata (title, requiresPasscode, expiresAt, capabilities) without leaking data. */
    @GetMapping("/api/public/tabular-share/{token}/meta")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> meta(@PathVariable String token, HttpServletRequest request) {
        try {
            Map<String, Object> data = shareService.getPublicMeta(token, ClientIp.of(request));
            return okResponse(data);
        } catch (TabularShareException e) {
            return errResponse(e);
        }
    }

    /** Verifies optional passcode (rate-limited) and returns strictly projected read-only table data. */
    @PostMapping("/api/public/tabular-share/{token}/access")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> access(
            @PathVariable String token,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        String passcode = body != null && body.get("passcode") instanceof String s ? s : null;
        try {
            Map<String, Object> data = shareService.accessPublicShare(token, passcode, ClientIp.of(request));
            return okResponse(data);
        } catch (TabularShareException e) {
            return errResponse(e);
        }
    }

    private static ResponseEntity<Map<String, Object>> okResponse(Map<String, Object> data) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", data);
        return ResponseEntity.ok()
                .headers(securityHeaders())
                .body(body);
    }

    private static ResponseEntity<Map<String, Object>> errResponse(TabularShareException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.status().value());
        body.put("reason", e.reason());
        body.put("message", e.getMessage() == null ? "" : e.getMessage());
        return ResponseEntity.status(e.status())
                .headers(securityHeaders())
                .body(body);
    }

    private static HttpHeaders securityHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setCacheControl(CacheControl.noStore());
        h.setPragma("no-cache");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "no-referrer");
        h.set("X-Robots-Tag", "noindex, nofollow");
        return h;
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
    }
}
