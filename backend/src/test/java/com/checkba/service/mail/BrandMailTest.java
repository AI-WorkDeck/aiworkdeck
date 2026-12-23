// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mail;

import com.checkba.brand.BrandConfig;
import com.checkba.brand.BrandTestSupport;
import com.checkba.storage.NewDocumentTemplates;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BrandMailTest {

    private static final Map<String, String> CODE = Map.of("code", "12<34", "minutes", "5");

    @Test
    void theDefaultBrandKeepsTheBuiltInText() {
        assertNull(BrandMail.of("sign-in-code", "zh-CN", "cn", CODE));
        assertNull(BrandMail.of("email-binding-code", "en-US", "cn", CODE));
    }

    @Test
    void aTemplateOfTheBrandIsFilledIn() throws Exception {
        BrandTestSupport.with("acme", () -> {
            BrandMail mail = BrandMail.of("sign-in-code", "en-US", "cn", CODE);
            assertTrue(mail.html().contains("<p>Acme Desk</p>"), mail.html());
            assertTrue(mail.html().contains("<b>12&lt;34</b>"), "variables are escaped");
            assertEquals("Acme Desk\nYour code is 12<34. It expires in 5 minutes.", mail.text());
            assertEquals("12<34 is your Acme Desk code", mail.subject());
            assertNotNull(BrandMail.of("sign-in-code", "fr-FR", "cn", CODE), "English for languages without their own file");
            assertNull(BrandMail.of("sign-in-code", "zh-CN", "cn", CODE), "no Chinese file: the built-in Chinese text");
        });
    }

    /** A server of the international site names the addresses of that site, and a name with & stays readable. */
    @Test
    void aMailNamesTheAddressesOfItsSite() throws Exception {
        BrandTestSupport.withChange("acme", brand -> ((com.fasterxml.jackson.databind.node.ObjectNode) brand.path("name"))
                .put("full", "O'Neil & Sons").putObject("locales"), copy -> java.nio.file.Files.writeString(
                copy.resolve("templates/email/sign-in-code.en-US.html"),
                "<title>[[brand]]</title><p>[[brand]] [[support.email]] [[web.host]]</p>"), () -> {
            BrandMail intl = BrandMail.of("sign-in-code", "en-US", "intl", CODE);
            assertEquals("O'Neil & Sons help@acmedesk.test www.acmedesk.test", intl.text());
            assertEquals("O'Neil & Sons", intl.subject());
            assertTrue(intl.html().contains("O&#39;Neil &amp; Sons"), intl.html());
            assertTrue(BrandMail.of("sign-in-code", "en-US", "cn", CODE).text().contains("help@acmedesk.example"));
        });
    }

    @Test
    void theTaglineFollowsTheLanguage() throws Exception {
        assertEquals("律师的 IDE", BrandConfig.get().resolve("[[brand.tagline]]", "zh-CN"));
        assertEquals("律師的 IDE", BrandConfig.get().resolve("[[brand.tagline]]", "zh-TW"));
        assertEquals("The IDE for lawyers.", BrandConfig.get().resolve("[[brand.tagline]]", "de-DE"));
    }

    /** acme brings no documents, so it gets the neutral ones; our own copies equal those. */
    @Test
    void blankDocumentsComeFromTheBrandOrAreNeutral() throws Exception {
        for (String file : new String[]{"blank-a4.docx", "blank-letter-zh.docx", "blank-a4.xlsx", "blank-16x9.pptx"}) {
            byte[] ours = NewDocumentTemplates.open("/new-document/" + file).readAllBytes();
            BrandTestSupport.with("acme", () -> assertArrayEquals(ours, NewDocumentTemplates.open("/new-document/" + file).readAllBytes(), file));
        }
    }
}
