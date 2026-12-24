// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.util.Collection;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * 模型回答与工具参数的原文，只给本机评测（scripts/eval/model-matrix.mjs）对拍用，默认关闭。
 * 只认 java 命令行上的 -Dawd.eval.transcript=true，进程启动时定死：日志级别、Spring 属性、配置文件、环境变量与运行中改系统属性都打不开。
 * JAVA_TOOL_OPTIONS、JDK_JAVA_OPTIONS、_JAVA_OPTIONS 只要有一个非空就不开：它们会并进启动参数，还能引用外部文件，分不清开关从哪来。
 * 同一条命令行写了互相矛盾的值也不开。
 * 打开后原文进后端日志，反馈附带的日志末尾也就会带上，所以只能用在评测环境。
 */
@Component
public class EvalTranscript {

    private static final Logger log = LoggerFactory.getLogger(EvalTranscript.class);
    private static final String FLAG = "awd.eval.transcript";
    private static final boolean ON = enabled(ManagementFactory.getRuntimeMXBean().getInputArguments(), System::getenv);

    static boolean enabled(Collection<String> jvmArgs, UnaryOperator<String> env) {
        List<String> flags = jvmArgs.stream().filter(a -> a.equals("-D" + FLAG) || a.startsWith("-D" + FLAG + "=")).toList();
        return !flags.isEmpty() && flags.stream().allMatch(("-D" + FLAG + "=true")::equals)
                && Stream.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").map(env)
                        .allMatch(value -> value == null || value.isEmpty());
    }

    public static void write(String format, Object... args) {
        if (ON) log.info(format, args);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void announce() {
        if (ON) {
            log.warn("-D{}=true: AI answers and tool arguments are being written to this log in full. For evaluation only; "
                    + "never use with real data. 正在把回答原文写进日志，仅限评测", FLAG);
        }
    }
}
