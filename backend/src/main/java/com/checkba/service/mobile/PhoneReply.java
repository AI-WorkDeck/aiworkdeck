// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import org.springframework.web.context.request.async.DeferredResult;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/** 等桌面回应的手机请求（dev-board#2588）：有了结果再写回，期间不占 Tomcat 线程；失败照旧交给全局处理器。 */
public final class PhoneReply {

    /** 只是兜底：中转自己在 {@link MobileAssignmentRelayStore#TTL_MS} 就会给出结果；不设的话容器也在 30 秒掐断，两边抢跑。 */
    private static final long CONTAINER_TIMEOUT_MS = MobileAssignmentRelayStore.TTL_MS + 15_000;

    private PhoneReply() {
    }

    public static DeferredResult<Map<String, Object>> of(CompletableFuture<Map<String, Object>> answer,
                                                         Function<Object, Map<String, Object>> envelope) {
        DeferredResult<Map<String, Object>> out = new DeferredResult<>(CONTAINER_TIMEOUT_MS);
        answer.whenComplete((data, error) -> {
            if (error == null) out.setResult(envelope.apply(data));
            else out.setErrorResult(error instanceof CompletionException && error.getCause() != null ? error.getCause() : error);
        });
        return out;
    }
}
