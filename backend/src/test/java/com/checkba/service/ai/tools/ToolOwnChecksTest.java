// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.ai.*;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.memory.*;
import com.checkba.service.assistant.*;
import com.checkba.service.meeting.MeetingRecordingService;
import com.checkba.service.pack.NativePackService;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The numbers and scopes that a tool checks itself (Check.TOOL in {@link ToolAccessTable}). */
class ToolOwnChecksTest {

    static final long MATTER = 1L, OTHER = 2L, USER = 7L;

    @AfterEach
    void clear() { ToolContextHolder.clear(); ProjectContextHolder.clear(); LangText.reset(); }

    private static void in(long project) {
        ToolContextHolder.set(new ToolContext(project, "conv-1", USER, "m"));
        ProjectContextHolder.setProjectId("" + project);
        ProjectContextHolder.setUserId(USER);
        ProjectContextHolder.setConversationId("conv-1");
    }

    // ---- presentations: the number the PPT service gives out

    private static PptxTools pptx(PptxServiceClient client, ProjectFileRepository files) {
        NativePackService packs = mock(NativePackService.class);
        when(packs.isReady(any())).thenReturn(true);
        return new PptxTools(client, null, files, mock(EditorBridgeService.class), null, null, null, null, null, null, packs);
    }

    private static List<String> presentationCalls(PptxTools tools, String id) {
        return List.of(tools.pptx_get_project_pages(id), tools.pptx_outline("refine", null, "zh", id, "加一页"), tools.pptx_export_editable(id, "a", null));
    }

    @Test
    void aPresentationIsUsedOnlyInTheProjectThatMadeIt() {
        PptxServiceClient client = mock(PptxServiceClient.class);
        when(client.isHealthy()).thenReturn(true);
        when(client.createProject(anyString())).thenReturn("svc-1");
        when(client.getProjectWithPages("svc-1")).thenReturn(cn.hutool.json.JSONUtil.parseObj("{\"pages\":[{\"id\":\"p1\",\"status\":\"OK\"}]}"));
        PptxTools tools = pptx(client, mock(ProjectFileRepository.class));
        in(MATTER);
        tools.pptx_outline("create", "topic", "zh", null, null);

        in(OTHER);
        clearInvocations(client);
        List<String> otherProject = presentationCalls(tools, "svc-1");
        List<String> missing = presentationCalls(tools, "svc-9");
        for (int i = 0; i < otherProject.size(); i++) {
            assertTrue(otherProject.get(i).startsWith("Error"), otherProject.get(i));
            assertEquals(missing.get(i).replace("svc-9", "N"), otherProject.get(i).replace("svc-1", "N"));
        }
        verify(client, never()).getProjectWithPages(any());
        verify(client, never()).startExportEditable(any(), any(), any());

        in(MATTER);
        assertTrue(tools.pptx_get_project_pages("svc-1").contains("p1"));
    }

    /** After a restart the generated file still says which project made the presentation. */
    @Test
    void theGeneratedFileRemembersItsPresentation() {
        PptxServiceClient client = mock(PptxServiceClient.class);
        when(client.getProjectWithPages("svc-1")).thenReturn(cn.hutool.json.JSONUtil.parseObj("{\"pages\":[{\"id\":\"p1\"}]}"));
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        ProjectFile f = new ProjectFile();
        f.setMetaJson("{\"origin\":\"x\"}");
        PptxTools before = pptx(client, files);
        ReflectionTestUtils.invokeMethod(before, "rememberServiceProject", "svc-1", MATTER, f);
        verify(files).save(f);
        assertTrue(f.getMetaJson().contains("\"origin\":\"x\""), "what was there stays");
        when(files.existsByProjectIdAndMetaJsonContaining(anyLong(), anyString()))
                .thenAnswer(i -> i.<Long>getArgument(0) == MATTER && f.getMetaJson().contains(i.<String>getArgument(1)));

        PptxTools after = pptx(client, files);
        in(MATTER);
        assertTrue(after.pptx_get_project_pages("svc-1").contains("p1"));
        in(OTHER);
        assertTrue(after.pptx_get_project_pages("svc-1").startsWith("Error"));
        // the desktop has one user: a presentation without a record is still theirs
        ReflectionTestUtils.setField(after, "localMode", true);
        assertTrue(after.pptx_get_project_pages("svc-1").contains("p1"));
    }

    // ---- memory

