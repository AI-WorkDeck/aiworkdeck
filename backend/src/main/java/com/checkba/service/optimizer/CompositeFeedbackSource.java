// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.optimizer;

import com.checkba.model.entity.FeedbackAttachment;
import com.checkba.model.entity.UserFeedback;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 同时读多个云端收件箱（dev-board#1914：国内站 addin.aiworkdeck.com 与国际站 addin.workdeck.ai，各带自己的 token）。
 *
 * <p>每条反馈记住自己来自哪个收件箱，回执、附件与控制台链接都回到那一个；非主收件箱的反馈打上
 * {@link UserFeedback#getInbox() inbox} 标记，通知与分支名经 {@link FeedbackRef} 区分两边相同的 id。
 * 一批的条数按收件箱均分（余数给主收件箱），一边积压不会饿死另一边；一边取件失败只记日志、照常处理另一边，
 * 全部失败才抛出（与单收件箱一致：「天天零条」比报错更难发现）。
 */
@Slf4j
public class CompositeFeedbackSource implements OptimizerFeedbackSource {

    /** @param name 非主收件箱的短名；主收件箱为 null */
    public record Inbox(String name, OptimizerFeedbackSource source) {}

    private final List<Inbox> inboxes;
    /** 本轮取回的每条反馈属于哪个收件箱（按对象身份，两边 id 会重复）。 */
    private final Map<UserFeedback, OptimizerFeedbackSource> owners = Collections.synchronizedMap(new IdentityHashMap<>());

    public CompositeFeedbackSource(List<Inbox> inboxes) {
        if (inboxes == null || inboxes.isEmpty()) throw new IllegalArgumentException("no inbox");
        this.inboxes = List.copyOf(inboxes);
    }

    @Override
    public List<UserFeedback> pending(int limit, int maxAttempts) {
        owners.clear();
        List<UserFeedback> out = new ArrayList<>();
        RuntimeException firstFailure = null;
        int failures = 0;
        int n = inboxes.size();
        for (int i = 0; i < n; i++) {
            Inbox inbox = inboxes.get(i);
            int share = Math.max(1, limit / n + (i == 0 ? limit % n : 0));
            try {
                for (UserFeedback fb : inbox.source().pending(share, maxAttempts)) {
                    fb.setInbox(inbox.name());
                    owners.put(fb, inbox.source());
                    out.add(fb);
                }
            } catch (RuntimeException e) {
                failures++;
                if (firstFailure == null) firstFailure = e;
                log.warn("[optimizer] 收件箱 {} 取件失败，本轮先处理其余收件箱：{}", inbox.source().describe(), e.getMessage());
            }
        }
        if (failures == n) throw firstFailure;
        return out;
    }

    private OptimizerFeedbackSource ownerOf(UserFeedback fb) {
        OptimizerFeedbackSource owner = owners.get(fb);
        if (owner == null) throw new IllegalStateException("反馈 " + FeedbackRef.label(fb) + " 不是本轮从收件箱取回的");
        return owner;
    }

    @Override
    public List<FeedbackAttachment> attachmentsOf(UserFeedback fb) {
        return ownerOf(fb).attachmentsOf(fb);
    }

    @Override
    public void save(UserFeedback fb) {
        ownerOf(fb).save(fb);
    }

    @Override
    public String attachmentRef(UserFeedback fb, FeedbackAttachment a) {
        return ownerOf(fb).attachmentRef(fb, a);
    }

    @Override
    public String consoleRef(UserFeedback fb) {
        return ownerOf(fb).consoleRef(fb);
    }

    @Override
    public String inboxOf(UserFeedback fb) {
        return ownerOf(fb).describe();
    }

    @Override
    public String describe() {
        return inboxes.stream().map(i -> i.source().describe()).collect(Collectors.joining(" + "));
    }
}
