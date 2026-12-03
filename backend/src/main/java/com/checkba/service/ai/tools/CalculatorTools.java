// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;

/**
 * 计算器（dev-board#1922）。模型心算比例与金额会错数量级（2.7137%×0.983% 写成 0.00267%），
 * 用户说「最好用计算器」时模型只能去翻 run_python。纯本地计算，不出网。
 */
@Component
@Slf4j
public class CalculatorTools implements AgentToolComponent {

    @ToolMeta(displayName = "计算器", category = "math", access = ToolMeta.Access.READ)
    @Tool("Exact calculator. Evaluates + - × ÷ and parentheses; numbers may carry %, ‰, 万, 亿 (e.g. "
            + "\"2.7137% × 0.983%\", \"38亿 × 0.0348%\"). Use it for every percentage, ratio or amount you put in an "
            + "answer instead of computing in your head.")
    public String calculate(@P("算式，如 2.7137% × 0.983% 或 38亿 × 0.0348%") String expression) {
        log.info("Tool: calculate called expression='{}'", expression);
        BigDecimal v;
        try {
            v = Arithmetic.evaluate(expression);
        } catch (IllegalArgumentException e) {
            return "错误：无法计算「" + expression + "」：" + e.getMessage();
        }
        String plain = v.round(new MathContext(12)).stripTrailingZeros().toPlainString();
        StringBuilder out = new StringBuilder(expression.trim()).append(" = ").append(plain);
        boolean amount = expression.contains("万") || expression.contains("亿");
        if (!amount && (expression.contains("%") || expression.contains("％") || expression.contains("‰"))) {
            out.append("（即 ").append(Arithmetic.percent(v)).append("）");
        }
        if (amount) {
            out.append("（即 ").append(Arithmetic.format(v, new BigDecimal("10000"), "万")).append("）");
        }
        return out.toString();
    }
}
