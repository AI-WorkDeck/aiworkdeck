// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.AppLanguageService;
import com.checkba.service.account.MachineAccountGuard;
import com.checkba.util.AppLocale;
import com.checkba.util.GeoIpLocaleResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 应用语言设置。鉴权口径同 TelemetryController：GET 无鉴权（启动链在登录前就要读），
 * POST 要求登录。桌面 local-mode 自动解析为本机用户，直接可改；server 模式下这里写的是
 * 整台服务器的默认语言，只有管理员能改。每个用户自己的界面语言存在客户端，随请求用
 * X-App-Language 头声明（AppLanguageRequestFilter），不经过这里。
 */
@RestController
@RequestMapping("/api/app")
@RequiredArgsConstructor
public class AppLanguageController {

    private final AppLanguageService appLanguage;
    private final MachineAccountGuard machineAccountGuard;

    @GetMapping("/language")
    public Map<String, Object> getLanguage(HttpServletRequest httpRequest) {
        Map<String, Object> r = new HashMap<>();
        r.put("code", 0);
        r.put("language", appLanguage.language());
        r.put("supportedLocales", AppLocale.catalogMetadata());
        r.put("aiBlockedFiles", com.checkba.service.AiBlockedFeature.on()); // 「不给 AI 看」 switch, dev-board#2801
        String geoCountry = GeoIpLocaleResolver.extractCountryCode(httpRequest);
        if (geoCountry != null) {
            r.put("geoCountry", geoCountry);
            AppLocale geoLocale = GeoIpLocaleResolver.fromCountryCode(geoCountry);
            if (geoLocale != null) {
                r.put("geoLocale", geoLocale.code());
            }
        }
        return r;
    }

    @PostMapping("/language")
    public Map<String, Object> setLanguage(
            @RequestBody LanguageRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("未登录");
        machineAccountGuard.requireServerSettingScope(sessionId);
        appLanguage.setLanguage(request == null ? null : request.getLanguage());
        return getLanguage(httpRequest);
    }

    @Data
    public static class LanguageRequest {
        private String language;
    }
}
