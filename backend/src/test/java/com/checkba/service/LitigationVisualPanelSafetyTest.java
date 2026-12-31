// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ai.LitigationPngService;
import com.checkba.service.ai.LitigationVisualService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LitigationVisualPanelSafetyTest {
    private final ProjectFileRepository repository = mock(ProjectFileRepository.class);
    private final ProjectFileService files = mock(ProjectFileService.class);
    private final ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
    private final LitigationVisualService engine = mock(LitigationVisualService.class);
    private final LitigationPngService png = mock(LitigationPngService.class);
    private final LitigationVisualPanelService service =
            new LitigationVisualPanelService(repository, files, storage, engine, png);

    @TempDir Path directory;

    @Test
    void unconfirmedRestyleDoesNotReadOrChangeAnyFile() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> service.restyle(1L, 2L, "白描", false));
        assertTrue(error.getMessage().contains("覆盖当前手工修改"));
        verifyNoInteractions(repository, files, storage, engine, png);
    }

    @Test
    void confirmedRestyleReachesTheEngineAvailabilityCheck() {
        when(engine.unavailableReason()).thenReturn("engine unavailable");
        var error = assertThrows(IllegalStateException.class,
                () -> service.restyle(1L, 2L, "白描", true));
        assertEquals("engine unavailable", error.getMessage());
        verifyNoInteractions(repository, files, storage, png);
    }

    @Test
    void saveWritesManualContentAndUpdatesTheGalleryTimestamp() throws Exception {
        Path path = directory.resolve("diagram.drawio");
        Files.writeString(path, "original");
        var diagram = new ProjectFile();
        diagram.setId(10L);
        diagram.setProjectId(1L);
        diagram.setName("diagram.drawio");
        diagram.setFilePath("diagram.drawio");
        diagram.setUpdatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(files.getFile(10L)).thenReturn(diagram);
        when(storage.resolve("diagram.drawio")).thenReturn(path);
        service.saveDrawio(1L, 10L, "manually edited", "");
        assertEquals("manually edited", Files.readString(path));
        assertTrue(diagram.getUpdatedAt().isAfter(LocalDateTime.of(2026, 1, 1, 0, 0)));
        verify(repository).save(diagram);
    }

    private ProjectFile row(long id, String name) {
        var f = new ProjectFile();
        f.setId(id); f.setProjectId(1L); f.setParentId(2L); f.setName(name); f.setFilePath(name);
        when(files.getFile(id)).thenReturn(f);
        return f;
    }

    /** dev-board#3049: a redraw is not a new generation, so the pictures keep the number they had. */
    @Test
    void redrawnPicturesKeepTheirAigcNumber(@TempDir Path home) throws Exception {
        String id = "0123456789abcdef0123456789abcdef";
        // no platform AI at the moment: nothing new may be marked, what was marked stays marked
        service.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, false));
        when(storage.resolve(anyString())).thenAnswer(call -> directory.resolve((String) call.getArgument(0)));
        Files.writeString(directory.resolve("图.map.json"), "{}");
        Files.writeString(directory.resolve("图.drawio"), "old");
        Files.writeString(directory.resolve("图.svg"), "<svg/>");
        Files.write(directory.resolve("图.png"), com.checkba.service.aigc.AigcTestLabels.marked("png", id));
        var set = java.util.List.of(row(10, "图.map.json"), row(11, "图.drawio"), row(12, "图.svg"), row(13, "图.png"));
        var added = row(14, "图.docx");
        when(repository.findByProjectIdAndParentIdOrderBySortOrderAsc(1L, 2L)).thenReturn(set);
        when(files.createFile(any(), any(), eq("图.docx"), any(), any(), any(), any(), any())).thenReturn(added);

        Path work = Files.createDirectories(home.resolve("work"));
        Files.write(work.resolve("图.png"), com.checkba.service.aigc.AigcTestLabels.sample("png"));
        Files.write(work.resolve("图.docx"), com.checkba.service.aigc.AigcTestLabels.sample("docx"));
        var raw = cn.hutool.json.JSONUtil.createObj().set("files", cn.hutool.json.JSONUtil.createArray()
                .put(cn.hutool.json.JSONUtil.createObj().set("path", work.resolve("图.png").toString()))
                .put(cn.hutool.json.JSONUtil.createObj().set("path", work.resolve("图.docx").toString())));
        when(engine.render(any(), any(), any(), any())).thenReturn(new LitigationVisualService.Result(true, raw, ""));
        when(png.ensurePngFor(any())).thenReturn(java.util.List.of());
        service.restyle(1L, 2L, "白描", true);
        assertEquals(id, com.checkba.service.aigc.AigcTestLabels.numberIn(Files.readAllBytes(directory.resolve("图.png")), "png"));
        assertEquals(id, com.checkba.service.aigc.AigcTestLabels.numberIn(Files.readAllBytes(directory.resolve("图.docx")), "docx"), "a format the set did not have");

        // rasterizing writes over the old picture
        when(png.rasterize(any(Path.class))).thenAnswer(call -> Files.write(directory.resolve("图.png"), com.checkba.service.aigc.AigcTestLabels.sample("png")));
        service.saveDrawio(1L, 11L, "edited", "<svg>edited</svg>");
        assertEquals(id, com.checkba.service.aigc.AigcTestLabels.numberIn(Files.readAllBytes(directory.resolve("图.png")), "png"));
    }
}
