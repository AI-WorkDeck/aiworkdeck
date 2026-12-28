// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import com.checkba.service.storage.StorageLocationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * 文件存储位置：对所有人开放，不看权益（dev-board#2827）。
 *
 * <p>三个端点都只在<b>单机模式</b>下可用：搬的是本机磁盘目录，只在桌面单机版有意义。
 * 团队服务器上让任意成员从浏览器改服务端存储路径，等于把整台服务器的
 * 文件系统交出去（延续 local-folder-projects 的同款判断）。</p>
 */
@RestController
@RequestMapping("/api/storage/location")
public class StorageLocationController {

    private final StorageLocationService storageLocationService;
    private final boolean localMode;

    public StorageLocationController(StorageLocationService storageLocationService,
                                     @Value("${security.local-mode:false}") boolean localMode) {
        this.storageLocationService = storageLocationService;
        this.localMode = localMode;
    }

    /** 当前位置，只读展示。 */
    @GetMapping
    public Map<String, Object> current(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireLocalDesktop(sessionId);
        Map<String, Object> data = new HashMap<>(storageLocationService.current());
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", data);
        return result;
    }

    /**
     * 恢复默认位置。不搬也不删任何文件，只把指针换回默认目录，原目录内容原样留着。
     */
    @PostMapping("/reset")
    public Map<String, Object> reset(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        requireLocalDesktop(sessionId);
        Map<String, Object> data;
        try {
            data = storageLocationService.resetToDefault();
        } catch (com.checkba.storage.StorageException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", LangText.of("已恢复默认位置。原目录中的文件一个都没有删除，仍在原处。",
                "Restored to the default location. No files in the original directory were deleted; they remain in place."));
        result.put("data", data);
        return result;
    }

    @PostMapping
    public Map<String, Object> move(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody MoveRequest request) {
        requireLocalDesktop(sessionId);
        Map<String, Object> data;
        try {
            data = storageLocationService.migrate(request == null ? null : request.getPath());
        } catch (com.checkba.storage.StorageException e) {
            // StorageException 默认落到通用处理器，被替换成「服务器内部错误」——那对用户毫无帮助：
            // 「请选择一个空目录」「目录不可写」正是他下一步该做什么。这里的每条文案都是
            // StorageLocationService 亲手写的、不含路径的用户语言，转成 IllegalArgumentException
            // 原样送出去是安全的（越界围栏等带路径的 StorageException 不经过这条路径）。
            throw new IllegalArgumentException(e.getMessage());
        }
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", LangText.of("已迁移。原目录保留为备份，确认无误后可自行删除。",
                "Migration complete. The original directory is kept as a backup; you may delete it yourself once you've confirmed everything is correct."));
        result.put("data", data);
        return result;
    }

    private void requireLocalDesktop(String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            throw new UnauthorizedException("请先登录");
        }
        if (!localMode) {
            throw new IllegalArgumentException(LangText.of("该功能仅在本机单机版可用", "This feature is only available in the local desktop edition"));
        }
    }

    public static class MoveRequest {
        private String path;

        public String getPath() { return path; }

        public void setPath(String path) { this.path = path; }
    }
}
