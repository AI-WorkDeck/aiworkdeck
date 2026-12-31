// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TranscriptVocabularyServiceTest {
    final ProjectTranscriptVocabularyRepository rows = mock(ProjectTranscriptVocabularyRepository.class);
    final ProjectRepository projects = mock(ProjectRepository.class);
    final ProjectFileRepository files = mock(ProjectFileRepository.class);
    final ProjectMemberService members = mock(ProjectMemberService.class);
    final ProjectFileAccessService access = mock(ProjectFileAccessService.class);
    final ProjectFileTextExtractor texts = mock(ProjectFileTextExtractor.class);
    final TransactionTemplate transactions = mock(TransactionTemplate.class);
    final Project project = new Project();
    final ProjectFile file = new ProjectFile();
    final Map<Long, ProjectTranscriptVocabulary> stored = new HashMap<>();
    TranscriptVocabularyService service;

    @BeforeEach void setup() throws Exception {
        project.setId(10L); project.setListedCompanyName("Example Limited"); project.setTargetCompanyName("");
        file.setId(30L); file.setProjectId(10L); file.setName("names.txt"); file.setFilePath("names.txt");
        when(projects.findById(10L)).thenReturn(Optional.of(project));
        when(projects.lockForImWrite(10L)).thenReturn(Optional.of(project));
        when(members.hasReadPermission(10L, 20L)).thenReturn(true);
        when(members.hasWritePermission(10L, 20L)).thenReturn(true);
        when(files.findById(30L)).thenReturn(Optional.of(file));
        when(access.canRead(file, 20L)).thenReturn(true);
        when(texts.extractTextWithoutOcr(file)).thenReturn("Counsel: 林青. Example Limited");
        when(rows.findByProjectId(anyLong())).thenAnswer(i -> Optional.ofNullable(stored.get(i.getArgument(0))));
        when(rows.saveAndFlush(any())).thenAnswer(i -> {
            ProjectTranscriptVocabulary row = i.getArgument(0); stored.put(row.getProjectId(), row); return row;
        });
        when(transactions.execute(any())).thenAnswer(i -> ((TransactionCallback<?>) i.getArgument(0)).doInTransaction(mock(TransactionStatus.class)));
        doAnswer(i -> { ((Consumer<TransactionStatus>) i.getArgument(0)).accept(mock(TransactionStatus.class)); return null; })
                .when(transactions).executeWithoutResult(any());
        service = new TranscriptVocabularyService(rows, projects, files, members, access, texts, new ObjectMapper(), transactions);
    }

    @Test void preparedNamesAreNeverClaimedAsSentAndCompanyChangesArePickedUp() {
        var first = service.preview(20L, 10L);
        assertFalse(first.sendingAvailable()); assertEquals("Example Limited", first.terms().get(0).text());
        project.setTargetCompanyName("Another Company");
        assertEquals(2, service.preview(20L, 10L).terms().size());
        verifyNoInteractions(texts); verify(rows, never()).saveAndFlush(any());
    }

    @Test void selectedMaterialHasVerifiedOffsetsAndCannotBecomeManual() throws Exception {
        var term = service.addFromMaterial(20L, 10L, 30L, "林青");
        assertEquals(TranscriptVocabularyService.Source.MATERIAL, term.source());
        assertEquals(30L, term.fileId()); assertNotNull(term.sourceVersion()); assertEquals(9, term.start());
        assertEquals(term, service.addManual(20L, 10L, "林青", true));
        verify(texts, never()).extractText(any());
        assertThrows(IllegalArgumentException.class, () -> service.addFromMaterial(20L, 10L, 30L, "Not In Material"));
    }

    @Test void aRecordingIsNotAMaterialBecauseItsTextIsAlreadyATranscript() {
        file.setName("meeting.m4a");
        assertThrows(IllegalArgumentException.class, () -> service.addFromMaterial(20L, 10L, 30L, "林青"));
        verifyNoInteractions(texts);
    }

    @Test void revokedOrChangedSourceIsNotReturnedEvenWhenStored() throws Exception {
        service.addFromMaterial(20L, 10L, 30L, "林青");
        when(access.canRead(file, 20L)).thenReturn(false);
        clearInvocations(texts);
        assertTrue(service.preview(20L, 10L).terms().stream().noneMatch(t -> t.text().equals("林青")));
        verifyNoInteractions(texts);
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "林青", true));
        when(access.canRead(file, 20L)).thenReturn(true);
        when(texts.extractTextWithoutOcr(file)).thenReturn("Updated material: 林青");
        assertEquals(1, service.preview(20L, 10L).terms().size());
    }

    @Test void deletedMovedOrAiBlockedMaterialIsNotUsed() throws Exception {
        service.addFromMaterial(20L, 10L, 30L, "林青");
        when(files.findById(30L)).thenReturn(Optional.empty());
        assertEquals(1, service.preview(20L, 10L).terms().size());
        when(files.findById(30L)).thenReturn(Optional.of(file)); file.setProjectId(99L);
        assertEquals(1, service.preview(20L, 10L).terms().size());
        file.setProjectId(10L); when(access.aiRefusal(file)).thenReturn("blocked");
        assertEquals(1, service.preview(20L, 10L).terms().size());
        assertThrows(IllegalArgumentException.class, () -> service.addFromMaterial(20L, 10L, 30L, "林青"));
    }

    @Test void permissionIsCheckedAgainAfterExtraction() throws Exception {
        when(texts.extractTextWithoutOcr(file)).thenAnswer(i -> {
            when(access.canRead(file, 20L)).thenReturn(false); return "林青";
        });
        assertThrows(IllegalArgumentException.class, () -> service.addFromMaterial(20L, 10L, 30L, "林青"));
        assertTrue(stored.isEmpty());
    }

    @Test void anotherCaseClientAndReadOnlyWriterCannotSave() {
        assertThrows(IllegalArgumentException.class, () -> service.preview(20L, 99L));
        when(access.isClient(10L, 20L)).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> service.preview(20L, 10L));
        when(access.isClient(10L, 20L)).thenReturn(false);
        when(members.hasWritePermission(10L, 20L)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "林青", true));
        assertTrue(stored.isEmpty());
    }

    @Test void exclusionsPersistAndManualEntryIsExplicitAndBounded() {
        var company = service.preview(20L, 10L).terms().get(0);
        service.exclude(20L, 10L, company.id(), true);
        assertTrue(service.preview(20L, 10L).terms().get(0).excluded());
        var manual = service.addManual(20L, 10L, "林青", true);
        assertEquals(20L, manual.enteredBy()); assertNull(manual.fileId());
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "林青", false));
        for (String invalid : List.of("123456789", "Name 123456789", "person@example.com", "a\nb", " "))
            assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, invalid, true));
        service.remove(20L, 10L, manual.id());
        assertEquals(1, service.preview(20L, 10L).terms().size());
    }

    @Test void listBudgetDoesNotGrowWithoutBoundAndDeleteCannotRecreateCase() {
        for (int i = 0; i < 100; i++) service.addManual(20L, 10L, "Name " + i, true);
        assertEquals(100, service.preview(20L, 10L).terms().size());
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "One Too Many", true));
        when(projects.lockForImWrite(10L)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "After Delete", true));
    }

    boolean used(String text) {
        return service.preview(20L, 10L).terms().stream().anyMatch(t -> t.text().equals(text) && !t.excluded());
    }

    @Test void sameNameCanBeSelectedAgainAfterItsMaterialChanged() throws Exception {
        var old = service.addFromMaterial(20L, 10L, 30L, "林青");
        when(texts.extractTextWithoutOcr(file)).thenReturn("One unrelated edit. Counsel: 林青");
        assertFalse(used("林青"));
        var renewed = service.addFromMaterial(20L, 10L, 30L, "林青");
        assertNotEquals(old.sourceVersion(), renewed.sourceVersion()); assertTrue(used("林青"));
        service.exclude(20L, 10L, renewed.id(), true);
        when(texts.extractTextWithoutOcr(file)).thenReturn("A second edit. Counsel: 林青");
        assertTrue(service.addFromMaterial(20L, 10L, 30L, "林青").excluded());
        assertFalse(used("林青"));
    }

    @Test void unavailableTermsDoNotFillTheListAndReturnWithTheirSource() throws Exception {
        String names = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "Name" + (char) ('a' + i / 26) + (char) ('a' + i % 26))
                .collect(java.util.stream.Collectors.joining(" "));
        when(texts.extractTextWithoutOcr(file)).thenReturn(names);
        for (String each : names.split(" ")) service.addFromMaterial(20L, 10L, 30L, each);
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "Fresh Name", true));
        when(access.aiRefusal(file)).thenReturn("blocked");
        service.addManual(20L, 10L, "Fresh Name", true);
        assertTrue(used("Fresh Name")); assertFalse(used("Nameaa"));
        when(access.aiRefusal(file)).thenReturn(null);
        assertTrue(used("Nameaa"));
    }

    @Test void limitAlsoHoldsWhenOldNamesAreSelectedAgainAndEachFileIsReadOnce() throws Exception {
        String names = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "Name" + (char) ('a' + i / 26) + (char) ('a' + i % 26))
                .collect(java.util.stream.Collectors.joining(" "));
        when(texts.extractTextWithoutOcr(file)).thenReturn(names);
        for (String each : names.split(" ")) service.addFromMaterial(20L, 10L, 30L, each);
        clearInvocations(texts);
        assertEquals(100, service.preview(20L, 10L).terms().size());
        verify(texts, times(1)).extractTextWithoutOcr(file);
        when(texts.extractTextWithoutOcr(file)).thenReturn(names + " v2");
        for (int i = 0; i < 99; i++) service.addManual(20L, 10L, "Typed " + i, true);
        service.addFromMaterial(20L, 10L, 30L, "Nameaa");
        assertThrows(IllegalArgumentException.class, () -> service.addFromMaterial(20L, 10L, 30L, "Nameab"));
        assertTrue(used("Nameaa")); assertFalse(used("Nameab"));
    }

    @Test void removingACompanyNameNobodyTouchedBeforeTakesEffect() {
        service.remove(20L, 10L, service.preview(20L, 10L).terms().get(0).id());
        assertFalse(used("Example Limited"));
        service.exclude(20L, 10L, service.preview(20L, 10L).terms().get(0).id(), false);
        assertTrue(used("Example Limited"));
        service.remove(20L, 10L, "unknown"); assertTrue(used("Example Limited"));
    }

    @Test void anExcludedCompanyNameTakesNoPlaceOnTheList() {
        service.remove(20L, 10L, service.preview(20L, 10L).terms().get(0).id());
        for (int i = 0; i < 100; i++) service.addManual(20L, 10L, "Name " + i, true);
        assertTrue(used("Name 99"));
        assertThrows(IllegalArgumentException.class, () -> service.addManual(20L, 10L, "One Too Many", true));
        assertEquals(101, service.preview(20L, 10L).terms().size());
    }

    @Test void unavailableTermsAreBoundedButExclusionsStay() throws Exception {
        String names = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "Name" + (char) ('a' + i / 26) + (char) ('a' + i % 26))
                .collect(java.util.stream.Collectors.joining(" "));
        for (int round = 0; round < 6; round++) {
            String suffix = "R" + (char) ('a' + round);
            when(texts.extractTextWithoutOcr(file)).thenReturn(names.replace(" ", suffix + " ") + suffix);
            for (String each : names.split(" ")) {
                var term = service.addFromMaterial(20L, 10L, 30L, each + suffix);
                if (round == 0 && each.equals("Nameaa")) service.exclude(20L, 10L, term.id(), true);
            }
        }
        String json = stored.get(10L).getTermsJson();
        assertEquals(TranscriptVocabularyService.MAX_STORED, new ObjectMapper().readTree(json).size());
        assertTrue(json.contains("NameaaRa")); assertFalse(json.contains("NameabRa"));
    }

    @Test void excludedCompanyNameStaysExcludedWhateverHappensToItsMaterial() throws Exception {
        var term = service.addFromMaterial(20L, 10L, 30L, "Example Limited");
        service.exclude(20L, 10L, term.id(), true);
        when(texts.extractTextWithoutOcr(file)).thenReturn("Changed. Example Limited");
        var company = service.preview(20L, 10L).terms().get(0);
        assertEquals(TranscriptVocabularyService.Source.LISTED_COMPANY, company.source()); assertTrue(company.excluded());
        assertTrue(service.addManual(20L, 10L, "Example Limited", true).excluded());
        assertFalse(used("Example Limited"));
        project.setListedCompanyName(""); project.setTargetCompanyName("Example Limited");
        assertFalse(used("Example Limited"));
        // Only the lawyer's own choice brings it back.
        service.exclude(20L, 10L, service.preview(20L, 10L).terms().get(0).id(), false);
        assertTrue(used("Example Limited")); assertEquals(1, service.preview(20L, 10L).terms().size());
    }

    @Test void removedNameDoesNotReturnAsTheCompanyName() throws Exception {
        var term = service.addFromMaterial(20L, 10L, 30L, "Example Limited");
        service.remove(20L, 10L, term.id());
        assertFalse(used("Example Limited"));
        assertTrue(service.preview(20L, 10L).terms().get(0).excluded());
    }
}
