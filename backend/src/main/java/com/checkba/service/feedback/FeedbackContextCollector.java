// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import ch.qos.logback.classic.LoggerContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 反馈的服务端上下文：版本、运行环境、后端日志尾巴。
 *
 * <p>为什么在服务端采而不是让客户端传：版本号与日志是**判断这条反馈可不可信**的依据，
 * 客户端传什么都行的字段没有取证价值。客户端只负责它自己才知道的部分
 * （当前页面、窗口尺寸、最近的前端报错），那部分单独放在 client 段里。
 */
@Service
public class FeedbackContextCollector {

    private final String appVersion;
    private final SafeLogTail logTail = new SafeLogTail();

    public FeedbackContextCollector(@Value("${telemetry.app-version:dev}") String appVersion) {
        this.appVersion = com.checkba.util.EffectiveAppVersion.resolve(appVersion);
    }

    @PostConstruct
    void startRecording() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) return;
        logTail.setContext(context);
        logTail.start();
        context.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(logTail);
    }

    @PreDestroy
    void stopRecording() {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) context.getLogger(Logger.ROOT_LOGGER_NAME).detachAppender(logTail);
        logTail.stop();
    }

    public String appVersion() {
        return appVersion;
    }

    public String platform() {
        return System.getProperty("os.name", "?") + " " + System.getProperty("os.version", "")
                + " (" + System.getProperty("os.arch", "?") + ")";
    }

    /** 运行环境快照（不含任何密钥/路径以外的敏感信息）。 */
    public Map<String, Object> runtimeInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("appVersion", appVersion);
        m.put("platform", platform());
        m.put("java", System.getProperty("java.version", "?"));
        Runtime rt = Runtime.getRuntime();
        m.put("heapUsedMb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        m.put("heapMaxMb", rt.maxMemory() / (1024 * 1024));
        return m;
    }

    /** 本次启动以来的后端日志尾巴，已去掉文件名、正文与令牌（{@link SafeLogTail}）；没有就是空串。 */
    public String backendLogTail() {
        return logTail.text();
    }
}
