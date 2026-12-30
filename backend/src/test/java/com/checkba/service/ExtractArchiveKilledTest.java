// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.CheckbaApplication;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真的把后端进程强行结束（dev-board#3044）：一个项目正写暂存处，另一个已经移到正式位置、还没提交。
 * 再启动后两处都清掉，律师自己的文件都在，库里没有半套登记。
 */
class ExtractArchiveKilledTest {
    @TempDir Path temp;

    @Test void theNextStartClearsWhatAKilledRunLeft() throws Exception {
        for (String matter : List.of("写到一半", "已经移过去")) {
            Files.createDirectories(temp.resolve(matter + "/归档"));
            Files.writeString(temp.resolve(matter + "/归档/律师的.txt"), "律师的");
            try (var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(temp.resolve(matter + "/材料.zip")), StandardCharsets.UTF_8)) {
                for (int i = 0; i < (matter.equals("写到一半") ? 4900 : 20); i++) {
                    out.putNextEntry(new java.util.zip.ZipEntry((i % 2 == 0 ? "" : "附件/") + "协议" + i + ".txt"));
                    out.write(("第" + i + "条").getBytes(StandardCharsets.UTF_8));
                    out.closeEntry();
                }
            }
        }
        Process first = start("unpack");
        try {
            await(first, "ready-to-kill");
            Files.writeString(temp.resolve("已经移过去/材料/律师放进来的.txt"), "律师的");
        } finally {
            first.destroyForcibly().waitFor();
        }
        // 确认真的停在这两处，不然后面什么都没验到
        assertEquals(1, staging("写到一半").size());
        assertTrue(count(staging("写到一半").get(0)) > 100);
        assertEquals(21, count(temp.resolve("已经移过去/材料")));
        assertEquals(2, count(temp.resolve("data/.awd-extract")));

        Process second = start("check");
        try {
            await(second, "checked");
        } finally {
            second.destroyForcibly().waitFor();
        }
        assertEquals(List.of(), staging("写到一半"));
        assertEquals(Set.of("材料.zip", "归档/律师的.txt"), onDisk("写到一半"));
        assertEquals(Set.of("材料.zip", "归档/律师的.txt", "材料/律师放进来的.txt"), onDisk("已经移过去"));
        assertEquals(0, count(temp.resolve("data/.awd-extract")));
        assertEquals(Set.of("材料.zip", "归档/律师的.txt"), Set.copyOf(Files.readAllLines(temp.resolve("写到一半.rows"))));
        assertEquals(Set.of("材料.zip", "归档/律师的.txt", "材料/律师放进来的.txt"), Set.copyOf(Files.readAllLines(temp.resolve("已经移过去.rows"))));
    }

    private Process start(String mode) throws Exception {
        List<String> command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElseThrow(), "-Xmx2g",
                "-Duser.home=" + temp.resolve("home"), "-Djava.io.tmpdir=" + Files.createDirectories(temp.resolve("tmp")), "-Dfile.encoding=UTF-8", "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), Child.class.getName(), mode, temp.toString()));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(temp.resolve(mode + ".log").toFile());
        builder.environment().put("AWD_HOME", temp.resolve("home").toString());
        builder.environment().put("AWD_BACKEND_ACCESS_TOKEN", "synthetic-test-launch");
        return builder.start();
    }

    private void await(Process process, String flag) throws Exception {
        long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(6);
        while (!Files.exists(temp.resolve(flag))) {
            if (!process.isAlive() || System.nanoTime() > until) {
                List<String> log = Files.readAllLines(temp.resolve((flag.equals("checked") ? "check" : "unpack") + ".log"));
                fail("child did not reach " + flag + ", alive=" + process.isAlive() + "\n" + String.join("\n", log.subList(Math.max(0, log.size() - 60), log.size())));
            }
            Thread.sleep(20);
        }
    }

    private List<Path> staging(String matter) throws Exception {
        Path awd = temp.resolve(matter + "/.awd");
        if (!Files.isDirectory(awd)) return List.of();
        try (var list = Files.list(awd)) { return list.filter(p -> p.getFileName().toString().startsWith("extract-")).toList(); }
    }

    private static long count(Path dir) throws Exception {
        if (!Files.exists(dir)) return 0;
        try (var walk = Files.walk(dir)) { return walk.filter(Files::isRegularFile).count(); }
    }

    private Set<String> onDisk(String matter) throws Exception {
        Path root = temp.resolve(matter);
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).map(p -> root.relativize(p).toString().replace(File.separatorChar, '/'))
                    .filter(p -> !p.equals(".awd/tree.json")).collect(Collectors.toSet()); // 产品自己的文件树清单
        }
    }

    /** 被结束的那个后端。 */
    public static class Child {
        public static void main(String[] args) {
            try {
                run(args);
            } catch (Throwable e) { // 不退出的话，测试只会等到超时
                e.printStackTrace();
                Runtime.getRuntime().halt(3);
            }
        }

        private static void run(String[] args) throws Exception {
            Path temp = Path.of(args[1]);
            ConfigurableApplicationContext app = SpringApplication.run(CheckbaApplication.class, "--spring.profiles.active=desktop",
                    "--server.port=0", "--storage.local.root-path=" + temp.resolve("data"));
            LocalProjectService local = app.getBean(LocalProjectService.class);
            ProjectFileRepository files = app.getBean(ProjectFileRepository.class);
            ProjectFileService service = app.getBean(ProjectFileService.class);
            Long user = app.getBean(LocalIdentityService.class).localUserId();
            Map<String, Long> projects = new LinkedHashMap<>();
            for (String matter : List.of("写到一半", "已经移过去")) {
                projects.put(matter, local.openLocalFolder(temp.resolve(matter).toString(), false, matter, null, user).project().getId());
                local.reconcileProject(projects.get(matter));
            }
            if (args[0].equals("check")) {
                for (var each : projects.entrySet()) {
                    Files.write(temp.resolve(each.getKey() + ".rows"), files.findByProjectId(each.getValue()).stream()
                            .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()) && !f.getIsFolder())
                            .map(f -> f.getFilePath().substring(("projects/" + each.getValue() + "/").length())).toList());
                }
                Files.createFile(temp.resolve("checked"));
                Thread.sleep(600_000);
            }
            long moved = projects.get("已经移过去"), half = projects.get("写到一半");
            new TransactionTemplate(app.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
                service.extractArchive(moved, zip(files, moved), user);
                new Thread(() -> service.extractArchive(half, zip(files, half), user)).start();
                try {
                    Path awd = temp.resolve("写到一半/.awd");
                    while (written(awd) < 200) Thread.sleep(5);
                    Files.createFile(temp.resolve("ready-to-kill"));
                    Thread.sleep(600_000);
                } catch (Exception e) { throw new IllegalStateException(e); }
            });
        }

        /** 正在写的那个文件随时会改名，遍历碰上了就再数一次。 */
        private static long written(Path awd) throws Exception {
            try { return count(awd); } catch (java.io.UncheckedIOException | java.nio.file.NoSuchFileException renamed) { return 0; }
        }

        private static long zip(ProjectFileRepository files, long project) {
            return files.findByProjectId(project).stream().filter(f -> f.getName().equals("材料.zip")).map(ProjectFile::getId).findFirst().orElseThrow();
        }
    }
}
