// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.*;
import com.checkba.service.ai.*;
import com.checkba.service.ai.tools.*;
import com.checkba.service.ai.tools.ToolAccessTable.Check;
import com.checkba.service.ai.tools.ToolAccessTable.Need;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Method;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Every built-in tool, found by walking the real tool classes, against {@link ToolAccessTable}. A tool that is added without a
 * line in the table fails here. The refusals run through {@link ToolRegistry#execute}: the tools have no collaborators in this
 * test, so an expected refusal text also shows that the tool itself was not entered.
 */
class ToolAccessTableTest {

    static final long MATTER = 1L, ELSEWHERE = 2L, OTHER_PROJECT_FILE = 77L, OTHER_PROJECT_FOLDER = 78L, MISSING = 999999L;
    static final long OWNER = 10L, NON_MEMBER = 11L, READER = 12L, CLIENT = 13L, CLIENT_ACCOUNT = 14L, WRITER = 15L, ADMIN = 16L;

    static final List<AgentToolComponent> COMPONENTS = RealToolBeans.instantiateAll();
    static final Map<String, Method> TOOLS = new TreeMap<>();

    static {
        for (AgentToolComponent c : COMPONENTS)
            for (Method m : c.getClass().getDeclaredMethods()) if (m.isAnnotationPresent(Tool.class)) TOOLS.put(m.getName(), m);
    }

    ProjectMemberService members;
    ToolAccessPolicy policy;
    ToolRegistry registry;
    ClientCapabilityService capabilities;

    static Stream<String> tools() { return TOOLS.keySet().stream(); }

    static Stream<String> needing(Need need) {
        return ToolAccessTable.ENTRIES.entrySet().stream().filter(e -> e.getValue().needs().contains(need)).map(Map.Entry::getKey);
    }

    static Stream<String> writing() { return needing(Need.PROJECT_WRITE); }

    static Stream<String> administrative() { return needing(Need.ADMIN); }

    /** tool and parameter, for every parameter that is checked before the tool runs. */
    static Stream<org.junit.jupiter.params.provider.Arguments> numbered() {
        return ToolAccessTable.ENTRIES.entrySet().stream().flatMap(e -> e.getValue().params().entrySet().stream()
                .filter(p -> p.getValue() != Check.TOOL && p.getValue() != Check.DATA)
                .map(p -> org.junit.jupiter.params.provider.Arguments.of(e.getKey(), p.getKey(), p.getValue())));
    }

    @BeforeEach
    void setUp() {
        LangText.reset();
        members = mock(ProjectMemberService.class);
        for (long id : List.of(READER, WRITER, ADMIN, OWNER)) when(members.hasReadPermission(MATTER, id)).thenReturn(true);
        for (long id : List.of(CLIENT, CLIENT_ACCOUNT)) {
            when(members.hasReadPermission(MATTER, id)).thenReturn(true);
            when(members.isClient(MATTER, id)).thenReturn(true);
        }
        for (long id : List.of(WRITER, ADMIN, OWNER)) when(members.hasWritePermission(MATTER, id)).thenReturn(true);
        // everybody also has a project of their own
        when(members.hasReadPermission(eq(ELSEWHERE), any())).thenReturn(true);
        when(members.hasWritePermission(eq(ELSEWHERE), any())).thenReturn(true);

        ProjectFileService files = mock(ProjectFileService.class);
        Map<Long, ProjectFile> rows = Map.of(OTHER_PROJECT_FILE, row(OTHER_PROJECT_FILE, false), OTHER_PROJECT_FOLDER, row(OTHER_PROJECT_FOLDER, true));
        when(files.findFile(any())).thenAnswer(i -> Optional.ofNullable(rows.get(i.<Long>getArgument(0))));
        when(files.getFile(any())).thenAnswer(i -> Optional.ofNullable(rows.get(i.<Long>getArgument(0)))
                .orElseThrow(() -> new IllegalArgumentException("missing")));
        ProjectFileAccessService access = mock(ProjectFileAccessService.class);
        when(access.hideBlockedNames(any(), any())).thenAnswer(i -> i.getArgument(1));
        UserRepository users = mock(UserRepository.class);
        when(users.findById(any())).thenAnswer(i -> {
            User u = new User();
            u.setUsername(i.getArgument(0).equals(ADMIN) ? "admin" : "user-" + i.getArgument(0));
            return Optional.of(u);
        });
        policy = new ToolAccessPolicy(members, files, access, users, new AdminAccessService());
        capabilities = new ClientCapabilityService();
        registry = new ToolRegistry(COMPONENTS, new PluginService(), capabilities);
        registry.setProjectMembers(members);
        registry.setAccessPolicy(policy);
        registry.init();
        capabilities.record("conv-word", "office", "word");
        capabilities.record("conv-excel", "office", "excel");
        capabilities.record("conv-ppt", "office", "powerpoint");
        capabilities.record("conv-wps", "office", "powerpoint", "wps");
        capabilities.record("conv-lowa", "lowa");
    }

    @AfterEach
    void clear() { LangText.reset(); }

    private static ProjectFile row(Long id, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(MATTER);
        f.setName("agreement.docx");
        f.setIsFolder(folder);
        f.setIsDeleted(false);
        return f;
    }

    /** Runs the tool in a conversation whose client offers it. */
    private ToolRegistry.ToolResult run(String tool, String args, Long project, Long user) {
        String conversation = Stream.of("conv-lowa", "conv-word", "conv-excel", "conv-ppt", "conv-wps")
                .filter(c -> registry.resolve(tool, c).isPresent()).findFirst().orElseThrow(() -> new AssertionError("no client offers " + tool));
        return registry.execute(tool, args, new ToolContext(project, conversation, user, "m"));
    }

    // ---------------------------------------------------------------- the table is complete

    @Test
    void everyToolIsDeclaredAndNothingElseIs() {
        assertTrue(TOOLS.size() > 300, "the walk found the tools: " + TOOLS.size());
        assertEquals(new TreeSet<>(TOOLS.keySet()), new TreeSet<>(ToolAccessTable.ENTRIES.keySet()));
    }

    /** Whatever looks like the number of a record, or a text that may carry one, says how it is checked. */
    @ParameterizedTest
    @MethodSource("tools")
    void everyParameterThatMayNameARecordIsDeclared(String tool) {
        Set<String> looksLikeOne = new TreeSet<>();
        Set<String> all = new TreeSet<>();
        for (var p : TOOLS.get(tool).getParameters()) {
            if (ToolRegistry.isServerContextParam(p.getName())) continue;
            all.add(p.getName());
            boolean number = p.getType() == Long.class || p.getType() == long.class;
            if (number || p.getName().matches("(?i).*(ids?|json|ref|path|key|token|idorname|project)$")) looksLikeOne.add(p.getName());
        }
        Map<String, Check> declared = ToolAccessTable.ENTRIES.get(tool).params();
        assertEquals(Set.of(), minus(looksLikeOne, declared.keySet()), "declare how these are checked");
        assertEquals(Set.of(), minus(declared.keySet(), all), "no such parameter");
        // A plain file number is checked before the tool runs, unless the line says how the tool does it.
        for (var p : declared.entrySet()) {
            if (p.getKey().matches("(?i).*(file|folder|parent)ids?(json)?")) assertNotEquals(Check.DATA, p.getValue(), p.getKey());
        }
    }

    private static Set<String> minus(Collection<String> a, Collection<String> b) {
        Set<String> out = new TreeSet<>(a);
        out.removeAll(b);
        return out;
    }

    @ParameterizedTest
    @MethodSource("tools")
    void exceptionsSayWhy(String tool) {
        ToolAccessTable.Entry e = ToolAccessTable.ENTRIES.get(tool);
        if (e.needs().contains(Need.SELF)) assertTrue(e.reason() != null && !e.reason().isBlank(), "why it needs no write access here");
        if (e.params().containsValue(Check.TOOL)) assertTrue(e.note() != null && !e.note().isBlank(), "how the tool checks it");
    }

    /** What changes the project is not offered as read-only elsewhere (plan mode, the local MCP server). */
    @ParameterizedTest
    @MethodSource("writing")
    void aToolThatWritesIsNotTreatedAsReadOnly(String tool) {
        assertFalse(registry.isReadOnlyTool(tool));
    }

    @Test
    void anUndeclaredToolCountsAsWriting() {
        assertEquals(ToolAccessPolicy.readOnly(), policy.refusal("some_new_tool", MATTER, READER));
        assertEquals(ToolAccessPolicy.readOnly(), policy.refusal(null, MATTER, READER), "code that comes with a plugin");
        assertNull(policy.refusal("some_new_tool", MATTER, WRITER));
    }

    // ---------------------------------------------------------------- people

    @ParameterizedTest
    @MethodSource("tools")
    void nobodyOutsideTheProjectAndNoClientUsesATool(String tool) {
        for (long who : List.of(NON_MEMBER, CLIENT, CLIENT_ACCOUNT)) {
            ToolRegistry.ToolResult r = run(tool, "{}", MATTER, who);
            assertEquals("Error: 这个项目当前不可用。", r.output(), tool + " for " + who);
            assertFalse(r.success());
        }
    }

    @ParameterizedTest
    @MethodSource("writing")
    void aReadOnlyMemberChangesNothingAndIsToldSo(String tool) {
        boolean admin = ToolAccessTable.ENTRIES.get(tool).needs().contains(Need.ADMIN);
        ToolRegistry.ToolResult r = run(tool, "{}", MATTER, READER);
        assertEquals(admin ? policy.refusal(tool, MATTER, READER) : ToolAccessPolicy.readOnly(), r.output());
        assertFalse(r.success(), "the model must not take it for a success");
        if (!admin) assertTrue(r.output().contains("你在这个项目里是只读，不能修改") && r.output().contains("没有执行"), r.output());
        String english = AppLanguageScope.call("en-US", () -> run(tool, "{}", MATTER, READER).output());
        assertTrue(admin || english.contains("You have read-only access to this project and cannot change it"), english);
        assertNull(policy.refusal(tool, MATTER, admin ? ADMIN : WRITER));
    }

    @ParameterizedTest
    @MethodSource("tools")
    void aReadOnlyMemberKeepsTheOtherTools(String tool) {
        Set<Need> needs = ToolAccessTable.ENTRIES.get(tool).needs();
        if (!needs.contains(Need.PROJECT_WRITE) && !needs.contains(Need.ADMIN)) assertNull(policy.refusal(tool, MATTER, READER));
    }

    @ParameterizedTest
    @MethodSource("administrative")
    void whatAppliesToTheWholeInstanceAsksForAnAdministrator(String tool) {
        ToolRegistry.ToolResult r = run(tool, "{}", MATTER, WRITER);
        assertTrue(r.output().startsWith("Error") && r.output().contains("管理员"), r.output());
        assertFalse(r.success());
        assertNull(policy.refusal(tool, MATTER, ADMIN));
    }

    // ---------------------------------------------------------------- numbers

    /** From the person's own project: a number of the other project reads exactly like a number that was never used. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("numbered")
    void aNumberOfAnotherProjectReadsLikeOneThatWasNeverUsed(String tool, String param, Check how) {
        long person = ToolAccessTable.ENTRIES.get(tool).needs().contains(Need.ADMIN) ? ADMIN : NON_MEMBER;
        for (long id : List.of(OTHER_PROJECT_FILE, OTHER_PROJECT_FOLDER)) {
            String out = run(tool, args(param, how, id), ELSEWHERE, person).output();
            String missing = run(tool, args(param, how, MISSING), ELSEWHERE, person).output();
            assertTrue(out.startsWith("Error") && !out.contains("agreement"), out);
            assertFalse(out.startsWith("Error executing") || out.startsWith("Error calling"), "refused before the tool ran: " + out);
            assertEquals(missing.replace("" + MISSING, "N"), out.replace("" + id, "N"));
        }
        if (how == Check.FILES) {
            ProjectFile mine = row(5L, false);
            mine.setProjectId(ELSEWHERE);
            // one of this project, one of another
            ProjectFileService files = mock(ProjectFileService.class);
            when(files.getFile(5L)).thenReturn(mine);
            when(files.getFile(OTHER_PROJECT_FILE)).thenReturn(row(OTHER_PROJECT_FILE, false));
            com.checkba.service.ai.context.ProjectContextHolder.setProjectId("" + ELSEWHERE);
            try {
                var p = new ToolAccessPolicy(members, files, null, null, null);
                assertNull(p.argumentRefusal(tool, false, name -> name.equals(param) ? "[5]" : null, person));
                assertEquals(ToolFileGuard.notInProject(OTHER_PROJECT_FILE),
                        p.argumentRefusal(tool, false, name -> name.equals(param) ? "[5, " + OTHER_PROJECT_FILE + "]" : null, person));
            } finally {
                com.checkba.service.ai.context.ProjectContextHolder.clear();
            }
        }
    }

    /** Every accepted spelling of a number resolves to one value. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("numbered")
    void everySpellingOfANumberResolvesToOneValue(String tool, String param, Check how) {
        long person = ToolAccessTable.ENTRIES.get(tool).needs().contains(Need.ADMIN) ? ADMIN : NON_MEMBER;
        String id = "" + OTHER_PROJECT_FILE, wide = id.chars().mapToObj(c -> "" + (char) (c - '0' + '０')).collect(java.util.stream.Collectors.joining());
        List<String> written = List.of("\"" + wide + "\"", "\"" + "0".repeat(20) + id + "\"", "\"" + "0".repeat(20) + wide + "\"",
                "\"0" + wide.charAt(0) + id.substring(1) + "\"", new java.math.BigDecimal(OTHER_PROJECT_FILE).movePointLeft(id.length() - 1) + "E" + (id.length() - 1),
                "\"-" + id + "\"", "-" + id);
        for (String w : written) {
            String out = run(tool, "{\"" + param + "\":" + (how == Check.FILES ? "\"[" + w.replace("\"", "\\\"") + "]\"" : w) + "}", ELSEWHERE, person).output();
            String missing = run(tool, args(param, how, MISSING), ELSEWHERE, person).output();
            String name = how != Check.FILES ? w.contains("-") ? "-" + id : id : w.replace("\"", "");
            assertEquals(missing.replace("" + MISSING, "N"), out.replace(name, "N"), w);
        }
        // 0 stands for "not given" where one number is expected; in a list it is a number like any other
        try {
            com.checkba.service.ai.context.ProjectContextHolder.setProjectId("" + ELSEWHERE);
            for (Object zero : new Object[]{0, "0", "00", "０"}) {
                String refused = policy.argumentRefusal(tool, false, name -> name.equals(param) ? how == Check.FILES ? "[" + zero + "]" : zero : null, person);
                if (how == Check.FILES) assertEquals(ToolFileGuard.notInProject(MISSING).replace("" + MISSING, "" + zero), refused);
                else assertNull(refused);
            }
        } finally {
            com.checkba.service.ai.context.ProjectContextHolder.clear();
        }
    }

    /** Usual ways of writing a list of numbers still pass. */
    @Test
    void theUsualWaysOfWritingAListPass() {
        ProjectFileService files = mock(ProjectFileService.class);
        for (long n : new long[]{5, 6}) {
            ProjectFile mine = row(n, false);
            mine.setProjectId(ELSEWHERE);
            when(files.getFile(n)).thenReturn(mine);
        }
        com.checkba.service.ai.context.ProjectContextHolder.setProjectId("" + ELSEWHERE);
        try {
            var p = new ToolAccessPolicy(members, files, null, null, null);
            for (Object list : List.of("[5,6]", "[5, 6]", "5,6", " 5 , 6 ", "5，6", "5;6", "5 6", "[\"5\",\"6\"]", "[ 5,\n 6 ]", "5", 5, cn.hutool.json.JSONUtil.parseArray("[5,6]"), cn.hutool.json.JSONNull.NULL))
                assertNull(p.argumentRefusal("copy_files", false, name -> name.equals("fileIds") ? list : null, NON_MEMBER), "" + list);
            for (Object one : List.of(5, 5L, "5", " 5 ", "005", 5.0))
                assertNull(p.argumentRefusal("rename_project_file", false, name -> name.equals("fileId") ? one : null, NON_MEMBER), "" + one);
        } finally {
            com.checkba.service.ai.context.ProjectContextHolder.clear();
        }
    }

    private static String args(String param, Check how, long id) {
        return "{\"" + param + "\":" + (how == Check.FILES ? "\"[" + id + "]\"" : id) + "}";
    }

    @Test
    void theSharedAccountOfAPluginAsksForAnAdministrator() {
        for (String action : List.of("login", "logout")) {
            assertNotNull(policy.argumentRefusal("tencent_meeting_action", true, p -> "action".equals(p) ? action : null, WRITER));
            assertNull(policy.argumentRefusal("tencent_meeting_action", true, p -> "action".equals(p) ? action : null, ADMIN));
        }
        assertNull(policy.argumentRefusal("tencent_meeting_action", true, p -> "action".equals(p) ? "list" : null, WRITER));
    }
}
