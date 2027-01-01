// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

/** 给别的领域的测试用：从创建起记录，{@link #text()} 就是此刻「报告问题」会带走的后端日志。 */
public final class RecordedFeedbackLog implements AutoCloseable {

    private final FeedbackContextCollector collector = new FeedbackContextCollector("test");

    public RecordedFeedbackLog() {
        collector.startRecording();
    }

    public String text() {
        return collector.backendLogTail();
    }

    @Override
    public void close() {
        collector.stopRecording();
    }
}
