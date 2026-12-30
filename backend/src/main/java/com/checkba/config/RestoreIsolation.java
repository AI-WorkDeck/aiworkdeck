// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A server started on a restored copy of its database (dev-board#2715): with {@code account.restore.isolated=true} it turns
 * every request away and no scheduled work starts, until {@code AccountRestoreReplay} has carried out again what the copy
 * does not know about. This does not stop code that runs once at startup from reaching the network; the machine's
 * firewall has to (deploy/backup/README.md).
 */
@Configuration
public class RestoreIsolation {
    public static final String PROPERTY = "account.restore.isolated";

    @Configuration
    @ConditionalOnProperty(name = PROPERTY, havingValue = "false", matchIfMissing = true)
    @EnableScheduling
    static class Open {}

    @Configuration
    @ConditionalOnProperty(name = PROPERTY, havingValue = "true")
    static class Isolated {
        /** Spring Boot only makes one where scheduling is on, and some services ask for it by type. */
        @Bean
        ThreadPoolTaskScheduler taskScheduler() { return new ThreadPoolTaskScheduler(); }

        @Bean
        FilterRegistrationBean<Filter> turnEveryoneAway() {
            var filter = new FilterRegistrationBean<Filter>((request, response, chain) -> {
                ((HttpServletResponse) response).setHeader("Retry-After", "300");
                ((HttpServletResponse) response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            });
            filter.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return filter;
        }
    }
}
