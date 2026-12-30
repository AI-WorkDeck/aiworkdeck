// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.service.LicenseService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformUsageAccountant;
import com.checkba.service.entitlement.EntitlementService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 切站编排（双主站设计 §2.4）。
 *
 * <p>切站 = 换了一个**完全不同的商业实体**。本地一切从旧站拿来的东西都必须当场作废，
 * 否则用户会带着一堆在新站上必然 401 的凭据进产品，而每一处报错都指向错误的方向。
 *
 * <table>
 *   <caption>清理表</caption>
 *   <tr><th>状态</th><th>处置</th><th>理由</th></tr>
 *   <tr><td>account.json</td><td>删</td><td>Key 属于旧站</td></tr>
 *   <tr><td>entitlements.json</td><td>删</td><td>权益是旧站发的</td></tr>
 *   <tr><td>platform-ai-key.json</td><td>删</td><td>runtime key 由旧站 provision，额度记在旧站账上</td></tr>
 *   <tr><td>license.json（mode=account）</td><td>删</td><td>授权票据是旧站 verify-key 发的</td></tr>
 *   <tr><td>license.json（mode=trial）</td><td><b>留</b></td><td>试用码离线验签、站点无关；抹掉等于把人踢回未解锁</td></tr>
 *   <tr><td>远程访问的开关与允许过的设备</td><td>删</td><td>允许的是旧站账户的设备</td></tr>
 *   <tr><td>storage-location</td><td>留</td><td>与站点无关</td></tr>
 *   <tr><td>项目数据库</td><td>留</td><td>与站点无关</td></tr>
 * </table>
 *
 * <p>本类只**调用** {@code service/ai/} 下的三个既有出口（清平台密钥缓存、重置对账基线、
 * 供应商降级），不修改它们 —— 与 {@code AccountController.disconnect} 的做法逐字一致。
 */
@Service
@Slf4j
public class SiteSwitchService {

    private final SiteProfileService siteProfileService;
    private final LicenseService licenseService;
    private final AccountService accountService;
    private final EntitlementService entitlementService;
    private final PlatformAiChannel platformAiChannel;
    private final PlatformUsageAccountant platformUsageAccountant;
    private final ChatModelFactory chatModelFactory;

    /** 远程访问（只在桌面版存在，dev-board#1918）；非 final：不进构造器，单测可不设。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.mobile.RemoteDeviceService remoteDevices;

    public SiteSwitchService(SiteProfileService siteProfileService,
                             LicenseService licenseService,
                             AccountService accountService,
                             EntitlementService entitlementService,
                             PlatformAiChannel platformAiChannel,
                             PlatformUsageAccountant platformUsageAccountant,
                             ChatModelFactory chatModelFactory) {
        this.siteProfileService = siteProfileService;
        this.licenseService = licenseService;
        this.accountService = accountService;
        this.entitlementService = entitlementService;
        this.platformAiChannel = platformAiChannel;
        this.platformUsageAccountant = platformUsageAccountant;
        this.chatModelFactory = chatModelFactory;
    }

    /**
     * 0.91.0–0.92.0 留下的安装（dev-board#1899）：已登录、Key 属于当前站点，却没有 site.json。
     * 登录本身就是用户在这个站点上做的选择，启动时补记一次，不改任何人的站点。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recordSignedInSite() {
        try {
            if (accountService.isConnected() && accountService.keyBelongsToCurrentSite()) {
                siteProfileService.recordCurrentIfUnchosen("account");
            }
        } catch (Exception e) {
            log.warn("启动时补记站点选择失败: {}", e.getMessage());
        }
    }

    /**
     * 切到目标站点。目标 == 当前时**幂等**：什么都不清；还没选过站时把这次确认记下来（dev-board#1899）。
     *
     * @throws IllegalArgumentException 站点被钉住 / id 未知或未启用
     */
    public synchronized Map<String, Object> switchTo(String siteId) {
        String from = siteProfileService.currentSite();
        Map<String, Object> result = new LinkedHashMap<>();
        if (from.equals(siteId)) {
            siteProfileService.recordCurrentIfUnchosen("user");
            result.put("site", from);
            result.put("changed", false);
            result.put("restartRecommended", false);
            return result;
        }

        // 先落盘再清理：写盘失败就整个动作放弃，不该留下「凭据清了但站点没换」的中间态
        boolean licenseCleared;
        boolean accountCleared;
        // 换站点会断开账户：原站点那把 Key 不再有人用，切完后打回原站点吊销（dev-board#2159）
        AccountService.ConnectionSnapshot previous = accountService.connectionSnapshot();
        synchronized (accountService) {
            synchronized (licenseService) {
                siteProfileService.persistSelection(siteId);
                licenseCleared = licenseService.deactivateAccountMode();
            }
            accountCleared = accountService.isConnected();
            accountService.disconnect();
        }
        if (accountCleared) accountService.revokeOnSite(previous);
        // 换站点也是退出登录；要在账户锁外面调（远程访问先拿自己的锁再查账户）
        if (remoteDevices != null) remoteDevices.signedOut();
        entitlementService.clearAccountCache();
        platformAiChannel.clearCache();
        platformUsageAccountant.resetBaseline();
        // 单机版（local-mode）不降级（登录后置，dev-board#1046）：「平台通道选中 + 未连接账户」
        // 是全新安装的常态（DataInitializer 就这么初始化），下一条 AI 消息由 4011 → 登录弹层承接；
        // 降到 OLLAMA 反而让官方版（界面没有 BYOK 入口）的消息静默发给一个多半没装的本地模型。
        // 团队服务器保持原行为：平台通道此刻取不到 key，不降级会「显示选中、每条消息都报未连接账户」
        String fallback = licenseService.isLocalMode() ? null : chatModelFactory.demotePlatformProvider();

        log.info("站点切换 {} -> {}（授权清除={}，账户断开={}）", from, siteId, licenseCleared, accountCleared);

        result.put("site", siteId);
        result.put("changed", true);
        result.put("licenseCleared", licenseCleared);
        result.put("accountCleared", accountCleared);
        if (fallback != null) {
            result.put("aiProviderFallback", fallback);
        }
        // 各项地址已即时切到新站（SiteProfileService#persistSelection）；这个字段保留给既有客户端。
        result.put("restartRecommended", true);
        return result;
    }
}
