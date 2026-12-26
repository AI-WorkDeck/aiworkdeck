// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.service.sensitive.SensitiveTextEngine;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Patterns seen in published company announcements: line breaks, lists, titles. All names are invented (dev-board#2803). */
class SensitivePublishedDocumentsTest {
    private static SensitiveTextEngine engine(String text) {
        var engine = new SensitiveTextEngine(List.of("CHINESE_NAME"), true, List.of(), List.of());
        engine.learn(text);
        return engine;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "公司控股股东周大川先生承诺。其中：周大\\n川持有公司股份。|周大川", "实际控制人：林越\\n林 越  9,120,000 股|林越",
        "经理赵积庆、邢越、潘毅山采\\n取出具警示函措施。|赵积庆、邢越、潘毅山", "董事颜左辉、汪北、汪亮由股东推荐。|颜左辉、汪北、汪亮",
        "董事张五行、孙国立、张方回避表决。|张五行、孙国立、张方", "关联董事蔡进、张红山和严若兰作为关联方回避。|蔡进、张红山、严若兰",
        "公司董事长赵剑山先生主持会议。|赵剑山", "独立董事候选人唐玉山》4.02|唐玉山", "系由自然人季群、丁立共同出资设立。|季群、丁立",
        "监事付培山先生辞职。|付培山", "会议同意徐朝山女士、张博海先生和羿宁先生为候选人。|徐朝山、张博海、羿宁", "会议同意马向\\n飞先生为候选人。|马向飞", "会议同意李越先生、马向飞\\n先生为候选人。|马向飞", "公司拟向关联方黄大山先生和关联方黄山女士承租。|黄大山", "被告付清华未到庭。|付清华", "委托人金华明未按期付款。|金华明", "金华先生主持会议。|金华", "被告：陈李美珍|陈李美珍", "由付强签署本合同。|付强",
        "感谢王芳女士的支持。|王芳", "乙方：陈李美珍\\n身份证号：见附件|陈李美珍", "借款方：王小明明，女，1980年出生|王小明明", "乙方：王小明明（以下简称乙方）|王小明明",
        "甲方：陈李美珍\\n乙方：陈李美珍已收到款项。|陈李美珍", "乙方陈李美珍应于每月5日前支付租金。|陈李美珍", "出租方陈李美珍搬离房屋。|陈李美珍",
        "公司聘请欧阳文先生为顾问。|欧阳文",
        "公司股东张强等承诺。股东：张强|张强", "决定由李越先\\n生代行职责。|李越", "非独立董事：官益山先生。|官益山", "职工董事：於璟女士|於璟", "原告：丘国山|丘国山", "被告：贺有为|贺有为", "被告：闫小山|闫小山", "原告祁山海诉被告涂志山。|祁山海、涂志山", "收到独立董事芮斌先\\n生提交的报告。|芮斌",
        "出租人：黄山\\n公司拟向关联方黄山先生承租房屋。|黄山先"
    })
    void namesInPublishedDocuments(String line, String names) {
        String text = line.replace("\\n", "\n");
        var engine = engine(text);
        String output = engine.apply(text);
        String joined = output.replaceAll("[\\s\\u3000]", "");
        for (String name : names.split("、")) assertFalse(joined.contains(name), name + ": " + output);
        assertEquals(text, SensitiveTextEngine.apply(output, SensitiveTextEngine.restoreEdits(output, engine.recovery())));
    }

    /** A company's short name after 丁方 is listed whole for checking, never in pieces. */
    @org.junit.jupiter.api.Test
    void aShortCompanyNameIsListedWhole() {
        String text = "丁方：华峰华锦\n华峰华锦承诺按期付款。丁方：华峰华锦承诺付款。";
        var engine = engine(text);
        assertEquals(text, engine.apply(text));
        assertEquals(java.util.Set.of("华峰华锦"), engine.namesToCheck());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "股东拥有权益的股份变动。权益变动报告书。维护股东的合法权益。", "上述第（1）、（2）项诉讼请求。", "公司于近日收到传票。", "国籍：中国\n居住地：杭州市",
        "全体股东尤其是中小股东。", "转让方一：某公司\n转让方二：某公司", "公司第五届董事会第十次会议。", "向杭州市临平区人民法院提起诉讼。",
        "公司与康宁机电签署协议。康宁机电承诺按期付款。", "本次权益变动暨关联交易的公告。",
        "同意提名上述人员为公司董事候选人，并提请股东大会选举公\n司独立董事，任期与本届董事会一致，自股东大会审议通过之日起计算。",
        "丁方承诺：丁方一与丁方二按期付款，丁方应配合。", "公司位于山东省东营市。", "主席先生，各位来宾：", "尊敬的张先生：您好。敬请张先生回复。\n此致\n张先生", "致张先生：来函收悉。", "敬请王女士于三日内回复。", "感谢刘女士的支持。",
        "致校长先生。校长办公室。", "市长先生到场。市长办公室。", "大使先生到场。大使馆。", "总统先生到场。总统府。", "本合同不得涂改，涂改无效。", "乙方已付讫首期租金，付清后交付。", "承租人涂料由乙方负责。",
        "货物应冷藏运输。", "被告官兵合同约定。", "晋升、调岗按公司制度执行。", "董事任免由股东会决定。", "签字人：王\n强制执行程序另行启动。", "出租人全国由乙方负责。", "感谢各位先生、女士。尊敬的先生：您好。该名女士已离职。", "占公司总股本的5%。公\n司总股本不变。", "丁方：华峰康锦\n华峰康锦承诺按期付款。", "上述条款符合中国法律。",
        "付款人应按期付款，付清后办理过户。", "董事会审议通过了议案，董事长签字后生效。"
    })
    void wordingOfPublishedDocumentsStays(String text) {
        assertEquals(text, engine(text).apply(text));
    }
}
