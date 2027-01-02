// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.LangText;
import com.checkba.service.meeting.LocalAsrClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 对话输入框的语音输入：{@code POST /api/asr/local/dictate {audioBase64, format}} → {@code {code:0, text}}。
 *
 * <p>只走本机识别，录音不离开这台电脑；没有云端退路，识别不了就照实说。
 * 录音只在转写期间落一份临时文件，转完就删；录音和文字都不进日志。
 * 失败是 {@code {code:1, status, message}}，{@code status} 取探测四态，另有 BUSY、FAILED、INVALID。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class LocalDictationController {

    /** 界面最长录五分钟，约 1.2 MB；留足余量。 */
    static final int MAX_BYTES = 12 * 1024 * 1024;
    private static final Set<String> FORMATS = Set.of("webm", "ogg", "m4a", "mp4", "wav", "mp3");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final LocalAsrClient localAsrClient;

    public record DictationRequest(String audioBase64, String format) { }

    @PostMapping("/api/asr/local/dictate")
    public ResponseEntity<?> dictate(
            @RequestBody DictationRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(401).body(LangText.of("请先登录", "Please sign in first"));
        }
        String format = request.format() == null ? "" : request.format().toLowerCase(Locale.ROOT);
        byte[] audio = decode(request.audioBase64());
        if (audio == null || !FORMATS.contains(format)) {
            return failed("INVALID", LangText.of("这段录音读不出来，请重新说一次。",
                    "This recording could not be read. Please try again."));
        }
        LocalAsrClient.ProbeResult probe = localAsrClient.probe();
        if (!probe.ready() && probe.status() != LocalAsrClient.Status.SERVICE_DOWN) {
            return failed(probe.status().name(), probe.message());
        }
        if (localAsrClient.busy()) {
            return failed("BUSY", LangText.of("本机正在转写另一段录音，等它完成后再试。",
                    "Another recording is being transcribed on this computer. Try again when it finishes."));
        }
        Path file = null;
        try {
            file = Files.createTempFile("dictation-", "." + format);
            Files.write(file, audio);
            localAsrClient.userAsked();
            String text = JSON.readTree(localAsrClient.transcribe(file.toFile())).path("text").asText("").trim();
            return ResponseEntity.ok(Map.of("code", 0, "text", text));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failed();
        } catch (Exception e) {
            // 识别服务的报错里可能带着正文，只记类型
            log.warn("Local dictation failed: {}", e.getClass().getSimpleName());
            return failed();
        } finally {
            delete(file);
        }
    }

    private static byte[] decode(String base64) {
        if (base64 == null || base64.isBlank() || base64.length() > MAX_BYTES / 3 * 4 + 4) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(base64);
            return bytes.length == 0 ? null : bytes;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ResponseEntity<?> failed() {
        return failed("FAILED", LangText.of("这段话没有转成文字。", "This recording could not be turned into text."));
    }

    private static ResponseEntity<?> failed(String status, String message) {
        return ResponseEntity.ok(Map.of("code", 1, "status", status, "message", message));
    }

    private static void delete(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            file.toFile().deleteOnExit();
            log.warn("Could not delete a dictation recording right away: {}", e.getClass().getSimpleName());
        }
    }
}
