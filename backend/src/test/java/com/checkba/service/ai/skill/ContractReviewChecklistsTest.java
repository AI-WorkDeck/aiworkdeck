// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.skill;

import com.checkba.service.AppLanguageService;
import com.checkba.service.ai.PluginService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.jupiter.api.Assertions.*;

/**
 * contract-review jurisdiction checklists (dev-board#1957): {@code checklists/<locale>.md} are
 * appended to both prompt versions, every planted review point of the ja-JP / de-DE / fr-FR corpus
 * (fixtures/contracts/gen-multilingual-contracts.py) maps to a checklist item that exists, and a
 * review request written in Japanese, German or French reaches the skill in that app language.
 */
class ContractReviewChecklistsTest {
    private static final Path SKILLS_DIR = Path.of("skills");
    private static final Path CORPUS = Path.of("../fixtures/contracts");
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    private static SkillRegistry registry(String lang) {
        AppLanguageService language = Mockito.mock(AppLanguageService.class);
        Mockito.when(language.language()).thenReturn(lang);
        Mockito.when(language.isEnglish()).thenReturn(!lang.startsWith("zh"));
        SkillProperties props = new SkillProperties();
        props.setDir(SKILLS_DIR.toString());
        SkillRegistry r = new SkillRegistry(props, null, new PluginService(), language);
        r.init();
        return r;
    }

    @ParameterizedTest
    @ValueSource(strings = {"ja-JP", "de-DE", "fr-FR"})
    void plantedPointsMapToChecklistItemsInBothPrompts(String locale) throws Exception {
        String checklist = Files.readString(SKILLS_DIR.resolve("contract-review/checklists/" + locale + ".md"));
        SkillDefinition skill = registry("zh-CN").getSkill("contract-review").orElseThrow();
        for (String prompt : List.of(skill.getPromptTemplate(), skill.getPromptTemplateEn())) {
            assertTrue(prompt.contains(checklist.strip()), locale + " checklist must be appended to the prompt");
        }
        JsonNode corpus = new ObjectMapper().readTree(CORPUS.resolve("multilingual-review-points.json").toFile()).get(locale);
        List<String> paragraphs = paragraphs(CORPUS.resolve(corpus.get("file").asText()));
        assertTrue(corpus.get("planted").size() >= 3 && corpus.get("planted").size() <= 5, "3-5 planted points");
        for (JsonNode point : corpus.get("planted")) {
            String id = point.get("checklist").asText();
            assertTrue(checklist.contains("**" + id + " "), locale + " checklist lacks item " + id);
            assertEquals(point.get("text").asText(), paragraphs.get(point.get("paragraph").asInt()),
                    "manifest and .docx out of step; re-run gen-multilingual-contracts.py");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ja-JP|この契約書をレビューしてください",
            "de-DE|Bitte den Vertrag prüfen und Änderungen nachverfolgen",
            "fr-FR|Peux-tu revoir le contrat et annoter les risques ?",
    })
    void reviewRequestInTheAppLanguageReachesTheSkill(String lang, String request) {
        SkillRegistry r = registry(lang);
        SkillProperties props = new SkillProperties();
        props.setDir(SKILLS_DIR.toString());
        AppLanguageService language = Mockito.mock(AppLanguageService.class);
        Mockito.when(language.language()).thenReturn(lang);
        Mockito.when(language.isEnglish()).thenReturn(true);
        SkillRouter router = new SkillRouter(r, props, null, language);
        assertEquals("contract-review", router.match(request).orElseThrow().getId());
    }

    private static List<String> paragraphs(Path docx) throws Exception {
        byte[] xml;
        try (ZipFile zip = new ZipFile(docx.toFile())) {
            xml = zip.getInputStream(zip.getEntry("word/document.xml")).readAllBytes();
        }
        var f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        var doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        var ps = doc.getElementsByTagNameNS(W, "p");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ps.getLength(); i++) {
            StringBuilder sb = new StringBuilder();
            var ts = ((org.w3c.dom.Element) ps.item(i)).getElementsByTagNameNS(W, "t");
            for (int j = 0; j < ts.getLength(); j++) sb.append(ts.item(j).getTextContent());
            out.add(sb.toString());
        }
        return out;
    }
}
