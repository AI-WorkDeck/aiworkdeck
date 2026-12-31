// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BidLeadNormalizerTest {

    @Test
    void normalizesQccStructuredSearchEnvelopeInto15FieldLeadRecordsWithNoCursor() {
        String payload = """
                {
                  "查询摘要": {
                    "命中总数": 15314,
                    "结果说明": "共检索到 15314 条标讯，已返回前 20 条，如需更多请收窄筛选条件后重试。"
                  },
                  "标讯列表": [
                    {
                      "标讯ID": "f79ace25be82ae30f5ddc354ffb16a67",
                      "标题": "广州市番禺区信访局采购2027年法律咨询服务招标预告",
                      "信息类型": "招标公告",
                      "公告子状态": "预告",
                      "招采方式": "",
                      "招采类型": "服务",
                      "省市区": "广东省-广州市-番禺区",
                      "招采单位": [{"企业ID": "eid1.dynamic88charhandle", "企业名称": "广州市番禺区信访局"}],
                      "代理单位": [],
                      "标讯行业分类": ["服务采购"],
                      "预算金额（元）": "120000",
                      "发布时间": "2026-12-28 19:41:55",
                      "投标截止时间": "",
                      "相关产品": ["其他法律服务"]
                    }
                  ]
                }
                """;

        BidLeadSearchResult result = BidLeadNormalizer.normalizeSearch(payload, "platform-gateway:qichacha");

        assertFalse(result.rawFallback());
        assertEquals(15314, result.total());
        assertNull(result.nextCursor(), "live QCC search_tenders has no cursor");
        assertTrue(result.summary().contains("15314"));
        assertEquals("platform-gateway:qichacha", result.provider());
        assertEquals(1, result.leads().size());

        LeadRecord lead = result.leads().get(0);
        assertEquals("f79ace25be82ae30f5ddc354ffb16a67", lead.leadId());
        assertEquals("广州市番禺区信访局采购2027年法律咨询服务招标预告", lead.title());
        assertEquals("广州市番禺区信访局", lead.buyer());
        assertEquals("", lead.agency());
        assertEquals("广东省-广州市-番禺区", lead.region());
        assertEquals("服务采购", lead.industry());
        assertEquals("120000", lead.budget());
        assertEquals("2026-12-28 19:41:55", lead.publishDate());
        assertEquals("", lead.deadline());
        assertEquals("招标公告 · 预告", lead.announcementType());
        assertEquals("其他法律服务", lead.summary());
        assertEquals("", lead.fullText());
        assertEquals("", lead.sourceUrl());
        assertEquals(List.of(), lead.attachments());
        assertEquals("platform-gateway:qichacha", lead.sourceProvider());
    }

    @Test
    void normalizesLiveSixSectionNestedDetailPayloadAndTimelinePriority() {
        // Exact sanitized 6-section shape verified live in Phase 0B (TENDER-GATEWAY-SPEC.md §4.3)
        String liveSixSection = """
                {
                  "基本信息": {
                    "标讯ID": "f79ace25be82ae30f5ddc354ffb16a67",
                    "标题": "广州市番禺区信访局采购2027年法律咨询服务招标预告",
                    "信息类型": "招标公告",
                    "公告子状态": "预告",
                    "招采方式": "公开招标",
                    "招采类型": "服务",
                    "行业分类": ["服务采购"],
                    "省市区": "广东省-广州市-番禺区",
                    "项目编号": "440113-2026-07380",
                    "发布时间": "2026-12-28 19:41:55"
                  },
                  "金额信息": {
                    "预算金额（元）": "120000",
                    "中标金额（元）": ""
                  },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-05 17:00:00",
                    "报名截止时间": "2027-01-06 17:00:00",
                    "投标截止时间": "",
                    "开标时间": "2027-01-12 09:30:00",
                    "合同开始时间": "",
                    "合同截止时间": ""
                  },
                  "参与单位": {
                    "招采单位": [{"企业ID": "eid1.ephemeral-handle-must-not-be-cached", "企业名称": "广州市番禺区信访局"}],
                    "代理单位": [{"企业ID": "eid1.agency-handle", "企业名称": "广东某招标代理有限公司"}],
                    "中标单位": []
                  },
                  "联系人": [{"姓名": "张*", "电话": "13800138000"}],
                  "正文": {
                    "正文内容": "一、采购人：广州市番禺区信访局 二、采购计划编号：440113-2026-07380 三、采购预算金额（元）：120000.00",
                    "正文类型": "text"
                  }
                }
                """;

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(liveSixSection, "f79ace25be82ae30f5ddc354ffb16a67", "platform-gateway:qichacha");
        assertEquals("f79ace25be82ae30f5ddc354ffb16a67", detail.leadId());
        assertEquals("广州市番禺区信访局采购2027年法律咨询服务招标预告", detail.title());
        assertEquals("广州市番禺区信访局", detail.buyer());
        assertEquals("广东某招标代理有限公司", detail.agency());
        assertEquals("广东省-广州市-番禺区", detail.region());
        assertEquals("服务采购", detail.industry());
        assertEquals("120000", detail.budget());
        assertEquals("2026-12-28 19:41:55", detail.publishDate());
        assertEquals("2027-01-12 09:30:00", detail.deadline(), "must fall back to 开标时间 when 投标截止时间 is blank");
        assertEquals("招标公告 · 预告 · 公开招标", detail.announcementType());
        assertTrue(detail.fullText().contains("440113-2026-07380"));
        assertFalse(detail.fullText().startsWith("{"), "must extract 正文.正文内容, not dump raw JSON");
        assertFalse(detail.fullText().contains("13800138000"), "contact phone must not be mixed into fullText");
        assertFalse(detail.buyer().contains("eid1."), "dynamic 企业ID must never leak into buyer");
        assertEquals("", detail.sourceUrl());
        assertEquals(List.of(), detail.attachments());
        assertEquals("platform-gateway:qichacha", detail.sourceProvider());
    }

    @Test
    void normalizesLegacyFlatDetailAndSanitizesUnsafeUrls() {
        String payload = """
                {
                  "data": {
                    "标讯ID": "lead-99",
                    "标题": "专项法律尽职调查招标公告",
                    "采购人": "某市城投集团",
                    "代理机构": "某咨询公司",
                    "地区": "江苏省苏州市",
                    "行业": "服务采购",
                    "预算金额": "120万元",
                    "发布日期": "2026-12-26",
                    "投标截止时间": "2027-01-20",
                    "公告类型": "公开招标",
                    "正文": "一、项目概况：开展并购尽职调查。二、资格要求：具有律师事务所执业许可证。",
                    "原文链接": "http://insecure.gov.cn/notice/99",
                    "附件列表": [
                      {"name": "招标文件.pdf", "url": "https://example.gov.cn/files/rfp.pdf"},
                      {"name": "明文附件.pdf", "url": "http://example.gov.cn/files/http-only.pdf"},
                      {"name": "恶意链接", "url": "file:///etc/passwd"},
                      {"name": "脚本链接", "url": "javascript:alert(1)"},
                      {"name": "含凭据链接", "url": "https://user:pass@example.gov.cn/secret.pdf"}
                    ]
                  }
                }
                """;

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(payload, "lead-99", "platform-gateway:qichacha");
        assertEquals("lead-99", detail.leadId());
        assertEquals("某市城投集团", detail.buyer());
        assertEquals("某咨询公司", detail.agency());
        assertTrue(detail.fullText().contains("律师事务所执业许可证"));
        assertFalse(detail.summary().isEmpty());
        assertEquals("", detail.sourceUrl(), "http:// URL must be stripped under HTTPS-only contract");
        assertEquals(1, detail.attachments().size(), "http://, file://, javascript: and credentialed URLs must be stripped");
        assertEquals("招标文件.pdf", detail.attachments().get(0).name());
        assertEquals("https://example.gov.cn/files/rfp.pdf", detail.attachments().get(0).url());
    }

    @Test
    void proseFallbackRejectsHttpAndExtractsOnlyHttpsUrls() {
        String httpOnly = """
                # 某市法务采购公告
                原公告链接：http://insecure.ccgp.gov.cn/notice/111
                """;
        LeadRecord httpDetail = BidLeadNormalizer.normalizeDetail(httpOnly, "id-http-only", "platform-gateway:qichacha");
        assertEquals("", httpDetail.sourceUrl(), "http:// in fallback prose must be rejected");

        String mixed = """
                # 某市法务采购公告
                旧地址：http://insecure.ccgp.gov.cn/notice/111
                安全地址：https://www.ccgp.gov.cn/notice/222
                """;
        LeadRecord mixedDetail = BidLeadNormalizer.normalizeDetail(mixed, "id-mixed", "platform-gateway:qichacha");
        assertEquals("https://www.ccgp.gov.cn/notice/222", mixedDetail.sourceUrl());
    }

    @Test
    void fallsBackGracefullyForRawMarkdownAndPlainTextPayloads() {
        String markdown = """
                # 武汉市智慧城市常年法律顾问公开招标
                招标人：武汉某投资集团
                预算：60万元
                原公告链接：https://www.ccgp.gov.cn/notice/888
                资格要求：具备有效律所执业许可证及近三年国企服务业绩。
                """;

        BidLeadSearchResult search = BidLeadNormalizer.normalizeSearch(markdown, "platform-gateway:qichacha");
        assertTrue(search.rawFallback());
        assertEquals(1, search.leads().size());
        assertEquals("武汉市智慧城市常年法律顾问公开招标", search.leads().get(0).title());
        assertTrue(search.leads().get(0).fullText().contains("国企服务业绩"));
        assertEquals("platform-gateway:qichacha", search.leads().get(0).sourceProvider());

        LeadRecord detail = BidLeadNormalizer.normalizeDetail(markdown, "id-raw-1", "platform-gateway:qichacha");
        assertEquals("id-raw-1", detail.leadId());
        assertEquals("武汉市智慧城市常年法律顾问公开招标", detail.title());
        assertEquals("https://www.ccgp.gov.cn/notice/888", detail.sourceUrl());
        assertTrue(detail.fullText().contains("预算：60万元"));
    }

    @Test
    void deadlineUsesFourBiddingStagesOnlyAndNeverTreatsContractDatesAsBidDeadline() {
        String bidCutoffWins = """
                {
                  "基本信息": { "标讯ID": "t-1", "标题": "测试1" },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-01",
                    "报名截止时间": "2027-01-02",
                    "开标时间": "2027-01-03",
                    "投标截止时间": "2027-01-04",
                    "合同开始时间": "2027-02-01",
                    "合同截止时间": "2028-02-01"
                  },
                  "正文": { "正文内容": "正文", "正文类型": "text" }
                }
                """;
        assertEquals("2027-01-04", BidLeadNormalizer.normalizeDetail(bidCutoffWins, "t-1", "platform-gateway:qichacha").deadline());

        String registrationFallback = """
                {
                  "基本信息": { "标讯ID": "t-2", "标题": "测试2" },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-01",
                    "报名截止时间": "2027-01-02",
                    "开标时间": "",
                    "投标截止时间": ""
                  },
                  "正文": { "正文内容": "正文", "正文类型": "text" }
                }
                """;
        assertEquals("2027-01-02", BidLeadNormalizer.normalizeDetail(registrationFallback, "t-2", "platform-gateway:qichacha").deadline());

        String docFetchFallback = """
                {
                  "基本信息": { "标讯ID": "t-3", "标题": "测试3" },
                  "时间节点": {
                    "标书获取截止时间": "2027-01-01",
                    "报名截止时间": "",
                    "开标时间": "",
                    "投标截止时间": ""
                  },
                  "正文": { "正文内容": "正文", "正文类型": "text" }
                }
                """;
        assertEquals("2027-01-01", BidLeadNormalizer.normalizeDetail(docFetchFallback, "t-3", "platform-gateway:qichacha").deadline());

        // Minor-1 ruling: when ONLY contract execution dates are present, deadline MUST remain empty.
        String contractDatesOnly = """
                {
                  "基本信息": { "标讯ID": "t-4", "标题": "合同验收公告" },
                  "时间节点": {
                    "标书获取截止时间": "",
                    "报名截止时间": "",
                    "开标时间": "",
                    "投标截止时间": "",
                    "合同开始时间": "2027-03-01",
                    "合同截止时间": "2028-03-01"
                  },
                  "正文": { "正文内容": "合同公告正文", "正文类型": "text" }
                }
                """;
        assertEquals("", BidLeadNormalizer.normalizeDetail(contractDatesOnly, "t-4", "platform-gateway:qichacha").deadline(),
                "合同开始时间 / 合同截止时间 must NEVER be treated as bid submission deadline");
    }

    private static final List<String> CONTACT_DETAILS = List.of(
            "张三", "李四光", "王老师", "赵先生", "欧阳女士", "钱多多", "孙经理",
            "13800138000", "139 0013 9000", "020-87654321", "(010)66668888", "87651234", "400-820-8820", "0755 8888 6666",
            "zhang.san@example.gov.cn", "wx_zhang2026");

    private static final String BODY_WITH_CONTACTS = """
            一、项目编号：440113-2026-07380，预算金额120000.00元，投标截止时间2027-01-15 09:30。
            统一社会信用代码：91440101MA5CXXXX13。项目负责人：须具有十年以上执业经验。
            二、采购人联系方式
            采购人：广州市番禺区信访局  地址：番禺区某某路13号
            联系人：张三 联系电话：020-87654321 手机：13800138000
            项目联系人：李四光、王老师  电 话：(010)66668888转8021
            联系方式：赵先生 139 0013 9000
            代理机构联系人及电话：欧阳女士，400-820-8820
            | 联系人 | 钱多多 | 0755 8888 6666 |
            监督电话：87651234（孙经理）
            邮箱：zhang.san@example.gov.cn 微信号：wx_zhang2026
            三、评分标准：类似业绩每个5分，最高20分。
            """;

    private static void assertNoContactDetails(String text) {
        for (String detail : CONTACT_DETAILS) assertFalse(text.contains(detail), detail + " 还在：" + text);
    }

    @Test
    void contactNamesPhonesAndEmailsNeverLeaveTheNormalizer() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        String sixSection = json.writeValueAsString(java.util.Map.of(
                "基本信息", java.util.Map.of("标讯ID", "L1", "标题", "法律顾问", "摘要", "联系人：张三 13800138000"),
                "联系人", List.of(java.util.Map.of("姓名", "张三", "电话", "13800138000")),
                "正文", java.util.Map.of("正文内容", BODY_WITH_CONTACTS)));
        String flat = json.writeValueAsString(java.util.Map.of("标讯ID", "L1", "标题", "法律顾问", "公告正文", BODY_WITH_CONTACTS));

        for (String payload : List.of(sixSection, flat, BODY_WITH_CONTACTS)) {
            LeadRecord detail = BidLeadNormalizer.normalizeDetail(payload, "L1", "p");
            assertNoContactDetails(detail.toString());
            for (String kept : List.of("440113-2026-07380", "120000.00元", "2027-01-15 09:30", "91440101MA5CXXXX13",
                    "项目负责人：须具有十年以上执业经验", "采购人：广州市番禺区信访局", "某某路13号", "类似业绩每个5分，最高20分"))
                assertTrue(detail.fullText().contains(kept), kept + " 被误删：" + detail.fullText());
        }
        assertNoContactDetails(BidLeadNormalizer.normalizeSearch(BODY_WITH_CONTACTS, "p").toString());
        assertNoContactDetails(BidLeadNormalizer.normalizeSearch("{\"标讯列表\":[" + flat + "]}", "p").toString());
    }

    @Test
    void contactScrubbingStaysFastOnHostileText() {
        String hostile = "联系人：" + "张".repeat(60_000) + "1".repeat(30_000) + "a.".repeat(15_000);
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> BidLeadNormalizer.normalizeDetail(hostile, "L1", "p"));
    }

    @Test
    void detailWithoutAnnouncementBodyLeavesTheBodyEmpty() {
        LeadRecord detail = BidLeadNormalizer.normalizeDetail(
                "{\"标讯ID\":\"L1\",\"标题\":\"法律顾问\",\"联系人\":[{\"姓名\":\"张三\",\"电话\":\"13800138000\"}]}", "L1", "p");
        assertEquals("", detail.fullText());
        assertFalse(detail.toString().contains("13800138000"));
    }

    @Test
    void budgetUnitIsReportedOnlyWhenTheSourceNamesIt() {
        assertEquals("元", BidLeadNormalizer.normalizeDetail(
                "{\"基本信息\":{\"标讯ID\":\"L1\"},\"金额信息\":{\"预算金额（元）\":\"500000\"},\"正文\":{\"正文内容\":\"x\"}}", "L1", "p").budgetUnit());
        assertEquals("", BidLeadNormalizer.normalizeDetail(
                "{\"标讯ID\":\"L1\",\"标题\":\"T\",\"预算金额\":\"500000\"}", "L1", "p").budgetUnit());
    }

    @Test
    void ordinaryTenderWordingIsKept() {
        for (String text : List.of(
                "招标编号：0733-22625118，采购编号 0811-23450198",
                "联系人：见公告第八条。采购需求：提供常年法律顾问服务。",
                "联系方式\n1.采购人信息\n名称：某某公司",
                "三、服务期限：自2027年1月1日起至2028年12月31日止，每日0900-1730值班。",
                "预算500000元，最高限价480000元；业绩须为2023-01-01以后签订。",
                "银行账号：6222021234567890123，保证金20000元",
                "响应文件须写明项目负责人、团队律师的姓名、执业证号和联系方式。"))
            assertEquals(text, BidLeadContactScrubber.scrub(text));
        assertEquals("联系人：" + BidLeadContactScrubber.MARK + "\n采购方式：竞争性磋商",
                BidLeadContactScrubber.scrub("联系人：张 三\n采购方式：竞争性磋商"));
    }

    @Test
    void contactsInTheFormatsRealNoticesUseAreRemoved() {
        java.util.Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("联系人：张三，李四", "张三 李四");
        cases.put("联系人：张三 李四\n采购方式：公开招标", "张三 李四");
        cases.put("联系电话：87651234/87651235", "87651234 87651235");
        cases.put("联系电话：87651234、87651235，87651236", "87651234 87651235 87651236");
        cases.put("3.项目联系方式\n姓 名：王五\n电 话：13800138000", "王五 13800138000");
        cases.put("手机：138—0013—8000", "138—0013—8000");
        cases.put("王五 138–0013–8000", "王五 0013");
        cases.put("请拨打 400 820 8820 咨询", "820");
        cases.put("采购人代表：赵六（手机：13800138000）", "赵六 13800138000");
        cases.put("采购人代表：赵六", "赵六");
        cases.put("项目负责人：赵六，电话：0751-8765432", "赵六 8765432");
        cases.put("联系人：Alice Wang", "Alice Wang");
        cases.put("项目联系人(姓名)：孙七", "孙七");
        cases.forEach((text, gone) -> {
            String out = BidLeadContactScrubber.scrub(text);
            for (String detail : gone.split(" ")) assertFalse(out.contains(detail), detail + " 还在：" + out);
        });
        for (String kept : List.of("联系人：\n职 务：\n地 址：韶关市", "姓名：\n职务：主任", "联系人：张三，法定代表人：见公告".replace("张三，", ""),
                "采购人：韶关市司法局（地址：某某路）", "预算 400 万元，工期 820 天"))
            assertEquals(kept, BidLeadContactScrubber.scrub(kept));
        assertTrue(BidLeadContactScrubber.scrub("采购人：韶关司法局（电话：0751-8765432）").contains("韶关司法局"));
        assertTrue(BidLeadContactScrubber.scrub("联系人：张三，法定代表人：见公告").contains("法定代表人：见公告"));
    }

    @Test
    void numbersAreRemovedFromTitleBuyerAgencyAndAttachmentNamesButNamesOfOrganisationsStay() throws Exception {
        String sixSection = """
                {"基本信息":{"标讯ID":"L1","标题":"法律服务（咨询 13800138000）"},
                 "参与单位":{"招采单位":[{"企业名称":"某市司法局 0751-8765432"}],"代理单位":[{"企业名称":"某某招标公司 a@b.cn"}]},
                 "附件列表":[{"名称":"招标文件（李四 13900139000）.pdf","url":"https://e.cn/f?id=13900139000"}],
                 "正文":{"正文内容":"正文"}}""";
        String flat = """
                {"标讯ID":"L1","标题":"法律服务（咨询 13800138000）","采购人":"某市司法局 0751-8765432","代理机构":"某某招标公司 a@b.cn",
                 "附件":[{"名称":"招标文件（李四 13900139000）.pdf","url":"https://e.cn/f?id=13900139000"}],"公告正文":"正文"}""";
        for (LeadRecord r : List.of(BidLeadNormalizer.normalizeDetail(sixSection, "L1", "p"), BidLeadNormalizer.normalizeDetail(flat, "L1", "p"),
                BidLeadNormalizer.normalizeSearch("{\"标讯列表\":[" + flat + "]}", "p").leads().get(0))) {
            for (String text : List.of(r.title(), r.buyer(), r.agency(), r.attachments().get(0).name()))
                assertFalse(text.matches("(?s).*(1[38]\\d{9}|8765432|@).*"), text);
            assertTrue(r.title().startsWith("法律服务（咨询"), r.title());
            assertTrue(r.buyer().startsWith("某市司法局"), r.buyer());
            assertTrue(r.agency().startsWith("某某招标公司"), r.agency());
            assertEquals("https://e.cn/f?id=13900139000", r.attachments().get(0).url());
        }
    }

    /** 真实返回（2026-12-30）：正文里只有一个网址。那不是公告正文，是原公告的地址。 */
    @Test
    void aBodyThatIsOnlyALinkIsTheSourceAddressNotTheNotice() {
        String url = "https://ctbpsp.com/#/bulletinDetail?uuid=4b48c7b0&inpvalue=&dataSource=0&tenderAgency=";
        for (String payload : List.of(
                "{\"基本信息\":{\"标讯ID\":\"L1\",\"标题\":\"T\"},\"正文\":{\"正文内容\":\"信息来源：" + url + "\"}}",
                "{\"标讯ID\":\"L1\",\"标题\":\"T\",\"公告正文\":\"信息来源：" + url + "\"}")) {
            LeadRecord r = BidLeadNormalizer.normalizeDetail(payload, "L1", "p");
            assertEquals("", r.fullText());
            assertEquals("", r.summary());
            assertEquals(url, r.sourceUrl());
        }
        assertEquals("采购需求见 " + url, BidLeadNormalizer.normalizeDetail(
                "{\"标讯ID\":\"L1\",\"公告正文\":\"采购需求见 " + url + "\"}", "L1", "p").fullText());
    }
}
