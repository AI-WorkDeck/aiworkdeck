// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.platform.PaidServicePrices;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 第一次用到按次收费的法律检索、企业信息时的价格卡（dev-board#2827）：调用之前给价格，点「继续」才调。
 * 停下、存原调用、答复后重放都沿用破坏性确认那一套（{@link DestructiveConfirmation}）；这里只管卡上写什么、答的是什么。
 *
 * <p>第一个选项恒为往下走、第二个恒为不用：手机端按位置回答。问题 id 带站点：两个站点价格不同，同意只算看过的那个。
 */
final class PriceCard {

    enum Answer { CONTINUE, RETRY, NOT_NOW }

    private static final Pattern ID = Pattern.compile("^\\s*<" + AskUserQuestion.ANSWER_TAG + "\\s+id=\"price-([a-z]{1,16})-");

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

    /** 答的那张卡是哪个站点的价格；不是价格卡返回 null。 */
    static String site(String message) {
        Matcher m = ID.matcher(message == null ? "" : message);
        return m.find() ? m.group(1) : null;
    }
}
