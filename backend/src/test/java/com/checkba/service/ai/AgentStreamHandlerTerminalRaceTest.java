// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.ai.keep.KeptForms;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * 收尾与在途的那一段正文撞在一起（看门狗、出错、停止、正常写完各一遍）：收尾之后一个字都不再追加，
 * 记下的写法不被拆开，收尾回调看到的快照就是用户看到的全部。交错由 latch 固定，不靠 sleep。
 */
@Timeout(30)
class AgentStreamHandlerTerminalRaceTest {

    private static final String WATCHDOG = "watchdog", ERROR = "error", STOP = "stop", COMPLETE = "complete";

    private final StringBuffer screen = new StringBuffer();
    private final StringBuffer snapshot = new StringBuffer();
    private final StringBuffer editor = new StringBuffer();
    private final AtomicReference<String> snapshotAtEnd = new AtomicReference<>();
    private final AtomicReference<String> screenAtEnd = new AtomicReference<>();
    private final AtomicReference<String> languageAtEnd = new AtomicReference<>();
    private final AtomicInteger ends = new AtomicInteger();
    private final AtomicLong clock = new AtomicLong(1_000_000_000L);
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final AtomicReference<Throwable> thrown = new AtomicReference<>();
    private volatile Thread stream;
    private volatile boolean stopped;
    private AgentStreamHandler h;

    @BeforeEach
    void setUp() {
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            String payload = String.valueOf((Object) inv.getArgument(2));
            screen.append(payload, "{\"content\":\"".length(), payload.length() - 2);
            return null;
        }).when(sse).send(any(), eq("text_delta"), any());
        h = new AgentStreamHandler(sse, "race", mock(TokenUsageService.class), "1", 1L, "m", 0L);
        h.setKeptForms(KeptForms.of(List.of("用“贵公司”，不用“贵司”"), List.of("写函")));
        h.setWeekdays(WeekdayFix.Sources.ofTexts());
        h.setCancellationCheck(() -> stopped);
        h.setOnToken(snapshot::append);
        h.setOnEditorStream(editor::append);
        h.setOnComplete(r -> ended());
        h.setOnError(e -> ended());
        h.setClockForTest(clock::get);
        AppLanguageScope.run("en-US", () -> h.armInactivityWatchdog(3600, 3600));
    }

    private void ended() {
        ends.incrementAndGet();
        snapshotAtEnd.set(snapshot.toString());
        screenAtEnd.set(screen.toString());
        languageAtEnd.set(AppLanguageScope.current());
    }

    /** 只让流线程停在这里，等收尾那一边走完再放行。 */
    private void holdStreamThread() {
        if (Thread.currentThread() != stream) return;
        entered.countDown();
        try {
            assertTrue(resume.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void end(String how) {
        switch (how) {
            case WATCHDOG -> {
                clock.addAndGet(TimeUnit.HOURS.toNanos(2));
                h.runWatchdogTickForTest();
            }
            case ERROR -> h.onError(new IOException("closed"));
            case STOP -> {
                stopped = true;
                h.onError(new IOException("Canceled"));
            }
            default -> h.onComplete(Response.from(AiMessage.from("请贵")));
        }
    }

    /** 流线程送 body 并停在半路；这边收尾；再放行流线程跑完。 */
    private void race(Runnable body, String how) throws Exception {
        stream = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "race-stream");
        stream.start();
        assertTrue(entered.await(20, TimeUnit.SECONDS));
        end(how);
        resume.countDown();
        stream.join(20_000);
        assertFalse(stream.isAlive());
    }

    private void nothingAfterTheEnd(String expected) {
        assertEquals(1, ends.get());
        assertEquals(expected, snapshotAtEnd.get());
        assertEquals(expected, screenAtEnd.get());
        h.onNext("司迟到。");
        assertEquals(expected, snapshot.toString());
        assertEquals(expected, screen.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {WATCHDOG, ERROR, STOP, COMPLETE})
    @DisplayName("那一段刚过终态检查、还没进管线，这边先收了尾：整段丢掉")
    void aTokenStillAtTheDoorIsDropped(String how) throws Exception {
        h.onNext("请贵");
        h.setCancellationCheck(() -> {
            boolean seen = stopped;
            holdStreamThread();
            return seen;
        });
        race(() -> h.onNext("司答复。"), how);
        assertNull(thrown.get());
        nothingAfterTheEnd("请贵");
        assertEquals(COMPLETE.equals(how) ? "请贵" : "请", editor.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {WATCHDOG, ERROR, STOP, COMPLETE})
    @DisplayName("那一段已经在管线里：先整段走完再收尾，收尾那条线程不等它")
    void aTokenAlreadyInsideGoesOutBeforeTheEnd(String how) throws Exception {
        h.onNext("请贵");
        h.setOnToken(text -> {
            holdStreamThread();
            snapshot.append(text);
        });
        race(() -> h.onNext("司答复，贵"), how);
        assertNull(thrown.get());
        nothingAfterTheEnd("请贵公司答复，贵");
        assertEquals(COMPLETE.equals(how) ? "请贵公司答复，贵" : "请贵公司答复，", editor.toString());
        if (WATCHDOG.equals(how)) assertEquals("en-US", languageAtEnd.get(), "收尾换到流线程上跑，仍是本轮的语言");
    }

    @ParameterizedTest
    @ValueSource(strings = {WATCHDOG, ERROR, STOP, COMPLETE})
    @DisplayName("思考增量同样不许在收尾之后再记一笔")
    void reasoningAtTheDoorIsDropped(String how) throws Exception {
        StringBuffer reasoning = new StringBuffer();
        h.setOnReasoning(reasoning::append);
        h.setCancellationCheck(() -> {
            boolean seen = stopped;
            holdStreamThread();
            return seen;
        });
        race(() -> h.onReasoning("迟到的思考"), how);
        assertEquals(1, ends.get());
        assertEquals("", reasoning.toString());
    }

    @Test
    @DisplayName("在途那一段抛了异常：排在后面的收尾照样执行，异常仍交回流线程")
    void aFailingTokenDoesNotSwallowTheEnd() throws Exception {
        h.setOnToken(text -> {
            holdStreamThread();
            throw new IllegalStateException("boom");
        });
        race(() -> h.onNext("正文。"), WATCHDOG);
        assertEquals("boom", thrown.get().getMessage());
        assertEquals(1, ends.get());
    }
}
