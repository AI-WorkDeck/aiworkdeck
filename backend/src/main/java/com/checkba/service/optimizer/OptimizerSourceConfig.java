// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.optimizer;

import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.feedback.FeedbackService;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 选优化者读哪儿：{@code optimizer.source=local}（默认，读本进程库）或 {@code remote}（读云端收件箱）。
 *
 * <p>remote 缺 base-url 或 token 时**直接拒绝启动**，不静默退回 local——
 * 退回的表现是「优化者天天跑、天天零条」，比起不起来更难发现。
 */
@Slf4j
@Configuration
public class OptimizerSourceConfig {

    @Bean
    public OptimizerFeedbackSource optimizerFeedbackSource(OptimizerProperties props,
                                                           UserFeedbackRepository repository,
                                                           FeedbackService feedbackService) {
        String mode = props.getSource() == null ? "local" : props.getSource().trim().toLowerCase();
        if (!"remote".equals(mode)) {
            return new LocalFeedbackSource(repository, feedbackService);
        }
        RemoteFeedbackSource primary = remote(props.getRemote(), "optimizer.remote");
        List<CompositeFeedbackSource.Inbox> inboxes = new ArrayList<>();
        inboxes.add(new CompositeFeedbackSource.Inbox(null, primary));
        // 其余收件箱（dev-board#1914：国际站反馈在新加坡）。两项都空 = 没配，跳过；只配一半拒绝启动。
        for (OptimizerProperties.Remote extra : props.getExtraRemotes()) {
            if (isBlank(extra.getBaseUrl()) && isBlank(extra.getToken())) continue;
            String name = extra.getName() == null ? "" : extra.getName().trim();
            if (!name.matches("[a-z][a-z0-9]{0,15}")) {
                throw new IllegalStateException("optimizer.extra-remotes 每项要有短名 name（小写字母开头，如 intl）");
            }
            inboxes.add(new CompositeFeedbackSource.Inbox(name, remote(extra, "optimizer.extra-remotes[" + name + "]")));
        }
        if (inboxes.size() == 1) return primary;
        CompositeFeedbackSource composite = new CompositeFeedbackSource(inboxes);
        log.info("[optimizer] 反馈来源 = {}", composite.describe());
        return composite;
    }

    private static RemoteFeedbackSource remote(OptimizerProperties.Remote r, String what) {
        String base = r.getBaseUrl();
        String token = r.getToken();
        if (isBlank(base) || isBlank(token)) {
            throw new IllegalStateException("optimizer.source=remote 但 " + what + " 缺 base-url 或 token");
        }
        if (!base.startsWith("https://") && !base.startsWith("http://127.0.0.1")
                && !base.startsWith("http://localhost")) {
            // 取件与回执上跑的是 token 与用户反馈原文，明文出公网不行
            throw new IllegalStateException(what + " 的 base-url 必须是 https（本机回环除外）");
        }
        log.info("[optimizer] 反馈来源 = 云端收件箱 {}", base);
        return new RemoteFeedbackSource(base, token, r.getConsoleUrl());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
