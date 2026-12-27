// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.ExtractionFileRepository;
import com.checkba.repository.ExtractionRunColumnRepository;
import com.checkba.repository.ExtractionRunRepository;
import com.checkba.repository.ExtractionRunUsageRepository;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.plugin.PluginHostFactory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit + integration tests for Item 410 extraction enhancements (dev-board#2574):
 * manual columns feeding downstream dependencies, tableInstructions injection + promptHash staleness,
 * per-column outputLanguage injection + YesNo localization, and choice/format validation.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:extraction-authoring-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ExtractionAuthoringFeaturesTest {

    @Autowired ExtractionRunRepository runs;
    @Autowired ExtractionFileRepository runFiles;
    @Autowired ExtractionCellRepository cells;
    @Autowired ExtractionRunUsageRepository usages;
    @Autowired ExtractionRunColumnRepository runColumns;
    @Autowired ProjectFileRepository projectFiles;
    @Autowired PluginDocRepository docs;
    @Autowired PluginDocEntryRepository docEntries;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired PlatformTransactionManager tx;

    DocumentReadService reader;
    ChatModelFactory chatModelFactory;
    TokenUsageService tokenUsageService;
    PluginHostFactory hostFactory;
    ExtractionCostService costService;
    ChatLanguageModel model;
    PluginDocService docService;
    ExtractionRunService service;

    User user;
    Project project;
    ProjectFile file;
    String tableId;

    @BeforeEach
    void setUp() {
        cells.deleteAll();
        runFiles.deleteAll();
        runColumns.deleteAll();
        usages.deleteAll();
        runs.deleteAll();
        docEntries.deleteAll();
        docs.deleteAll();
        projectFiles.deleteAll();
        projects.deleteAll();
        users.deleteAll();

        user = new User();
        user.setUsername("lawyer1");
        user.setPassword("p");
        user.setDisplayName("Lawyer Wang");
        user.setRole("USER");
        user = users.save(user);

        project = new Project();
        project.setName("Cross-Border M&A");
        project.setProjectType("MA");
        project.setListedCompanyName("Buyer");
        project.setTargetCompanyName("Target");
        project.setUserId(user.getId());
        project = projects.save(project);

        file = new ProjectFile();
        file.setProjectId(project.getId());
        file.setName("Supply_Contract.docx");
        file.setFileType("docx");
        file.setIsFolder(false);
        file.setIsDeleted(false);
        file.setSortOrder(0);
        file.setUserId(user.getId());
        file.setCreatedAt(java.time.LocalDateTime.now());
        file.setUpdatedAt(java.time.LocalDateTime.now());
        file = projectFiles.save(file);

        docService = new PluginDocService(docs, docEntries, users, tx);
        Map<String, Object> created = docService.create("tabular-review", project.getId(), user.getId(), "DD Table", "tabular-review.table");
        tableId = String.valueOf(created.get("id"));

        reader = mock(DocumentReadService.class);
        chatModelFactory = mock(ChatModelFactory.class);
        tokenUsageService = mock(TokenUsageService.class);
        hostFactory = mock(PluginHostFactory.class);
        costService = mock(ExtractionCostService.class);
        model = mock(ChatLanguageModel.class);

        when(chatModelFactory.resolveProvider()).thenReturn(AiModelProperties.Provider.OPENROUTER);
        when(chatModelFactory.auxModelIdInEffect()).thenReturn("gemini-2.5-flash");
        when(chatModelFactory.modelIdOf(any())).thenReturn("gemini-2.5-flash");
        when(chatModelFactory.getAuxChatModel(any(Duration.class))).thenReturn(model);
        when(hostFactory.tryAcquireExtractionCall(anyString(), anyLong())).thenReturn(0L);
        when(costService.rate()).thenReturn(new ExtractionCostService.Rate("byok", "USD", 1.0));
        when(costService.estimateCents(anyString(), anyLong(), anyLong(), anyInt(), any())).thenReturn(BigDecimal.ONE);

        service = new ExtractionRunService(runs, runFiles, cells, usages, runColumns, projectFiles,
                reader, chatModelFactory, tokenUsageService, hostFactory, docService, costService, 1);
        service.backoffMs = 5;
    }

    @Test
    @DisplayName("promptHash includes tableInstructions and outputLanguage, stays legacy-compatible when unset, and ignores display formats")
    void promptHashSensitivityAndCompatibility() {
        Map<String, Object> baseSpec = Map.of(
                "id", "coc", "title", "控制权变更", "prompt", "是否需要同意？", "type", "choice",
                "choices", List.of("需书面同意", "仅需通知")
        );
        ExtractionColumn plain = ExtractionColumn.parse(baseSpec, "");
        ExtractionColumn legacyHash = ExtractionColumn.parse(baseSpec, null);
        assertEquals(plain.promptHash(), legacyHash.promptHash());

        ExtractionColumn withInst = ExtractionColumn.parse(baseSpec, "买方视角，阈值 500 万元");
        assertNotEquals(plain.promptHash(), withInst.promptHash(), "tableInstructions must affect promptHash");

        Map<String, Object> withLangSpec = Map.of(
                "id", "coc", "title", "控制权变更", "prompt", "是否需要同意？", "type", "choice",
                "choices", List.of("需书面同意", "仅需通知"),
                "outputLanguage", "en-US"
        );
        ExtractionColumn withLang = ExtractionColumn.parse(withLangSpec, "");
        assertNotEquals(plain.promptHash(), withLang.promptHash(), "outputLanguage must affect promptHash");

        // Display formats must NOT invalidate promptHash
        Map<String, Object> dateA = Map.of("id", "d1", "title", "到期日", "prompt", "合同到期日", "type", "date", "dateFormat", "iso");
        Map<String, Object> dateB = Map.of("id", "d1", "title", "到期日", "prompt", "合同到期日", "type", "date", "dateFormat", "zh");
        assertEquals(ExtractionColumn.parse(dateA).promptHash(), ExtractionColumn.parse(dateB).promptHash());

        // Custom language names & short aliases: languageName must preserve custom names instead of falling back to zh-CN,
        // and promptHash must hash the plugin's raw language token (with zh->zh-CN, en->en-US) to prevent false staleness
        assertEquals("the language of the question", ExtractionPrompts.languageName("auto"));
        assertEquals("French (fr-FR)", ExtractionPrompts.languageName("fr"));
        assertEquals("Swedish", ExtractionPrompts.languageName("Swedish"));
        assertEquals("Bilingual English/Chinese", ExtractionPrompts.languageName("Bilingual English/Chinese"));

        Map<String, Object> frAliasSpec = Map.of(
                "id", "law", "title", "Governing Law", "prompt", "Which law governs?", "type", "text",
                "outputLanguage", "fr"
        );
        ExtractionColumn frAlias = ExtractionColumn.parse(frAliasSpec, "");
        assertEquals("fr-FR", frAlias.outputLanguage(), "Resolved canonical locale is used for prompts/YesNo");
        assertEquals(
                ExtractionColumn.hash("Governing Law", "Which law governs?", "text", null, null, List.of(), null, "fr", ""),
                frAlias.promptHash(),
                "promptHash must match raw plugin outputLanguage token so aliases like 'fr' never stick in stale"
        );

        // Natural language names & bilingual YesNo localization
        assertEquals("fr-FR", ExtractionColumn.normalizeOutputLanguage("French"));
        assertEquals("fr-FR", ExtractionColumn.normalizeOutputLanguage("法文"));
        assertEquals("ja-JP", ExtractionColumn.normalizeOutputLanguage("日本語"));
        assertEquals("Oui", YesNo.wordOrNull(true, "French"));
        assertEquals("Non", YesNo.wordOrNull(false, "法文"));
        assertEquals("Yes / 是", YesNo.wordOrNull(true, "中英双语"));
        assertEquals("No / 否", YesNo.wordOrNull(false, "Bilingual English/Chinese"));
        assertEquals(null, YesNo.wordOrNull(true, "Swedish"));
    }

    @Test
    @DisplayName("Custom outputLanguage on yesno column preserves localized word instead of silently falling back to English")
    void customYesNoOutputLanguagePreserved() {
        ExtractionColumn frCol = ExtractionColumn.parse(Map.of(
                "id", "yn_fr", "title", "Consent", "prompt", "Consent required?", "type", "yesno", "outputLanguage", "法文"
        ));
        ExtractionColumn svCol = ExtractionColumn.parse(Map.of(
                "id", "yn_sv", "title", "Consent SV", "prompt", "Consent required?", "type", "yesno", "outputLanguage", "Swedish"
        ));
        String docText = "Section 4: Written consent is required prior to assignment.";
        String rawJson = """
                {"answers":[
                  {"id":"yn_fr","found":true,"value":{"bool":true},"quotes":["Written consent is required prior to assignment."],"reason":"Un consentement écrit est requis.","support":"stated"},
                  {"id":"yn_sv","found":true,"value":{"bool":true,"text":"Ja"},"quotes":["Written consent is required prior to assignment."],"reason":"Skriftligt samtycke krävs.","support":"stated"}
                ]}
                """;
        AnswerReconciler.WindowResult parsed = AnswerReconciler.parseWindow(
                rawJson, List.of(frCol, svCol), 1, new QuoteVerifier(docText, (DocumentReadService.RunText) null), "zh-CN");
        assertEquals("Oui", parsed.candidates().get("yn_fr").value().get("text"),
                "Named language '法文' should map to French 'Oui'");
        assertEquals("Ja", parsed.candidates().get("yn_sv").value().get("text"),
                "Custom language 'Swedish' should keep model's short 'Ja' instead of silent English 'Yes'");
    }

    @Test
    @DisplayName("Manual column skips LLM extraction, feeds lawyer-entered context into dependent AI column, and injects tableInstructions + per-column outputLanguage")
    @SuppressWarnings("unchecked")
    void manualColumnDepsTableInstructionsAndOutputLanguage() throws Exception {
        String docText = "Clause 8. Change of Control: Any transfer of more than 50% shares requires prior written consent of the Supplier.";
        when(reader.stamp(any())).thenReturn("stamp-1");
        when(reader.readForRun(any(), anyInt(), anyString()))
                .thenReturn(new DocumentReadService.RunText(docText, null, docText.length(), true, null, null));

        // Pure manual-only start is rejected cleanly without touching LLM
        PluginBridgeException manualOnlyErr = assertThrows(PluginBridgeException.class, () -> service.start(
                "tabular-review", project.getId(), user.getId(), Map.of(
                        "tableId", tableId,
                        "language", "zh-CN",
                        "files", List.of(String.valueOf(file.getId())),
                        "columns", List.of(Map.of("id", "tier", "title", "买方重要性评级", "prompt", "", "type", "manual"))
                )));
        assertEquals("invalid_params", manualOnlyErr.code());

        // Mixed run: manual column skipped, dependent choice column with outputLanguage=en-US runs with manual dependencyValues + tableInstructions
        String aiResp = """
                {"answers":[{"id":"coc","where":"Clause 8","found":true,"value":{"choice":"Written consent required"},\
                "quotes":["Any transfer of more than 50% shares requires prior written consent of the Supplier."],\
                "reason":"Because this is a Core Contract, prior written consent creates a closing condition.","detail":"","amends":false,"original":[],"conflict":null,"support":"stated","related":""}]}
                """;
        when(model.generate(anyList())).thenReturn(Response.from(AiMessage.from(aiResp)));

        Map<String, Object> started = service.start("tabular-review", project.getId(), user.getId(), Map.of(
                "tableId", tableId,
                "language", "zh-CN",
                "tableInstructions", "买方视角；重要性阈值 500 万元；截至 2026-12-31",
                "files", List.of(String.valueOf(file.getId())),
                "columns", List.of(
                        Map.of("id", "tier", "title", "买方重要性评级", "prompt", "", "type", "manual"),
                        Map.of("id", "coc", "title", "Change of Control Consent", "prompt", "What consent is required on change of control?",
                                "type", "choice", "choices", List.of("Written consent required", "Notice only", "No restriction"),
                                "outputLanguage", "en-US",
                                "dependsOnColumnIds", List.of("tier"))
                ),
                "dependencyValues", Map.of(
                        String.valueOf(file.getId()), Map.of(
                                "tier", Map.of("basis", "clause", "title", "买方重要性评级", "text", "核心合同", "reason", "涉及核心供应链")
                        )
                )
        ));
        String runId = String.valueOf(started.get("runId"));

        // Wait for async extraction to finish
        long deadline = System.currentTimeMillis() + 5000;
        ExtractionRun finished = null;
        while (System.currentTimeMillis() < deadline) {
            finished = runs.findById(runId).orElseThrow();
            if (!finished.isActive()) break;
            Thread.sleep(25);
        }
        assertNotNull(finished, "Extraction run should complete before timeout");
        assertEquals(ExtractionRun.DONE, finished.getStatus());
        assertEquals(1, finished.getCellsTotal(), "Only the AI column should count toward cellsTotal (manual skipped)");
        assertEquals("买方视角；重要性阈值 500 万元；截至 2026-12-31", finished.getTableInstructions());

        // Inspect actual LLM prompt sent
        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(model).generate(captor.capture());
        String userPrompt = captor.getValue().get(1).toString();
        assertTrue(userPrompt.contains("<<<TABLE_INSTRUCTIONS"), "tableInstructions must be injected with random delimiter");
        assertTrue(userPrompt.contains("买方视角；重要性阈值 500 万元；截至 2026-12-31"));
        assertTrue(userPrompt.contains("output_language: English (en-US)"), "Per-column outputLanguage must be emitted");
        assertTrue(userPrompt.contains("买方重要性评级 (tier): 核心合同 — 涉及核心供应链"),
                "Downstream column must receive lawyer-entered manual column context with readable title");

        // Verify stored cell choice value & promptHash
        Map<String, Object> results = service.results("tabular-review", project.getId(), tableId, 0L, 100);
        List<Map<String, Object>> cellList = (List<Map<String, Object>>) results.get("cells");
        assertEquals(1, cellList.size());
        assertEquals("coc", cellList.get(0).get("columnId"));
        Map<String, Object> val = (Map<String, Object>) cellList.get(0).get("value");
        assertEquals("Written consent required", val.get("choice"));
    }
}
