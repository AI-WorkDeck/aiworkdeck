// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.internal;

import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBackupService;
import com.checkba.service.mobile.MobileBillingFailureException;
import com.checkba.service.mobile.MobileBillingKind;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * C54 (D2, CEO 11-30): the official case server asks the account cloud, over loopback, whether an account consented to
 * file cloud backup and may write. A session-less, secret-only endpoint, gated like {@link InternalRefController}: not
 * serving / no secret / wrong or missing secret / not loopback all answer a bare 404, so a scanner learns nothing.
 */
class InternalObjectConsentControllerTest {
    static final String SECRET = "synthetic-test-secret";
    static final String BODY = "{\"externalAccountId\":\"acct-42\"}";

    AccountBindingRepository bindings = mock(AccountBindingRepository.class);
    MobileBackupService backups = mock(MobileBackupService.class);
    CloudStorageQuotaService quota = mock(CloudStorageQuotaService.class);

    MockMvc mvc(boolean serve, String secret) {
        return MockMvcBuilders.standaloneSetup(new InternalObjectConsentController(serve, secret, bindings, backups, quota)).build();
    }

    void bound(boolean enabled, boolean canWrite) {
        AccountBinding b = new AccountBinding();
        b.setUserId(9L); b.setExternalAccountId("acct-42");
        when(bindings.findByExternalAccountId("acct-42")).thenReturn(Optional.of(b));
        when(backups.consent(9L)).thenReturn(Map.of("enabled", enabled));
        when(quota.canWrite(9L)).thenReturn(canWrite);
    }

    @Test
    void consentedAndWritableAccountIsReported() throws Exception {
        bound(true, true);
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("X-Internal-Secret", SECRET).with(r -> { r.setRemoteAddr("127.0.0.1"); return r; }))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.known").value(true)).andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.canWrite").value(true));
    }

    @Test
    void noConsentOrUnknownAccountIsNotAllowed() throws Exception {
        bound(false, true);
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("X-Internal-Secret", SECRET).with(r -> { r.setRemoteAddr("127.0.0.1"); return r; }))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        when(bindings.findByExternalAccountId("acct-42")).thenReturn(Optional.empty());
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("X-Internal-Secret", SECRET).with(r -> { r.setRemoteAddr("127.0.0.1"); return r; }))
                .andExpect(status().isOk()).andExpect(jsonPath("$.known").value(false))
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.canWrite").value(false));
    }

    @Test
    void billingServiceUnavailableIsSaidSoNotNo() throws Exception {
        bound(true, true);
        when(quota.canWrite(9L)).thenThrow(new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE, "down"));
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                        .header("X-Internal-Secret", SECRET).with(r -> { r.setRemoteAddr("127.0.0.1"); return r; }))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(2));
    }

    /** (f) every gate answers a bare 404, the face nginx's ^~ /api/internal/ shows. */
    @Test
    void wrongOrMissingSecretNotServingOrRemoteAreRefused() throws Exception {
        bound(true, true);
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                .header("X-Internal-Secret", "wrong").with(r -> { r.setRemoteAddr("127.0.0.1"); return r; })).andExpect(status().isNotFound());
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                .with(r -> { r.setRemoteAddr("127.0.0.1"); return r; })).andExpect(status().isNotFound());
        mvc(true, "").perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                .header("X-Internal-Secret", "").with(r -> { r.setRemoteAddr("127.0.0.1"); return r; })).andExpect(status().isNotFound());
        mvc(false, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                .header("X-Internal-Secret", SECRET).with(r -> { r.setRemoteAddr("127.0.0.1"); return r; })).andExpect(status().isNotFound());
        mvc(true, SECRET).perform(post("/api/internal/object-consent").contentType(MediaType.APPLICATION_JSON).content(BODY)
                .header("X-Internal-Secret", SECRET).with(r -> { r.setRemoteAddr("10.0.0.5"); return r; })).andExpect(status().isNotFound());
        verifyNoInteractions(backups, quota);
    }
}