    @Test
    void aReadOnlyMemberSavesTheirOwnMemoryButNotTheProjects() {
        MemoryManager manager = mock(MemoryManager.class);
        MemoryTools tools = new MemoryTools(manager, mock(ProjectMemoryExtractor.class), mock(AgenticRetriever.class));
        ProjectMemberService members = mock(ProjectMemberService.class);
        tools.setProjectMembers(members);
        in(MATTER);
        for (String scope : Arrays.asList("project", "conversation", null)) {
            assertEquals(ToolAccessPolicy.readOnly(), tools.save_memory("fact", "k", "v", false, scope, null), "" + scope);
        }
        assertEquals(ToolAccessPolicy.readOnly(), tools.save_memory("fact", "k", "v", false, "file", 5L));
        verify(manager, never()).saveMemory(any());
        assertFalse(tools.save_memory("preference", "k", "v", false, "user", null).startsWith("Error"));
        verify(manager).saveMemory(any());
        when(members.hasWritePermission(MATTER, USER)).thenReturn(true);
        assertFalse(tools.save_memory("fact", "k", "v", false, "project", null).startsWith("Error"));
    }

    // ---- standing instructions store files in the matter

    @Test
    void aStandingInstructionNeedsWriteAccessToItsMatter() {
        AssistantChatPolicy policy = mock(AssistantChatPolicy.class);
        AssistantService assistants = mock(AssistantService.class);
        ProjectMemberService members = mock(ProjectMemberService.class);
        AssignmentTargets targets = new AssignmentTargets(policy, assistants, mock(ProjectRepository.class));
        targets.setMembers(members);
        when(assistants.findForMatter(any(), any())).thenReturn(Optional.empty());
        assertNotNull(targets.resolve("{}", MATTER, USER).problem());
        when(members.hasWritePermission(MATTER, USER)).thenReturn(true);
        assertNull(targets.resolve("{}", MATTER, USER).problem());

        // from an assistant's own chat, the matter that is named counts
        UserAssistant assistant = new UserAssistant();
        assistant.setId(3L);
        assistant.setName("A");
        when(policy.isAssistantWorkspace(OTHER)).thenReturn(true);
        when(policy.assistantOf(OTHER, USER)).thenReturn(Optional.of(assistant));
        when(assistants.covers(any(), any())).thenReturn(true);
        assertNull(targets.resolve("{\"matterId\":1}", OTHER, USER).problem());
        when(members.hasWritePermission(MATTER, USER)).thenReturn(false);
        assertNotNull(targets.resolve("{\"matterId\":1}", OTHER, USER).problem());
        when(assistants.covers(any(), any())).thenReturn(false);
        assertNotNull(targets.resolve("{\"matterId\":1}", OTHER, USER).problem());
    }

    // ---- meetings

    @Test
    void aRecordingOfAnotherProjectIsNotRead() {
        MeetingRecordingService meetings = mock(MeetingRecordingService.class);
        MeetingRecording m = new MeetingRecording();
        m.setId(4L);
        m.setProjectId(MATTER);
        m.setTitle("other-project-title");
        when(meetings.get(4L)).thenReturn(m);
        var ctor = MeetingTools.class.getConstructors()[0];
        MeetingTools tools;
        try {
            tools = (MeetingTools) ctor.newInstance(Arrays.stream(ctor.getParameterTypes())
                    .map(t -> t.isInstance(meetings) ? meetings : t.isPrimitive() ? null : mock(t)).toArray());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        String out = tools.meeting_get_transcript(OTHER, "4", "recording");
        assertFalse(out.contains("other-project-title"), out);
        when(meetings.get(9L)).thenThrow(new IllegalArgumentException("missing"));
        assertEquals(tools.meeting_get_transcript(OTHER, "9", "recording"), out, "like a number never used");
    }

    // ---- case materials for a timeline

    @Test
    void aTimelineReadsMaterialsOfItsProjectOnly() throws Exception {
        LitigationVisualService engine = mock(LitigationVisualService.class);
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        com.checkba.service.file.ProjectFileTextExtractor text = mock(com.checkba.service.file.ProjectFileTextExtractor.class);
        ProjectFile otherProject = new ProjectFile();
        otherProject.setId(4L);
        otherProject.setProjectId(MATTER);
        otherProject.setName("other-project-title.docx");
        otherProject.setIsDeleted(false);
        when(files.findById(4L)).thenReturn(Optional.of(otherProject));
        var ctor = LitigationTimelineTools.class.getConstructors()[0];
        List<Object> known = List.of(engine, files, text);
        LitigationTimelineTools tools = (LitigationTimelineTools) ctor.newInstance(Arrays.stream(ctor.getParameterTypes())
                .map(t -> known.stream().filter(t::isInstance).findFirst().orElse(null)).toArray());
        in(OTHER);
        String out = tools.litigation_timeline_start(OTHER, "4");
        assertFalse(out.contains("other-project-title"), out);
        verify(text, never()).extractText(any());
        assertEquals(tools.litigation_timeline_start(OTHER, "999"), out, "like a number never used");
    }
}
