// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.tabular;

import com.checkba.repository.MessageCenterNoticeRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.messagecenter.MessageCenterService;
import com.checkba.service.messagecenter.MessageCenterSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Local delivery projection; never forwards local project IDs or notifications to the account server. */
@Service
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class TabularMessageCenterSource implements MessageCenterSource {
    private final MessageCenterNoticeRepository notices;
    private final MessageCenterService center;
    private final ProjectMemberService members;
    public TabularMessageCenterSource(MessageCenterNoticeRepository notices, MessageCenterService center, ProjectMemberService members) {
        this.notices = notices; this.center = center; this.members = members;
    }
    @Override public String id() { return "tabular-review"; }
    @Override public boolean localOnly() { return true; }
    @Override public Snapshot list(Long userId, int limit) {
        var rows = notices.findByRecipientIdAndSourceIdOrderByCreatedAtDesc(userId, "plugin-tabular-review", PageRequest.of(0, 1000));
        List<Entry> visible = new ArrayList<>();
        long unread = 0;
        for (var row : rows) {
            if (row.getProjectId() == null || !members.hasReadPermission(row.getProjectId(), userId) || members.isClient(row.getProjectId(), userId)) continue;
            if (row.getReadAt() == null) unread++;
            visible.add(new Entry(row.getId(), id(), row.getSourceName(), row.getKind(), row.getTitle(), row.getBody(),
                    row.getProjectId(), "local:" + row.getProjectId(), "", row.getCreatedAt(), row.getReadAt(), "none", target(userId, row.getId())));
        }
        return new Snapshot(visible.stream().limit(limit).toList(), unread, 0, List.of(), visible.size() > limit || rows.size() == 1000);
    }
    @Override public void markRead(Long userId, String id) {
        requireSource(userId, id); center.read(userId, "notice:" + id, false);
    }
    @Override public Map<String, Object> target(Long userId, String id) {
        requireSource(userId, id); return center.target(userId, "notice:" + id, false);
    }
    private void requireSource(Long userId, String id) {
        if (notices.findById(id).filter(n -> userId.equals(n.getRecipientId()) && "plugin-tabular-review".equals(n.getSourceId())).isEmpty())
            throw com.checkba.service.plugin.PluginBridgeException.denied(TabularText.get("denied"));
    }
}
