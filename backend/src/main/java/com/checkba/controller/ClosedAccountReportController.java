// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.account.ClosedAccountReport;
import com.checkba.service.account.SignInChangeService;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 管理员只读：官网已注销、本机还留着的账号与各表行数。用法见 deploy/cloud/README.md；没有对应的删除接口。 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "security.awdk-login-enabled", havingValue = "true")
public class ClosedAccountReportController {

    private final ClosedAccountReport report;
    private final SignInChangeService changes;
    private final UserRepository users;
    private final AdminAccessService adminAccess;

    @GetMapping("/api/admin/closed-accounts")
    public ResponseEntity<?> closedAccounts(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return answer(sessionId, report::build);
    }

    /** 只数不动：打开 account.closed-list-enabled 之前，看它第一次会影响多少账号和项目（dev-board#2970）。 */
    @GetMapping("/api/admin/closed-accounts/website-list")
    public ResponseEntity<?> countFromWebsiteList(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return answer(sessionId, changes::countClosedAccounts);
    }

    private ResponseEntity<?> answer(String sessionId, java.util.function.Supplier<?> data) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null || users.findById(userId).filter(adminAccess::isAdmin).isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", 1,
                    "message", LangText.of("需要管理员权限", "Admin access required")));
        }
        try {
            return ResponseEntity.ok(Map.of("code", 0, "message", "OK", "data", data.get()));
        } catch (MobileBillingException e) {
            return ResponseEntity.ok(Map.of("code", 1, "message", LangText.of(
                    "官网没有给出明确答复，本次没有生成报告，请稍后再试",
                    "The website did not give a clear answer, so no report was produced. Please try again later")));
        }
    }
}
