// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.config.GlobalExceptionHandler;
import com.checkba.controller.AuthController;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.ai.skill.BuiltinWorkflowVersionService;
import com.checkba.service.ai.skill.SkillAuthoringService;
import com.checkba.service.ai.skill.SkillMarkdownPackageService;
import com.checkba.service.ai.skill.SkillMarketService;
import com.checkba.service.ai.skill.SkillRegistry;
import com.checkba.service.pack.NativePackService;
import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** docs/SKILL_SPEC.md: every route under /api/skills needs a sign-in; none answers somebody who is not signed in. */
class SkillControllerSignInTest {

    private final SkillRegistry registry = mock(SkillRegistry.class);
    private final SkillMarketService market = mock(SkillMarketService.class);

    private MockMvc mvc() {
        SkillController controller = new SkillController(registry, market, mock(UserRepository.class),
                mock(AdminAccessService.class), mock(TelemetryService.class), mock(NativePackService.class));
        controller.setBuiltinWorkflowVersionService(mock(BuiltinWorkflowVersionService.class));
        controller.setSkillAuthoringService(mock(SkillAuthoringService.class));
        controller.setSkillMarkdownPackageService(mock(SkillMarkdownPackageService.class));
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static Map<String, String> routes() {
        Map<String, String> routes = new TreeMap<>();
        for (Method method : SkillController.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(GetMapping.class)) routes.put(method.getAnnotation(GetMapping.class).value()[0], "GET");
            if (method.isAnnotationPresent(PostMapping.class)) routes.put(method.getAnnotation(PostMapping.class).value()[0], "POST");
        }
        return routes;
    }

    @Test
    void noRouteAnswersWithoutASignIn() throws Exception {
        assertTrue(routes().size() >= 15, routes().toString());
        MockMvc mvc = mvc();
        for (var route : routes().entrySet()) {
            String path = "/api/skills" + route.getKey();
            MockHttpServletRequestBuilder request = route.getValue().equals("GET") ? get(path).param("id", "x").param("skillId", "x")
                    : route.getKey().endsWith("/zip") ? multipart(path).file(new MockMultipartFile("file", "a.zip", "application/zip", new byte[]{1}))
                    : post(path.replaceAll("\\{\\w+}", "x")).contentType("application/json").content("{}");
            MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
            assertTrue(response.getStatus() == 403 || response.getContentAsString().contains("\"code\":4010"),
                    route + " answered " + response.getStatus() + " " + response.getContentAsString());
        }
        verifyNoInteractions(registry, market);
    }

    @Test
    void theListIsThereForSomebodySignedIn() throws Exception {
        when(registry.getSkills()).thenReturn(List.of());
        try (MockedStatic<AuthController> session = mockStatic(AuthController.class)) {
            session.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(7L);
            assertEquals("[]", list("/api/skills/list"));
            assertEquals("[]", list("/api/plugins/list"));
        }
    }

    /** The desktop sends no session; the person at the computer is known to the backend. */
    @Test
    void theDesktopNeedsNoSignIn() throws Exception {
        var desktop = mock(com.checkba.service.LocalIdentityService.class);
        when(desktop.isLocalMode()).thenReturn(true);
        when(desktop.localUserId()).thenReturn(1L);
        AuthController.registerLocalIdentityService(desktop);
        try {
            assertEquals("[]", list("/api/skills/list"));
            assertEquals("[]", list("/api/plugins/list"));
        } finally {
            AuthController.registerLocalIdentityService(null);
        }
    }

    @Test
    void thePluginListNeedsASignInToo() throws Exception {
        String answer = list("/api/plugins/list");
        assertTrue(answer.contains("\"code\":4010"), answer);
    }

    private String list(String path) throws Exception {
        MockMvc mvc = path.startsWith("/api/plugins") ? plugins() : mvc();
        return mvc.perform(get(path)).andReturn().getResponse().getContentAsString();
    }

    private static MockMvc plugins() throws Exception {
        var constructor = PluginController.class.getDeclaredConstructors()[0];
        Object[] beans = java.util.Arrays.stream(constructor.getParameterTypes()).map(type -> (Object) mock(type)).toArray();
        return MockMvcBuilders.standaloneSetup(constructor.newInstance(beans)).setControllerAdvice(new GlobalExceptionHandler()).build();
    }
}
