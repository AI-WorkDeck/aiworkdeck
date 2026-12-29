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

/** 插件按案卷存在本机的材料：只认这个案卷那一层，不跟随符号链接（dev-board#3020、#3032）。 */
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

    /** 腾讯会议插件的本机会议清单（dev-board#3032）：users/<用户>/projects/<案卷>。 */
    @Test void findsTheMeetingListOfTheCaseUnderEveryUserAndNothingElse() throws Exception {
        Path first = meetings("7", "7"), second = meetings("a b", "7"), assessment = assessment("u1", "p7");
        meetings("7", "70");
        meetings("7", "8");
        meetings("9", "8");
        Files.createDirectories(data.resolve("plugin-data/tencent-meeting/users/11"));
        Files.writeString(data.resolve("plugin-data/tencent-meeting/users/12"), "a file, not a folder");
        assertEquals(Set.of(first, second, assessment), found(7));
        assertEquals(Set.of(), found(11));
    }

    @Test void aLinkOnTheWayToTheMeetingListIsNotFollowed() throws Exception {
        Path elsewhere = Files.createDirectories(data.resolve("elsewhere"));
        Files.createDirectories(elsewhere.resolve("tencent-meeting/users/1/projects/7"));
        String[] layers = {"plugin-data", "tencent-meeting", "users", "1", "projects"};
        for (int link = 0; link < layers.length; link++) {
            Path root = Files.createDirectories(data.resolve("linked-" + link)), at = root, target = elsewhere;
            for (int i = 0; i < link; i++) at = at.resolve(layers[i]);
            for (int i = 1; i <= link; i++) target = target.resolve(layers[i]);
            Files.createDirectories(at);
            Files.createSymbolicLink(at.resolve(layers[link]), target);
            assertEquals(List.of(), PluginCaseFiles.of(root, 7), layers[link]);
        }
    }

    @Test void aLinkInPlaceOfTheMeetingListIsNamedEvenWhenItLeadsNowhere() throws Exception {
        Path link = Files.createDirectories(data.resolve("plugin-data/tencent-meeting/users/1/projects")).resolve("7");
        Files.createSymbolicLink(link, data.resolve("gone"));
        assertEquals(Set.of(link), found(7));
    }

    private Path meetings(String user, String project) throws IOException {
        Path dir = Files.createDirectories(data.resolve("plugin-data/tencent-meeting/users").resolve(user).resolve("projects").resolve(project));
        Files.writeString(dir.resolve("state.json"), "{}");
        return dir;
    }

    private Path assessment(String user, String project) throws IOException {
        Path dir = Files.createDirectories(data.resolve("plugin-data/dpia-workbench").resolve(user).resolve(project));
        Files.writeString(dir.resolve("state.json"), "{}");
        return dir;
    }

    private Set<Path> found(long id) throws IOException { return new HashSet<>(PluginCaseFiles.of(data, id)); }
}
