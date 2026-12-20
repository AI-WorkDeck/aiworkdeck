// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChangeDescriptionTest {

    @Test
    void singleFileNamesIt() {
        String s = WorkSessionService.describeChanges(List.of(
                new FileChange("重要协议/股权转让协议.docx", FileChange.Type.MODIFY)));
        assertEquals("修改了《股权转让协议》", s);
    }

    @Test
    void multipleFilesNameFirstAndCount() {
        String s = WorkSessionService.describeChanges(List.of(
                new FileChange("重要协议/股权转让协议.docx", FileChange.Type.MODIFY),
                new FileChange("法律意见书.docx", FileChange.Type.MODIFY),
                new FileChange("附件.docx", FileChange.Type.ADD)));
        assertEquals("修改了《股权转让协议》等 3 份文件", s);
    }

    @Test
    void manifestIsNotUserVisible() {
        String s = WorkSessionService.describeChanges(List.of(
                new FileChange(".awd/tree.json", FileChange.Type.MODIFY),
                new FileChange("合同.docx", FileChange.Type.MODIFY)));
        assertEquals("修改了《合同》", s, "清单文件不得出现在律师看到的描述里");
    }

    @Test
    void onlyManifestChangedFallsBackToGenericWording() {
        String s = WorkSessionService.describeChanges(List.of(
                new FileChange(".awd/tree.json", FileChange.Type.MODIFY)));
        assertEquals("整理了文件结构", s);
    }

    // 巡检 1205-0750：删进回收站、从回收站恢复都只动清单，时间线上只写「整理了文件结构」
    private static TreeManifest.Node node(String uid, String parentUid, String name, boolean deleted) {
        return new TreeManifest.Node(null, null, name, false, "docx", 0, null, deleted, null, uid, parentUid, name, null);
    }

    private static TreeManifest tree(TreeManifest.Node... nodes) {
        return new TreeManifest(2, List.of(nodes));
    }

    @Test
    void softDeleteAndRestoreNameTheFile() {
        TreeManifest live = tree(node("a", null, "设备采购合同-巡检.docx", false), node("b", null, "备注.txt", false));
        TreeManifest trashed = tree(node("a", null, "设备采购合同-巡检.docx", true), node("b", null, "备注.txt", false));
        assertEquals("把《设备采购合同-巡检》移入了回收站", WorkSessionService.describeTreeChange(live, trashed));
        assertEquals("从回收站恢复了《设备采购合同-巡检》", WorkSessionService.describeTreeChange(trashed, live));
    }

    @Test
    void trashedFolderCountsOnceNotItsChildren() {
        TreeManifest before = tree(node("f", null, "证据", false), node("c1", "f", "1.pdf", false), node("c2", "f", "2.pdf", false),
                node("x", null, "备注.txt", false));
        TreeManifest after = tree(node("f", null, "证据", true), node("c1", "f", "1.pdf", true), node("c2", "f", "2.pdf", true),
                node("x", null, "备注.txt", true));
        assertEquals("把《证据》等 2 项移入了回收站", WorkSessionService.describeTreeChange(before, after));
    }

    @Test
    void mixedOrNoTrashChangeKeepsTheGenericWording() {
        TreeManifest a = tree(node("a", null, "甲.docx", false), node("b", null, "乙.docx", true));
        TreeManifest b = tree(node("a", null, "甲.docx", true), node("b", null, "乙.docx", false));
        assertNull(WorkSessionService.describeTreeChange(a, b));
        assertNull(WorkSessionService.describeTreeChange(a, a));
        assertNull(WorkSessionService.describeTreeChange(null, a));
    }

    @Test
    void newlyAddedAiAssistantDraftSaysGeneratedNotEdited() {
        String s = WorkSessionService.describeChanges(List.of(
                new FileChange("AI Assistant Files/交办/被告答辩状-摘要与风险清单（草稿）.docx", FileChange.Type.ADD)));
        assertEquals("AI 助手生成了《被告答辩状-摘要与风险清单（草稿）》", s);
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> WorkSessionService.describeChanges(List.of(
                new FileChange("AI Assistant Files/Assignments/Defense Summary (Draft).docx", FileChange.Type.ADD))));
        assertEquals("AI Assistant generated \"Defense Summary (Draft)\"", en);
    }

    @Test
    void newlyAddedUserFileSaysAddedNotEdited() {
        String s = WorkSessionService.describeChanges(List.of(
                new FileChange("被告答辩状（虚构）.docx", FileChange.Type.ADD)));
        assertEquals("新增了《被告答辩状（虚构）》", s);
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> WorkSessionService.describeChanges(List.of(
                new FileChange("Defense Brief.docx", FileChange.Type.ADD))));
        assertEquals("Added \"Defense Brief\"", en);
    }
}
