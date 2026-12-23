// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.SystemSetting;
import com.checkba.model.entity.User;
import com.checkba.repository.SystemSettingRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.CrossBorderConsentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * A new server on which nobody chose a provider (dev-board#2654): the settings page shows "still using a legacy provider
 * setting" for every provider other than AWD_CLOUD, so the built-in default must not be reported as a choice, and saving
 * the page must not turn it into one.
 */
class AdminConfigUnsetProviderTest {

    private final List<SystemSetting> rows = new ArrayList<>();
    private final AiModelProperties properties = new AiModelProperties();
    private AdminConfigController controller;
    private MockedStatic<AuthController> session;

    @BeforeEach
    void emptyDatabase() {
        SystemSettingRepository repository = mock(SystemSettingRepository.class);
        when(repository.findAll()).thenAnswer(inv -> List.copyOf(rows));
        when(repository.findByKey(anyString())).thenAnswer(inv ->
                rows.stream().filter(row -> row.getKey().equals(inv.getArgument(0))).findFirst());
        when(repository.save(any())).thenAnswer(inv -> {
            SystemSetting row = inv.getArgument(0);
            if (!rows.contains(row)) rows.add(row);
            return row;
        });
        when(repository.saveAll(any())).thenAnswer(inv -> {
            Iterable<SystemSetting> all = inv.getArgument(0);
            all.forEach(row -> { if (!rows.contains(row)) rows.add(row); });
            return List.of();
        });
        UserRepository users = mock(UserRepository.class);
        when(users.findById(1L)).thenReturn(Optional.of(new User()));
        AdminAccessService admins = mock(AdminAccessService.class);
        when(admins.isAdmin(any())).thenReturn(true);
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);   // application.yml, no profile
        controller = new AdminConfigController(new SystemSettingService(repository), users, properties, admins,
                new ObjectMapper(), mock(ChatModelFactory.class), mock(CrossBorderConsentService.class));
        session = mockStatic(AuthController.class);
        session.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(1L);
    }

    @AfterEach
    void close() {
        session.close();
    }

    private AdminConfigController.AiConfig shown() {
        return ((AdminConfigController.AdminConfigResponse) controller.getAdminConfig("s").getBody()).getAi();
    }

    private String stored() {
        return rows.stream().filter(row -> row.getKey().equals("ai.activeProvider"))
                .map(SystemSetting::getValue).findFirst().orElse(null);
    }

    @Test
    @DisplayName("empty database: no provider is reported, and saving the page as shown stores none")
    void builtInDefaultIsNotAChoice() {
        assertEquals("", shown().getActiveProvider());

        var request = new AdminConfigController.AdminConfigUpdateRequest();
        request.setAi(shown());
        assertEquals(HttpStatus.OK, controller.updateAdminConfig("s", request).getStatusCode());
        assertEquals(null, stored());
        assertEquals("", shown().getActiveProvider());
    }

    @Test
    @DisplayName("a server set to the platform channel reports it without a stored value")
    void platformChannelStaysReported() {
        properties.setProvider(AiModelProperties.Provider.AWD_CLOUD);
        assertEquals("AWD_CLOUD", shown().getActiveProvider());
    }

    @Test
    @DisplayName("a stored own key or local model is still reported, so the notice stays for those who chose it")
    void storedChoiceIsReported() {
        for (String provider : List.of("OPENROUTER", "OLLAMA")) {
            rows.clear();
            SystemSetting row = new SystemSetting();
            row.setKey("ai.activeProvider");
            row.setValue(provider);
            rows.add(row);
            assertEquals(provider, shown().getActiveProvider());
        }
    }
}
