// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * 用户此刻的时间（dev-board#2588）。只有两档，都不来自请求——客户端不发送时区，服务器也不收：
 * <ol>
 *   <li>桌面本机模式：电脑的系统时区，只在本机用，不外传（{@link #zoneMayLeaveThisComputer}）；</li>
 *   <li>服务器：按站点，大陆站 Asia/Shanghai、国际站 UTC。绝不用服务器自己的时区。</li>
 * </ol>
 */
@Component
public class UserClock {

    private final boolean localMode;
    private final ZoneId siteZone;
    private final Clock clock;

    @Autowired
    public UserClock(@Value("${security.local-mode:false}") boolean localMode,
                     @Value("${ai.account.resolved-site:cn}") String site) {
        this(localMode, site, Clock.systemUTC());
    }

    public UserClock(boolean localMode, String site, Clock clock) {
        this.localMode = localMode;
        this.siteZone = siteZone(site);
        this.clock = clock;
    }

    /** 站点规则：手机个人助理与对话共用这一处。 */
    public static ZoneId siteZone(String site) {
        return "intl".equals(site) ? ZoneOffset.UTC : ZoneId.of("Asia/Shanghai");
    }

    public ZoneId zone() {
        return localMode ? ZoneId.systemDefault() : siteZone;
    }

    /** 提示词会发到模型通道（平台通道就是我们的云端）：站点时区可以写进去，电脑的时区名与偏移不可以。 */
    public boolean zoneMayLeaveThisComputer() {
        return !localMode;
    }

    public ZonedDateTime now() {
        return ZonedDateTime.now(clock.withZone(zone()));
    }
}
