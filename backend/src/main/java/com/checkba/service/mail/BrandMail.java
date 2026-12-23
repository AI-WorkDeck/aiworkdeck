// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mail;

import com.checkba.brand.BrandConfig;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.web.util.HtmlUtils;

import java.util.Map;

/**
 * An email the brand designed itself: templates/email/&lt;name&gt;.&lt;lang&gt;.html in the brand folder (brand/templates.md).
 * The page title is the subject; without one the built-in subject is used.
 */
record BrandMail(String subject, String text, String html) {

    /** siteId: the site this server works for, its addresses go into the mail. null when the brand brings no such template; the caller then sends the built-in text. */
    static BrandMail of(String name, String locale, String siteId, Map<String, String> variables) {
        BrandConfig brand = BrandConfig.get();
        String dir = brand.text("messaging.mail.templatesDir");
        String base = (dir == null ? "templates/email" : dir) + "/" + name + ".";
        String fallback = locale.startsWith("zh") ? "zh-CN" : "en-US";
        String html = brand.file(base + locale + ".html");
        if (html == null) html = brand.file(base + fallback + ".html");
        if (html == null) return null;
        html = brand.resolve(html, locale, siteId, value -> HtmlUtils.htmlEscape(value, "UTF-8"));
        for (Map.Entry<String, String> variable : variables.entrySet()) {
            html = html.replace("{" + variable.getKey() + "}", HtmlUtils.htmlEscape(variable.getValue()));
        }
        Document page = Jsoup.parse(html);
        return new BrandMail(page.title(), page.body().wholeText().strip().replaceAll("[ \\t]*\\n\\s*", "\n"), html);
    }
}
