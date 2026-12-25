// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 原文开关：默认关；只有 java 命令行上的 -D 打得开；打开时启动日志有一行 WARN。每条用真的子进程启动。 */
class EvalTranscriptTest {

    private static final String MARK = "transcript-mark-7319";
    private static final String FLAG = "-Dawd.eval.transcript=true";

    @TempDir
    Path dir;

    /** 子进程入口：起一个最小的 Spring 应用，再在运行中改一次系统属性，然后写一条原文。 */
    public static final class Child {
        public static void main(String[] args) {
            SpringApplication app = new SpringApplication(EvalTranscript.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            var context = app.run(args);
            if (List.of(args).contains("set-at-runtime")) System.setProperty("awd.eval.transcript", "true");
            EvalTranscript.write("answer: {}", MARK);
            System.out.println("child finished");
            context.close();
        }
    }

    private String run(List<String> jvm, Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(jvm);
        cmd.addAll(List.of("-Duser.home=" + dir, "-cp", System.getProperty("java.class.path"), Child.class.getName()));
        Path config = dir.resolve("app.yml");
        if (!Files.exists(config)) Files.writeString(config, "logging: {level: {root: info}}\n");
        cmd.add("--spring.config.location=" + config.toUri());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(dir.resolve("out.txt").toFile());
        List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach(pb.environment()::remove);
        pb.environment().putAll(env);
        Process p = pb.start();
        assertTrue(p.waitFor(90, TimeUnit.SECONDS));
        String out = Files.readString(dir.resolve("out.txt"), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("child finished"), out);
        return out;
    }

    private static void assertOff(String out) {
        assertFalse(out.contains(MARK), out);
        assertFalse(out.contains("For evaluation only"), out);
    }

    @Test
    void offByDefaultEvenAtTraceLevel() throws Exception {
        assertOff(run(List.of(), Map.of(), "--logging.level.root=TRACE"));
    }

    @Test
    void theCommandLineFlagTurnsItOnAndTheStartupLogWarns() throws Exception {
        String out = run(List.of(FLAG), Map.of());
        assertTrue(out.contains(MARK), out);
        assertTrue(out.lines().anyMatch(l -> l.contains("WARN") && l.contains("For evaluation only")), out);
    }

    @Test
    void springPropertyAndConfigFileCannotTurnItOn() throws Exception {
        Files.writeString(dir.resolve("app.yml"), "awd: {eval: {transcript: true}}\n");
        assertOff(run(List.of(), Map.of(), "--awd.eval.transcript=true"));
    }

    @Test
    void environmentVariablesCannotTurnItOn() throws Exception {
        assertOff(run(List.of(), Map.of("AWD_EVAL_TRANSCRIPT", "true", "SPRING_APPLICATION_JSON",
                "{\"awd.eval.transcript\":true}", "JAVA_TOOL_OPTIONS", FLAG)));
        assertOff(run(List.of(), Map.of("JDK_JAVA_OPTIONS", FLAG)));
    }

    @Test
    void settingTheSystemPropertyAtRuntimeCannotTurnItOn() throws Exception {
        assertOff(run(List.of(), Map.of(), "set-at-runtime"));
    }

    /** 三个环境变量能引用文件、能用引号把开关名拆开：只要非空就不开，写法不必逐个认。 */
    @Test
    void indirectFormsInEnvironmentVariablesCannotTurnItOn() throws Exception {
        String file = Files.writeString(dir.resolve("options.txt"), FLAG + "\n").toString();
        String split = "-Dawd.eval.\"transcript\"=true";
        List<Map<String, String>> forms = List.of(Map.of("JDK_JAVA_OPTIONS", "@" + file), Map.of("JDK_JAVA_OPTIONS", split),
                Map.of("JDK_JAVA_OPTIONS", "-XX:VMOptionsFile=" + file), Map.of("JAVA_TOOL_OPTIONS", "-XX:VMOptionsFile=" + file),
                Map.of("_JAVA_OPTIONS", "-XX:VMOptionsFile=" + file), Map.of("JAVA_TOOL_OPTIONS", split), Map.of("_JAVA_OPTIONS", split));
        for (Map<String, String> env : forms) {
            assertOff(run(List.of(), env));
            System.out.println("[transcript off] " + env.toString().replace(dir.toString(), "<dir>"));
        }
        assertOff(run(List.of(FLAG), Map.of("JAVA_TOOL_OPTIONS", "-Xmx256m")));
    }

    @Test
    void conflictingFlagsOnOneCommandLineKeepItOff() throws Exception {
        assertOff(run(List.of(FLAG, "-Dawd.eval.transcript=false"), Map.of()));
        assertOff(run(List.of("-Dawd.eval.transcript=false", FLAG), Map.of()));
        assertOff(run(List.of(FLAG, "-Dawd.eval.transcript"), Map.of()));
    }
}
