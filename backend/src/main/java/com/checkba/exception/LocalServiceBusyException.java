// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.exception;

/**
 * 本地可选组件正在运行，但本次请求在读超时内未完成（典型如冷启动首次加载模型）。
 *
 * <p>与 {@link FeatureNotConfiguredException}（4001，组件未安装或未启动，引导用户去下载）
 * 严格区分：组件已就绪，只是响应偏慢，提示用户稍候重试而非重装组件。
 */
public class LocalServiceBusyException extends RuntimeException {

    private final String feature;

    public LocalServiceBusyException(String feature, String message, Throwable cause) {
        super(message, cause);
        this.feature = feature;
    }

    public String getFeature() {
        return feature;
    }
}
