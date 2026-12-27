// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.service.sensitive.SensitiveTextEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Ordinary contract wording is neither a name nor an address, and real names and addresses in the
 * same sentences stay hidden (dev-board#2799, #2800). All sentences are invented.
 */
class SensitiveContractWordingTest {
    private static SensitiveTextEngine engine() {
        return new SensitiveTextEngine(List.of("CHINESE_NAME", "ADDRESS"), true, List.of(), List.of());
    }

    private static void unchanged(String text) {
        var engine = engine();
        engine.learn(text);
        assertEquals(text, engine.apply(text));
    }

    private static void hides(String text, String value) {
        var engine = engine();
        engine.learn(text);
        String output = engine.apply(text);
        assertFalse(output.contains(value), output);
        assertTrue(engine.recovery().containsValue(value), engine.recovery().toString());
        assertEquals(text, SensitiveTextEngine.apply(output, SensitiveTextEngine.restoreEdits(output, engine.recovery())));
    }

    static Stream<String> obligations() {
        return Stream.of("乙方", "被告", "负责人", "股东", "收到通知后，").flatMap(party -> Stream.of("应", "须")
                .flatMap(modal -> Stream.of(
                        "自收到定金之日起90日内交货。", "自签订本合同之日起30日内提交方案。", "自其收到通知之日起答复。",
                        "按约支付租金。", "按时支付租金。", "按期支付货款。", "按月支付租金。", "按季支付租金。", "按年支付租金。",
                        "及时支付货款。", "及时、足额支付货款。", "按时、足额支付工资。", "立即支付欠款。", "全额支付租金。",
                        "足额支付保证金。", "一次性支付价款。", "分期支付价款。", "分两期支付价款。", "另行支付运费。",
                        "书面确认收货。", "书面同意转租。", "提前支付押金。", "先支付预付款。", "再支付尾款。", "即支付违约金。",
                        "每月支付租金。", "每年支付许可费。", "对提交的资料负责。", "对签署文件的真实性负责。", "以支付宝付款。",
                        "从收到通知之日起计算工期。", "依约支付货款。", "如期支付货款。", "如实陈述事实。", "如约支付货款。",
                        "主动申请验收。", "自行负责保管。", "自费参加培训。", "亲自签署授权书。", "单独支付安装费。",
                        "共同承担连带责任。", "同时提交发票。", "继续支付租金。", "重新提交方案。", "当场签收货物。",
                        "当面签收货物。", "优先支付工程款。", "逐月支付利息。", "逐笔确认。", "随时提交进度报告。",
                        "准时参加会议。", "积极参加调解。", "派人签收货物。", "派员参加验收。", "代为支付税费。",
                        "协助申请许可证。", "配合提交资料。", "连带支付。", "双倍支付定金。", "向对方支付违约金。",
                        "向其支付违约金。", "于当日支付货款。", "于每月支付租金。", "对律师费负责。", "向甲方支付货款。",
                        "于签署后提交。", "将货物交付甲方。", "为提交的资料负责。", "在签署和生效后提交。")
                        .map(rest -> party + modal + rest)));
    }

    @ParameterizedTest
    @MethodSource("obligations")
    void obligationsAreNotNames(String text) {
        unchanged(text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "乙方曾书面确认收到货物。", "乙方曾口头同意。", "乙方曾多次支付货款。", "乙方曾经支付货款。",
        "乙方能够支付货款。", "乙方于当日支付货款。", "乙方于每月支付租金。", "乙方向对方支付违约金。", "乙方向买方支付货款。", "乙方能按时支付。", "乙方从未收到货物。", "乙方全额支付货款后，所有权转移。",
        "乙方全部支付货款后，所有权转移。", "乙方单方申请解除合同。", "乙方单独签署的文件无效。", "乙方明确表示不履行合同。",
        "违约的，双倍支付定金。",
        "乙方应及时提交申请。", "乙方未及时支付收到的货款。", "请甲方及时签署委托书。", "联系人：乙方应及时支付、提交。"
    })
    void statementsAreNotNames(String text) {
        unchanged(text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "乙方应在收到定金后90日内将设备运抵甲方厂区。", "乙方应在收到定金后90日内将设备运抵甲方厂区",
        "乙方应在收到定金后90日内交付至甲方厂区。", "收到定金后90日内将设备运抵甲方厂区。",
        "在收到定金后九十日内将设备运抵甲方厂区。", "在收到定金后三个月内将设备运抵甲方厂区。",
        "自收到定金之日起90日内将设备运抵甲方厂区。", "乙方应在90日内将设备送至甲方厂区。",
        "乙方应在2026年3月1日前将100吨钢材运至甲方厂区。", "乙方应在3月1号前将钢材运至甲方厂区。",
        "乙方须于2026年12月31日前将货物运抵买方仓库所在地区。",
        "在合同生效后15日内将样品送至甲方小区。", "在收到货款后5日内发往甲方指定的物流园区。",
        "乙方应在每月5日前将废料清理出园区。", "在30天内修复道路。", "在3日内疏通楼道。", "在2个月内完成小区道路。",
        "在十日内拆除违建并恢复通道。", "在验收合格后10日内移交物业服务中心。", "在一个工作日内答复客户服务中心。",
        "在三个月内将账户迁移到新的数据中心。", "在10日内将车辆停放至指定停车区。", "在24小时内赶到甲方园区。",
        "在收到款项后一次性将全部资料移交给甲方服务中心。", "甲方应在开工前7日提供施工区。",
        "第2批设备运抵甲方厂区。", "收到定金后90日内由乙方将设备运抵甲方厂区。",
        "乙方应在收到定金后90日内将设备运抵甲方厂区，并在到货后30日内完成安装。",
        "乙方应在收到定金后90日内将设备运至甲方住所地厂区，并在到货后30日内完成安装。", "共3批货物分别运抵甲方厂区。", "每周清扫3次小区。", "每年2次检查厂区消防通道。",
        "在第2阶段完成厂区道路。", "离职后2年内不得在本市从事同类业务。", "3年内乙方不得在该县从事同类业务。",
        "乙方应在3日内将货物运至本县。", "乙方应在30日内迁出本市。", "乙方须在5日内到达所在市。", "两年内不得在各地市从事同类业务。",
        "在2年内不得跨市经营。", "离职后2年内不得在同一市从事同类业务。", "乙方应在3日内将货物运至该镇。", "乙方应在2个月内完成所在城镇的施工。", "在2年内业务须覆盖全县。", "乙方应在10日内离开本市。", "乙方应在3日内将货物运至周边城镇。", "乙方应在3日内将货物运至甲方指定的市。", "乙方将3台设备发往甲方厂区。", "卖方将5吨钢材运往甲方园区。", "乙方将2批货物送到施工区。", "自2026年1月1日起三年内不得在该地区从事同类业务。"
    })
    void timeLimitsAndQuantitiesAreNotAddresses(String text) {
        unchanged(text);
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> deliveries() {
        return Stream.of("北京市朝阳区建国路88号", "广东省深圳市南山区科技南路18号A座1201室", "成都市武侯区锦华路28号", "江苏省苏州市吴中区吴淞路18号厂区", "幸福路8号2幢301室",
                        "三天竺路8号", "五月花路18号", "将军路9号", "八一路12号", "至善路6号")
                .flatMap(address -> Stream.of("乙方应在收到定金后90日内将设备运抵%s。", "乙方应在收到定金后90日内将设备送至%s。",
                        "乙方应在2026年3月1日前将100吨钢材运至%s。", "在合同生效后三个月内将样品寄至%s。",
                        "收到定金后九十日内将设备交付至%s。", "乙方应在3日内搬迁至%s。", "公司位于%s。", "本公司在%s办公。", "%s")
                        .map(t -> org.junit.jupiter.params.provider.Arguments.of(t.formatted(address), address)));
    }

    @ParameterizedTest
    @MethodSource("deliveries")
    void addressesAfterATimeLimitStayHidden(String text, String address) {
        hides(text, address);
    }

    @ParameterizedTest
    @ValueSource(strings = {"将设备在签约后3日内装到幸福路8号厂区。", "在幸福路8号自签约后3日内移交二期小区。",
            "乙方在收到定金后90日内把货物卸在幸福路8号园区。", "在签约后90日内完成幸福路8号厂区。",
            "在3日内从幸福路8号运至甲方厂区。", "在3日内从幸福路8号迁至二期园区。",
            "幸福路8号自签约后3日内移交二期小区。"})
    void addressesInLongerPhrasesStayHidden(String text) {
        var engine = engine();
        engine.learn(text);
        assertFalse(engine.apply(text).contains("幸福路8号"), engine.apply(text));
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> placesWithoutANumber() {
        return Stream.of("深圳市南山区粤海街道", "杭州市西湖区留下街道", "苏州市吴中区木渎镇", "深圳市南山区科技南路", "海淀区中关村", "吴中区", "木渎镇",
                        "科技南路", "江苏省昆山市", "桐庐县富春江镇", "高新区", "大同区", "同安区", "外冈镇", "道外区", "高城镇", "万全区", "二七区", "边城镇", "苏州工业园区", "宁波北仑港区", "大望村", "长安街", "自在路")
                .flatMap(place -> Stream.of("乙方将3台设备发往%s。", "乙方将2批货物寄往%s。", "卖方将5吨钢材运往%s。", "乙方应在30日内将3台设备发往%s。",
                        "乙方将3台设备送到%s。", "乙方将3台设备交付到%s。", "第2批设备安装于%s。", "3批货物存放于%s。", "乙方应在3日内从%s运至甲方厂区。",
                        "乙方应在3日内将货物从%s运至甲方厂区。", "在一个工作日内将样品卸在%s。", "乙方应在收到定金后90日内将设备运抵%s。")
                        .map(t -> org.junit.jupiter.params.provider.Arguments.of(t.formatted(place), place)));
    }

    @ParameterizedTest
    @MethodSource("placesWithoutANumber")
    void placesWithoutANumberStayHiddenAsBefore(String text, String place) {
        var engine = engine();
        engine.learn(text);
        assertFalse(engine.apply(text).contains(place), engine.apply(text));
    }

    @Test
    void aPlaceOfDepartureStaysHidden() {
        var engine = engine();
        assertFalse(engine.apply("乙方从江苏省昆山市运至甲方厂区。").contains("昆山"));
        assertFalse(engine.apply("乙方应在3日内从会同县运至甲方厂区。").contains("会同"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"在3日内从阳光花园三期公寓运至甲方厂区。", "在3日内从阳光花园一街运至甲方厂区。", "在3日内将设备从阳光花园三期运至甲方厂区。", "阳光花园三期公寓自签约后3日内移交二期小区。"})
    void placesBeforeOrBesideATimeLimitStayHidden(String text) {
        var engine = engine();
        engine.learn(text);
        assertFalse(engine.apply(text).contains("阳光花园"), engine.apply(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"在收到定金后90日内将设备运抵百家湖花园。", "第2批货物运抵百家湖花园。", "在3日内将设备从百家湖花园运至甲方厂区。"})
    void namedPlacesWithoutANumberStayHiddenAsBefore(String text) {
        var engine = engine();
        engine.learn(text);
        assertFalse(engine.apply(text).contains("百家湖"), engine.apply(text));
    }

    /** 应自在 loses at least its first two characters, as before: 在 cannot end a recognized name. */
    @ParameterizedTest
    @ValueSource(strings = {"联系人：应自在。", "乙方应自在，男，1980年出生。"})
    void aNameThatStartsLikeWordingIsStillFound(String text) {
        var engine = engine();
        engine.learn(text);
        assertFalse(engine.apply(text).contains("应自"), engine.apply(text));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "乙方应自强收到定金。|应自强", "由应小明支付货款。|应小明", "被告应建国提交答辩状。|应建国",
        "由应志远签署本合同。|应志远", "应采儿女士已签收。|应采儿", "原告应明诉被告李四。|应明", "联系人：应先。|应先", "应先的证言已收到。|应先", "原告应先诉被告李四。|应先", "乙方：应明|应明",
        "姓名：应及时。|应及时", "应先女士确认收到。|应先", "被告应先，男，1990年出生。|应先", "委托人应先先生表示同意。|应先",
        "原告应全，1988年出生。|应全", "出席人员：应自立、李四。|应自立", "应先|应先", "经办人：应即|应即", "原告于每日诉被告李四。|李四", "原告于月收到通知。|于月", "由向其然支付货款。|向其然",
        "乙方曾志远收到货款。|曾志远", "被告曾明确，男，1990年出生。|曾明确", "联系人：曾书面。|曾书面",
        "由曾强支付货款。|曾强", "证人曾先作证。|曾先", "负责人全志强签署本合同。|全志强", "请联系单独秀律师。|单独秀",
        "由单晓光签署本合同。|单晓光", "委托人方可签署本合同。|方可", "原告从文提交证据。|从文", "由李四及时文签署本合同。|时文", "由时小明提交材料。|时小明",
        "乙方明小红确认收货。|明小红", "姓名：单方。|单方", "乙方应按约由李小红支付租金。|李小红",
        "乙方应自收到定金之日起将设备交给王建国。|王建国"
    })
    void realNamesStayHidden(String text, String name) {
        hides(text, name);
    }
}
