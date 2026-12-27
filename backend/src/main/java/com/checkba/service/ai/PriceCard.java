// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.platform.PaidServicePrices;

/**
 * 第一次用到按次收费的法律检索、企业信息时的价格卡（dev-board#2827）：调用之前给价格，点「继续」才调。
 * 停下、存原调用、答复后重放都沿用破坏性确认那一套（{@link DestructiveConfirmation}）；这里只管卡上写什么、答的是什么。
 *
 * <p>第一个选项恒为往下走、第二个恒为不用：手机端按位置回答。卡是给哪个账户看的，记在挂起的调用上
 * （{@code PendingCall.payer}）：答的时候已经换了账户或网站，这张卡就作废。
 */
final class PriceCard {

    enum Answer { CONTINUE, RETRY, NOT_NOW }

    private PriceCard() {}

    static AskUserQuestion question(PaidServicePrices prices, PaidServicePrices.Quote quote, String service) {
        String price = prices.priceText(quote, service);
        String text = price == null
                ? PaidServicePrices.serviceName(service) + "\n\n" + PaidServicePrices.text("unavailable")
                : PaidServicePrices.text("listTitle") + "\n\n" + price;
        String options = new cn.hutool.json.JSONArray()
                .put(PaidServicePrices.text(price == null ? "retry" : "go")).put(PaidServicePrices.text("notNow")).toString();
        return AskUserQuestion.of(text, options, false, null,
                "price-" + quote.site() + "-" + AskUserQuestion.newId().substring("ask-".length())).withoutOther();
    }

    static Answer answer(String message) {
        String chosen = DestructiveConfirmation.singleChoice(message);
        if (chosen == null) return Answer.NOT_NOW;
        if (PaidServicePrices.isText("go", chosen)) return Answer.CONTINUE;
        return PaidServicePrices.isText("retry", chosen) ? Answer.RETRY : Answer.NOT_NOW;
    }
}
