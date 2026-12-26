// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.own.OwnAiException;
import com.checkba.service.ai.own.OwnAiException.Reason;
import com.checkba.service.ai.own.OwnAiProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OwnAiErrorClassifierTest {

    @Test
    void classifyMapsEveryOwnAiReasonDirectlyAndSupportsWrappedCauses() {
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.DEEPSEEK, Reason.NO_BALANCE)));
        assertEquals(LlmErrorClassifier.Kind.RATE_LIMITED,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.OPENAI, Reason.RATE_LIMITED)));
        assertEquals(LlmErrorClassifier.Kind.TRANSIENT,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.CLAUDE, Reason.BUSY)));
        assertEquals(LlmErrorClassifier.Kind.NETWORK_UNREACHABLE,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.CUSTOM, Reason.UNREACHABLE)));
        assertEquals(LlmErrorClassifier.Kind.CONTEXT_OVERFLOW,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.CLAUDE, Reason.CONTEXT)));
        assertEquals(LlmErrorClassifier.Kind.REGION_BLOCKED,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.OPENAI, Reason.REGION)));
        assertEquals(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE,
                LlmErrorClassifier.classify(new OwnAiException(OwnAiProvider.OPENROUTER, Reason.MODEL_UNAVAILABLE)));

        for (Reason fatal : new Reason[]{Reason.NO_KEY, Reason.NOT_READY, Reason.INVALID_KEY,
                Reason.NO_ACCESS, Reason.REFUSED, Reason.OTHER}) {
            OwnAiException ex = new OwnAiException(OwnAiProvider.DEEPSEEK, fatal);
            assertEquals(LlmErrorClassifier.Kind.FATAL, LlmErrorClassifier.classify(ex), fatal.code());
            assertEquals(LlmErrorClassifier.Kind.FATAL, LlmErrorClassifier.classify(new RuntimeException("wrapper", ex)));
        }
    }

    @Test
    void taggedErrorMessageNeverStacksOfficialMarkersOntoOwnAiException() {
        for (Reason reason : Reason.values()) {
            OwnAiException ex = new OwnAiException(OwnAiProvider.DEEPSEEK, reason);
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(ex);
            String tagged = LlmErrorClassifier.taggedErrorMessage(kind, ex);
            assertEquals(ex.taggedMessage(), tagged);
            assertTrue(tagged.startsWith("AI_OWN_ACCOUNT:deepseek:" + reason.code() + ": "));
            assertFalse(tagged.contains(LlmErrorClassifier.QUOTA_EXHAUSTED_MARKER), reason.code());
            assertFalse(tagged.contains(LlmErrorClassifier.REGION_BLOCKED_MARKER), reason.code());
            assertFalse(tagged.contains(LlmErrorClassifier.CONTEXT_OVERFLOW_MARKER), reason.code());
            assertFalse(tagged.contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER), reason.code());
            assertFalse(tagged.contains(LlmErrorClassifier.DATA_POLICY_UNAVAILABLE_MARKER), reason.code());

            // Also verify string overload does not double-tag
            assertEquals(tagged, LlmErrorClassifier.taggedErrorMessage(kind, tagged));
            // Wrapped OwnAiException also stays single-tagged
            assertEquals(tagged, LlmErrorClassifier.taggedErrorMessage(kind, new RuntimeException("outer", ex)));
        }
    }

    @Test
    void aiFailureNoticesMapsEveryOwnAiReasonToValidExistingNoticeKey() {
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.DEEPSEEK, Reason.NO_KEY)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.DEEPSEEK, Reason.INVALID_KEY)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.CLAUDE, Reason.NO_ACCESS)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.OPENAI, Reason.REGION)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.DEEPSEEK, Reason.NO_BALANCE)));
        assertEquals("rateLimited", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.OPENAI, Reason.RATE_LIMITED)));
        assertEquals("serverError", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.CLAUDE, Reason.BUSY)));
        assertEquals("networkUnreachable", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.CUSTOM, Reason.UNREACHABLE)));
        assertEquals("contextOverflow", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.CLAUDE, Reason.CONTEXT)));
        assertEquals("modelUnavailable", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.OPENROUTER, Reason.MODEL_UNAVAILABLE)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.CLAUDE, Reason.REFUSED)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.DEEPSEEK, Reason.NOT_READY)));
        assertEquals("unknown", AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.DEEPSEEK, Reason.OTHER)));

        for (Reason reason : Reason.values()) {
            String key = AiFailureNotices.keyFor(null, new OwnAiException(OwnAiProvider.DEEPSEEK, reason));
            assertNotNull(AiFailureNotices.text(key), "Notice text must exist for key: " + key);
            assertFalse(AiFailureNotices.isQuotaKey(key), "own balance is not the official balance: " + reason);
            for (String text : AiFailureNotices.everyForm(key)) {
                assertFalse(text.contains("AI WorkDeck"), reason + " must not point to the official AI: " + text);
            }
        }
    }
}
