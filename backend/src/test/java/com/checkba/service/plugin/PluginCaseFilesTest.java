// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 插件按案卷存在本机的材料：只认这个案卷那一层，不跟随符号链接（dev-board#3020）。 */
class PluginCaseFilesTest {
    @TempDir Path data;

    @Test void findsTheCaseUnderEveryUserAndNothingElse() throws Exception {
        Path first = assessment("u1", "p7"), second = assessment("u22", "p7");
        assessment("u1", "p70");
        assessment("u1", "p8");
        assessment("notes", "p7");
        assessment("u1x", "p7");
        assessment("u01", "p7"); // 插件按用户编号建目录，不会有前导零
        assessment("u0", "p7");
        Files.writeString(data.resolve("plugin-data/dpia-workbench/u5"), "a file, not a folder");
        assertEquals(Set.of(first, second), found(7));
        assertEquals(Set.of(), found(9));
    }

    @Test void withoutThePluginThereIsNothing() throws Exception {
        assertEquals(List.of(), PluginCaseFiles.of(data.resolve("missing"), 7));
        assertEquals(List.of(), PluginCaseFiles.of(data, 7));
    }

    @Test void aLinkOnTheWayIsNotFollowed() throws Exception {
        Path elsewhere = Files.createDirectories(data.resolve("elsewhere"));
        Files.createDirectories(elsewhere.resolve("dpia-workbench/u1/p7"));
        Files.createDirectories(elsewhere.resolve("p7"));

        Path one = Files.createDirectories(data.resolve("one"));
        Files.createSymbolicLink(one.resolve("plugin-data"), elsewhere);
        assertEquals(List.of(), PluginCaseFiles.of(one, 7));

        Path two = Files.createDirectories(data.resolve("two/plugin-data")).getParent();
        Files.createSymbolicLink(two.resolve("plugin-data/dpia-workbench"), elsewhere.resolve("dpia-workbench"));
        assertEquals(List.of(), PluginCaseFiles.of(two, 7));

        Path three = Files.createDirectories(data.resolve("three/plugin-data/dpia-workbench")).getParent().getParent();
        Files.createSymbolicLink(three.resolve("plugin-data/dpia-workbench/u1"), elsewhere);
        assertEquals(List.of(), PluginCaseFiles.of(three, 7));
    }

    @Test void aLinkInPlaceOfTheCaseIsNamedEvenWhenItLeadsNowhere() throws Exception {
        Path link = Files.createDirectories(data.resolve("plugin-data/dpia-workbench/u1")).resolve("p7");
        Files.createSymbolicLink(link, data.resolve("gone"));
        assertEquals(Set.of(link), found(7));
    }

    private Path assessment(String user, String project) throws IOException {
        Path dir = Files.createDirectories(data.resolve("plugin-data/dpia-workbench").resolve(user).resolve(project));
        Files.writeString(dir.resolve("state.json"), "{}");
        return dir;
    }

    private Set<Path> found(long id) throws IOException { return new HashSet<>(PluginCaseFiles.of(data, id)); }
}
