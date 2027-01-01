// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.ai.AgentMode;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.SmartModelRouter;

/** 交办用哪个模型、叫什么名字（dev-board#2817）：交办按确认卡上写的那个模型运行，到点不再重选。 */
public final class AssignmentModels {
    private AssignmentModels() {}

    /**
     * 新交办用哪个模型，<b>只在这里定</b>：手选了具体模型的用手选的；智能 / 自动用该站的高档模型
     * （国际站地区允许时 platform.intl.main-model，否则 deep-model；国内站目录的高档），与提示长短无关。
     * 没有选模型的用对话不选模型时会运行的那个。
     * 协调方 2026-12-26 定的过渡做法：模型对比出结果后要换，只改这一处。
     * 定不出具体模型时返回 null，卡上不写，确认时照旧用当时的模型。
     */
    public static AskUserQuestion.CardModel forCard(String requestedModelId, ChatModelFactory models) {
        String id = null;
        try {
            // 本地模型没有平台目录，也没有高档：写实际会运行的那个
            id = SmartModelRouter.isAutoModel(requestedModelId) && models.usesProviderCatalog()
                    ? deepModel(models)
                    : (requestedModelId == null || requestedModelId.isBlank()) && models.usesProviderCatalog()
                    ? models.resolveMainModel() : models.resolveEffectiveModelId(requestedModelId);
        } catch (RuntimeException unavailable) {
            // 模型目录一时读不到：手选的照写；智能的定不出来
        }
        if (id == null || id.isBlank()) id = requestedModelId;
        return concrete(id) ? new AskUserQuestion.CardModel(id, nameOf(id, models)) : null;
    }

    /** 智能路由高档会选的那个：计划模式恒为高档，再按该站目录换成实际提供的。 */
    private static String deepModel(ChatModelFactory models) {
        return models.adaptPlatformRoute(new SmartModelRouter().route(SmartModelRouter.AUTO_MODEL_ID, "", AgentMode.PLAN,
                null, null, null, AllowedModels.Region.INTERNATIONAL,
                !models.isDomesticPlatform()), false).effectiveModelId();
    }

    /** 实际会运行的那个模型在目录里的显示名，不联网；目录里没有就是编号本身。auto 与空（没有指定具体模型）返回 null。 */
    public static String nameOf(String modelId, ChatModelFactory models) {
        if (!concrete(modelId)) return null;
        String name = models == null ? null : models.knownModelName(modelId);
        return name == null || name.isBlank() ? modelId : name;
    }

    private static boolean concrete(String modelId) {
        return modelId != null && !modelId.isBlank() && !SmartModelRouter.isAutoModel(modelId);
    }
}
