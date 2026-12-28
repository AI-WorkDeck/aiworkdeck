// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import com.checkba.brand.BrandConfig;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.util.StreamUtils;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.TransformedResource;

import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.JavaScriptUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.UnaryOperator;

/** The two pages the backend serves itself name the product with [[brand]]; it is filled in here. */
@Configuration
public class BrandPagesConfig implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        for (String page : new String[]{"tabular-share", "feedback-console"}) {
            registry.addResourceHandler("/" + page + "/**")
                    .addResourceLocations("classpath:/static/" + page + "/")
                    .resourceChain(true)
                    .addTransformer((request, resource, chain) -> withNames(chain.transform(request, resource)));
        }
    }

    private static Resource withNames(Resource resource) throws IOException {
        String name = String.valueOf(resource.getFilename());
        if (!name.endsWith(".html") && !name.endsWith(".js")) return resource;
        String text = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
        UnaryOperator<String> escape = name.endsWith(".js") ? JavaScriptUtils::javaScriptEscape
                : value -> HtmlUtils.htmlEscape(value, "UTF-8");
        return new TransformedResource(resource, BrandConfig.get().resolve(text, "en-US", escape).getBytes(StandardCharsets.UTF_8));
    }
}
