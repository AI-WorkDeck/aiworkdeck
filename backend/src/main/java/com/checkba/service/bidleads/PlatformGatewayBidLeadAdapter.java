// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.LangText;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Phase 2 Platform Gateway adapter slot for bid/tender leads (billed via official website gateway at cost x 1.2).
 *
 * <p>Cleanly gated OFF by default ({@code bid-leads.platform-gateway.enabled=false}) until commercial API
 * procurement and pricing are approved and configured on the official website gateway.
 * Never embeds hardcoded prices and never runs when the user has a BYO-MCP override.
 */
@Component
public class PlatformGatewayBidLeadAdapter implements BidLeadAdapter {

    private final boolean enabled;
    private final ExternalProviderResolver externalProviderResolver;

    @Autowired
    public PlatformGatewayBidLeadAdapter(
            @Value("${bid-leads.platform-gateway.enabled:false}") boolean enabled,
            @Autowired(required = false) ExternalProviderResolver externalProviderResolver) {
        this.enabled = enabled;
        this.externalProviderResolver = externalProviderResolver;
    }

    public boolean isFeatureEnabled() {
        return enabled;
    }

    @Override
    public String mode() {
        return "platform-gateway";
    }

    @Override
    public String providerId() {
        return "platform-gateway:qichacha";
    }

    @Override
    public boolean isAvailable(Long userId) {
        if (!enabled || userId == null || externalProviderResolver == null) {
            return false;
        }
        return externalProviderResolver.resolve(ExternalServiceProvider.QICHACHA) == ExternalServiceProvider.PLATFORM;
    }

    @Override
    public BidLeadSearchResult search(Long userId, BidLeadSearchQuery query) {
        throw disabledError();
    }

    @Override
    public LeadRecord detail(Long userId, String leadId) {
        throw disabledError();
    }

    private IllegalStateException disabledError() {
        if (!enabled) {
            return new IllegalStateException(LangText.of(
                    "平台标讯代采通道暂未开放，请先在设置 → MCP 连接中配置您自己的「企查查标讯」MCP。",
                    "Platform bid-lead gateway is not enabled yet. Configure your own 'Qichacha Tender' MCP in Settings -> MCP Connections."));
        }
        return new IllegalStateException(LangText.of(
                "平台标讯代采通道尚未完成对接。",
                "Platform bid-lead gateway integration is not active in this build."));
    }
}
