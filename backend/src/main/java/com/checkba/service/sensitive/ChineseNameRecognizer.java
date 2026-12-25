// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.sensitive;

import com.checkba.model.SensitiveType;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;

/** Local surname candidates need a field, a title/action, or a delimited name/list context. */
final class ChineseNameRecognizer {
    record Span(int start, int end) {}
    // Party labels of the common contract kinds and court papers (dev-board#2803).
    private static final String PARTY_LABEL = "(?:共同)?(?:出租|承租|转租|次承租|出借|借款|贷款|买受|出卖|购房|售房|保证|担保|反担保|抵押|抵押权|出质|质权|债权|债务|受托|受益|"
            + "转让|受让|出让|赠与|受赠|收款|付款|收货|发货|投资|承包|发包|居间|授权|被授权|监护|继承|被继承|案外|异议|申诉|被申诉|"
            + "再审申请|实际控制|利害关系|代表|签约|保险|被保险|投保)人|(?:出租|承租|转租|出借|借款|贷款|买受|出卖|转让|受让|出让|受托|委托|收款|付款|担保|承包|发包|投资)方|"
            + "买方|卖方|丁方|劳动者|员工|职工|雇员|房东|房客|租客|业主|授权代表|签约代表|[甲乙丙丁买卖]方代表|法定代理人|项目负责人|"
            + "紧急联系人|户名|开户名|账户名称|持卡人|被告人|犯罪嫌疑人|被害人|自诉人|(?:独立|执行|非独立|职工代表)?董事(?![会长局])|董事长|董事会秘书|监事(?!会)|财务总监|财务负责人|(?:副)?总裁|副总经理|候选人|自然人(?!股东|独资|投资)|人民陪审员|陪审员|仲裁员|法官助理";
    private static final Pattern PREFIX = Pattern.compile(
            "(?:(?:" + PARTY_LABEL + "|委托诉讼代理人|委托代理人|法定代表人|申请执行人|被执行人|被申请人|申请人|被上诉人|上诉人|"
            + "当事人|委托人|第三人|"
            + "联系人|负责人|经办人|代理人|签字人|签署人|承办人|审判长|审判员|书记员|"
            + "总经理|董事长|经理|律师|证人|原告|被告|甲方|乙方|丙方|姓名|签名|签字|"
            + "出席人员|参会人员|股东|本人|联系|通知|感谢|交给|委托)(?:[为系是即](?!否))?|由|与|和|及|向|(?<![\\p{IsHan}&&[^应须未已后并均]])经(?![纪常理营济过办销手费]))"
            + "\\h*(?:[（(](?:签字|签名)[）)]\\h*|[（(](?:[甲乙丙丁]方|签章|盖章|自然人)[）)]|[（(][^（）()\\r\\n]{1,16}[）)]\\h*(?=[:：]))?[:：]?\\h*(?:\\r?\\n\\h*)?");
    // Explicit fields may carry party numbers and a bounded legal-role qualifier.
    private static final Pattern PERSON_FIELD = Pattern.compile(
            "(?:" + PARTY_LABEL + "|原告|被告|申请人|被申请人|上诉人|被上诉人|第三人|申请执行人|被执行人|"
            + "姓名|曾用名|联系人|法定代表人|负责人|经办人|委托诉讼代理人|委托代理人|代理人|证人)"
            + "\\h*(?:[0-9０-９一二三四五六七八九十百零〇两]+|[（(]\\h*[0-9０-９一二三四五六七八九十百零〇两]+\\h*[）)])?"
            + "(?:\\h*[（(](?:自然人|反诉原告|反诉被告)[）)])?\\h*[:：]\\h*(?:\\r?\\n\\h*)?");
    private static final Pattern SPACED_FIELD_NAME = Pattern.compile(
            "[\\p{IsHan}](?:[ 　]*[\\p{IsHan}]){1,3}(?=[ 　]*(?:$|[，,。；;（(\\r\\n\\t])|"
            + "\\h+[\\p{IsHan}]{1,12}\\h*[:：])");
    private static final Pattern DELIMITED = Pattern.compile("(?<![\\p{IsHan}A-Za-z0-9_])(?=[\\p{IsHan}])");
    private static final Pattern LIST_HEADER = Pattern.compile("(?:姓名|名单|人员|签名|签字|股东|联系人|原告|被告)[:：]");
    private static final Pattern PERSON_ACTION = Pattern.compile(
            "(?:先\\n?生|女\\n?士|律师|法官|经理|董事|教授|医生|同志|书记|老师|同学|"
            + "表示|认为|确认|签署|签订|签收|提交|收到|支付|收取|委托|负责|同意|拒绝|"
            + "出席|参加|申请|请求|陈述|主张|承诺|担任|作证|共同|向(?:法院|本院|仲裁)|"
            + "已(?:确认|签署|签收|提交|收到)|的(?:证言|签名|签字|身份证|手机号)|"
            + "[，,]\\h*(?:[男女](?=[，,。\\s]|$)|[12][0-9]{3}年))");
    private static final Pattern COORDINATED_PERSON = Pattern.compile("(?:与|和|及|、)\\h*([\\p{IsHan}]{2,4})");
    private static final Pattern AFTER_NAME = Pattern.compile(
            "(?:先\\n?生|女\\n?士|律师|法官|经理|董事|教授|医生|同志|书记|老师|同学|"
            + "表示|认为|确认|签署|签订|签收|提交|收到|支付|收取|委托|负责|同意|拒绝|"
            + "出席|参加|申请|请求|陈述|主张|承诺|担任|作证|共同|系|诉|与|和|及|向|于|在|将|已|的|为|是|"
            + "[男女](?=[，,。\\s]|$)|[，,]\\h*(?:[男女](?=[，,。\\s]|$)|[12][0-9]{3}年))");
    // Words that follow a person right after a party label.
    private static final Pattern IN_CLAUSE = Pattern.compile(
            "应(?![付收缴急用])|须|需|未|不|自愿|自行|有权|无权|可(?!能)|必须|保证|声明|承担|履行|交付|返还|偿还|归还|办理|违约|违反|"
            + "逾期|拖欠|尚欠|回避|之间|构成|分别|当选|辞去|辞任|候选|列席|主持|名下|名义|账户|账号|身份证|性别|书面|口头|亲自|擅自|单方|以|按|对|经|因|从|出具|提供|代为|仍|均|作为|本人|或|执|"
            + "等|若|如|也|曾|所[有持欠]|及其|长期|累计|多次|辩称|答辩|否认|认可|放弃|撤回|上诉|不服|要求|提出|配偶|家属|入职|离职|任职|工作|工资|"
            + "转委托|隐瞒|占用|使用|居住|住所|户籍|出生|持有|持股|出资|享有|丧失|死亡|去世|到场|在场|到庭|出庭|购买|出售|出借|借|租|领取|被|把|给|"
            + "自[费担本签收己]|通过|验货|验收|检验|签字|签章|盖章|签约|签发|认缴|实缴|缴纳|缴付|出让|转让|受让|受托|受雇|受伤|变更|解除|终止|续租|退租|搬离|腾退|装修|维修|改造|毁损|"
            + "擅|迟延|延迟|延期|提前|按时|按期|按约|依约|依法|依据|根据|另行|随即|立即|当场|当日|次日|先后|再次|先行|仅|只|虽|却|又|再|才|都|就|还|"
            + "取得|获得|享受|行使|主动|积极|配合|协助|协商|催告|催要|催收|索要|索赔|起诉|诉请|诉至|抗辩|举证|质证|申辩|到期|到案|归案|供述|伤情|死于|"
            + "拥有|占有|所在|所提|处|住院|任|兼任|被聘|受聘|辞职|离开|离婚|结婚|婚前|婚后|旷工|加班|违章|驾驶|投保|理赔|汇款|转账|汇入|打款|收款|付清|结清|偿付|清偿|赔偿|补偿|垫付|预付|预交|"
            + "发出|发送|寄送|寄出|送达|送交|交纳|移交|接收|接受|接到|获悉|得知|知道|明知|理解|阅读|确保|同时|目前|此前|事后|期间|之[妻夫子女父母]|父亲|母亲|妻子|丈夫|儿子|女儿|亲属|个人|合计|共计|总计|累积|尚|欠");
    // After a comma or at the start of a sentence only the words that need a person or a party before them.
    private static final Pattern PARTY_CLAUSE = Pattern.compile("应(?:自|于|在|当|按|向|及时|承担|共同|连带)|须(?:自|于|在|按|向)|自愿|未按|不得|承担|名下|身份证|共同|辩称");
    // Ordinary words that start with a surname character. They are never a person in running text.
    private static final Pattern ORDINARY = Pattern.compile(
            "(?:司总|能否|金[还退]|丁方|官[方网司员]|丘陵|於是|权力|符合|全力|单称|应以|东营|付[款清给息租讫现费出至还诸印邮方完足薪酬首定尾全利违本货运保押预余订罚赔物房电水税工佣手差补多少不未了过进入加价钱金账单件此于前后时期额率]|"
            + "楼[层上下宇盘房面市道梯栋板顶体书内外号座台]|涂[改料层抹装刷鸦黑销写胶布覆]|敬[请意业启告礼老佩重畏]|迟[延到于滞缓交付报迟]|揭[示牌露晓开发幕阳]|晋[升级城中江商]|"
            + "冷[却库链藏静冻轧水气暖热]|岳[阳父母西]|兰[州花草考]|撒[谎销离手]|练[习车]|麦[克田当]|鹿[茸城]|苟[同且]|漆[面器料]|祁门|帅气|侍候|苑区|楚[雄州]|权[益利责限能重清]|国籍|居住|尤其|项[诉目下需]|于(?:近日|此|其(?!昌)|本|每[日月年]|当[日月年地]|之|年[内底初末度])|元及|支行|融资|安置|席位|简历|全票|任[职期免务命教用]|暨(?:关联|一致|其他|控|实际|签|重|股|收|提|变|取)|时即|万通|"
            + "黄[山石冈埔浦]|杭州|苏州|宁波|温州|郑州|常[州熟德]|徐州|江[苏西阴门]|安[徽庆阳]|云南|沈阳|武汉|成都|金华|柳州|梅州|荆[州门]|万州|宿[州迁]|邢台|石家庄|石河子|东莞|贺州|诸暨|"
            + "[应须](?:出席|加倍|促使|出资|赔偿|配合|付款|签字|盖章|到场|负责|履行|返还|归还|退还|搬离|补足|整改|验收|交付|支付|承担|遵守|保密|通知|告知|说明|提供|确认|协助|出庭|到庭|执行|终止|解除|停止|改正|赔付|偿还|补偿|缴纳|维修|保管|答辩|举证|发货|收货|开票)|公[平开正共用示布]|施工|包装|安装|储存|车辆|房屋|房租|房产|房管|水费|水电|路费|空调|广告|全体|全部|全额|全年|全程|全套|相关|相互|相应|相对|平台|平均|平等|国家|国内|国外|国际|国务|国有|"
            + "后[者续期生两来面方]|公证|公安|公章|任何|任意|包括|仲裁|许可|宣传|计划|计算|计费|利息|利润|利率|费率|毛利|钱款|印章|文本|文书|党委|党支|工会|常年|时常|时限|"
            + "步骤|连同|连带|索要|索赔|越权|解约|解除|解决|万元|元整|简称|融资|查收|查看|盖章|从而|从不|从未|能够|双倍|单价|单独|单方|危险|明细|管辖|管道|农民|农村|司法|"
            + "金融|程序|应收|应付|时间|安全|成品|成员|充分|满足|冷链|终止|终端|广泛|强制|严格|严重|明显|花费|温度|高度|高于|顾客|路线|宗地|厂房|厂区|车间|车位|商家|沟通|都[应须未是有不]|"
            + "尚[欠未不无有可在需须待且能处余存属]|第五[条次款项期年个批届名页章节天日月周季轮笔份层号套台件类种部组审大小]|支[持付撑取出]|关[联系于键闭注]|单位|宿舍|"
            + "范[围例本畴]|明[知示细显确]|利[害用益]|居[委民住间]|包[工括装干含]|家[属庭]|押金|申诉|"
            + "房东|房主|车主|劳动者|安全员|居间|时[不未因以])");
    // Person names that are ordinary words as well: other occurrences are shown for checking, not replaced.
    private static final Pattern AMBIGUOUS = Pattern.compile("(?:" + ORDINARY.pattern()
            + "|方可|方能|方便|方法|方案|方面|方向|明确|明月|明白|明日|明年|平安|平衡|和平|和谐|成立|成功|成果|文明|文化|文字|高兴|高效|温和|黄金|石油|许多|应用|应急|向来|"
            + "向前|后来|通常|通过|万一|马上|关于|关系|关联|元素|常规|单位|单纯|连续|严肃|安排|安静|安心|安定|康复|金属|费用|时期|时代|路程|水平|国家|江山|经常|元旦|强大|高峰|高升|高尚|高远|高明|高强|高深|周全|周到|周密|周详|马力|汪洋|万里|万全|万能|方圆|方正|金山|金秋|金光|林立|林森|黄河|黄海|黄昏|白云|华丽|华东|华南|华北|华中|"
            + "张扬|任重|钟声|武装|常青|安康|安逸|康乐|温暖|温柔|温泉|成长|成熟|向阳|明亮|明朗|全能|全面|江河|江南|江西|雷同|雷电|云集|云端|云南|石头|夏天|凌晨|凌乱|包容|乐观|乐意|"
            + "和气|和睦|平静|平稳|平坦|平原|平面|平行|平常|平凡|广场|广阔|广州|广东|强烈|强调|国庆|文学|文艺|文雅|时尚|时光)");
    private static final Pattern NON_NAME = Pattern.compile(
            "(?:公司|企业|集团|有限|股份|银行|法院|医院|事务所|代表|联系|负责|经办|签字|签名|"
            + "原告|被告|甲方|乙方|丙方|双方|当事|申请|请求|陈述|所有|应当|应于|应予|"
            + "履行|合同|协议|权利|义务|规定|通知|文件|时间|日期|地址|姓名|信息|内容|"
            + "填写|待定|暂无|不详|未知|不得|可以|常规|任意|向前|推进|质量|发展|"
            + "费用|金额|成本|价格|资金|金钱|余额|余款|项目|事项|管理|机关|条件|方式|公告|"
            + "情况|服务|使用|安排|通过|履约|成交|成功|成果|应收|应付|查验|查询|"
            + "先生|女士|律师|法官|经理|董事|教授|医生|书记|老师|同学|"
            + "王府井|马鞍山|张家口|景德镇|秦皇岛|石家庄|唐山|郑州|梅州|乐山|昆山)"
            + "|[已将应向由与及和的于在系是男女省市区县镇村路街]$|(?<!有)为$");
    private static final Pattern NON_PERSON_SUFFIX = Pattern.compile(
            "(?:省|市|区|县|镇|村|路|街|公司|集团|有限|股份|科技|实业|银行|医院|法院|事务所)");
    private static final Pattern PERSONAL_DETAIL = Pattern.compile("\\s*[，,、（(]?\\s*(?:[男女](?=[，,。；;）)\\s]|$)|(?:公民)?身份证|身份号码|公民身份|护照|[12][0-9]{3}\\s*年|出生|[\\p{IsHan}]{1,3}族|住(?:址|所|于|在|[：:])|"
            + "联系电话|电话|手机|(?:以下)?简称[：:“\"「]*[甲乙丙丁]方)");
    private static final Pattern PERSONAL_FIELD = Pattern.compile("(?:姓名|曾用名|[人告]|签[字名署])[）)]?\\s*[:：]?\\s*$");
    // 「转让方一」, 「公司独立董事」, 「康尼机电」
    private static final Pattern NOT_A_PERSON = Pattern.compile("方[一二三四五六七八九十]|[\\p{IsHan}]{1,2}独立|第五届|"
            + "[\\p{IsHan}]{2}(?:机电|基金|矿业|股份|科技|资管|资产|投资|集团|电子|医药|生物|材料|能源|环境|文化|控股|证券|信托|资本|化工|电气|重工|精机|高科|实业|地产|钢铁|汽车|食品|通信|软件|网络|传媒|银行|保险|锑金)");
    private static final Pattern PERSON_BEFORE_COMPANY = Pattern.compile("^(?:原告|被告|申请人|被申请人)([\\p{IsHan}]{2,4})(?:诉|与|向)");

    // 应/须/曾/能 are surnames too, but 「应自」「应及时」「须书面」 before a verb are ordinary contract
    // wording. Only these exact phrases count, so 应自强 or 曾志远 stays a name.
    private static final String PARTY = "(?:其|该|对方|买方|卖方|各方|本人)";
    private static final String DAY = "(?:当日|当月|次日|次月|每日|每月|每年)";
    private static final String ADVERB = "(?:及时|即时|按时|准时|随时|同时|按期|如期|分期|分[两三]期|按[日月季年约]|依约|如约|逐[日月年笔]|"
            + "每[日月年]|立即|即刻|尽快|尽早|提前|优先|全额|足额|双倍|全部|一次性|书面|口头|另行|自行|自费|自愿|主动|积极|亲自|当[场面]|"
            + "派[人员]|单独|共同|连带|分别|继续|重新|再次|如实|据实|妥善|代为|协助|配合|保证所?|明确)";
    private static final Pattern WORDING_BEFORE_VERB = Pattern.compile(
            "[应须][自按从对经以即先再凭依另就代在向于将为]|(?:[应须][自向对经从凭]|向)" + PARTY + "|(?:[应须][自于从]|于)" + DAY);
    private static final Pattern WORDING = Pattern.compile("[应须能]" + ADVERB
            + "|曾(?:经|书面|口头|多次|[两三数]次|一再|明确|共同)|能够|从未|全额|全部|双倍|单方|单独|明确");
    private static final String PROOF = "先\\n?生|女\\n?士|的(?:证言|签名|签字|身份证|手机号)|[，,]\\h*(?:[男女](?=[，,。\\s]|$)|[12][0-9]{3}年)";
    private static final Pattern PERSON_PROOF = Pattern.compile(PROOF);
    private static final Pattern PERSON_AFTER = Pattern.compile(PROOF
            + "|律师(?![费函所])|法官|经理|董事|教授|医生|同志|书记|老师|同学|诉(?!讼)");

    /** An explicit field value, a value alone on its line and a titled person are still names. */
    private static boolean isWording(String text, int start, int end, boolean boundary) {
        String value = text.substring(start, end);
        // 「应对提交」「单独签署」: the wording and its verb together have the length of a name.
        for (int verb = 2; verb < value.length(); verb++) {
            String phrase = value.substring(0, verb);
            if (startsWithAction(value.substring(verb))
                    && (WORDING_BEFORE_VERB.matcher(phrase).matches() || WORDING.matcher(phrase).matches())) return true;
        }
        if (PERSON_AFTER.matcher(text).region(end, text.length()).lookingAt()) return false;
        if (WORDING.matcher(value).matches()) {
            return !boundary || start > 0 && Character.UnicodeScript.of(text.charAt(start - 1)) == Character.UnicodeScript.HAN;
        }
        // 自在 is one word: 应自在 is a name.
        return !boundary && !text.startsWith("自在", end - 1) && WORDING_BEFORE_VERB.matcher(value).matches();
    }

    private static final Pattern COMPOUND = Pattern.compile("欧阳|太史|端木|上官|司马|东方|独孤|南宫|万俟|闻人|夏侯|诸葛|尉迟|公羊|赫连|澹台|皇甫|宗政|濮阳|公冶|太叔|申屠|公孙|慕容|仲孙|钟离|长孙|宇文|司徒|鲜于|司空|令狐|呼延|东郭|第五|拓跋|轩辕|百里");
    // Surname characters that open ordinary words too often to stand for a person without further proof.
    private static final Pattern WORD_START = Pattern.compile("[应须能从向于时和相后都满连双全方常明平成包管查计解利国终通严公强广宣文支房水空步储索项党经充别费元仲农家司路权冷乐安任易慎固祖师养充习巩宁官晋楚撒揭敬漆麦鹿揣侍丘练付涂楼迟苟]"
            + "|曾[经书口多共明不仍无两三数一直]|单[独方价位据日纯一项]|那[你我他她也不么个些就]|车[辆间位主库]|周[转期边围末]|高[额价速层管中]|许[诺]|何[时种人处地]|程[度]|余[下额款]|石材|田地|毕[业竟]|白天|施[行加]|季[度末节]|舒适|万[一元分]|钱[物]|段落|左右|红[利线]|温馨提示|古董|童工|米饭");
    // Characters common in given names and rare in clauses.
    private static final String GIVEN_CHAR = "[伟芳娜娟秀敏静丽磊洋勇艳杰涛霞玲桂英梅兰萍鹏斌莉婷琳晶倩颖瑶怡佳嘉欣妍彤涵萱梓轩浩宇晨曦睿俊昊翔宏薇豪蓉菲雯琴燕娇媛婉珊珍"
            + "珠莹莲芝芬菊凤慧蕾蕊琪琦璐瑞玮峰岚岩彬栋楠柏森淑淼渊瀚炜烨煜凯奎辉龙虎鑫铭钰锋雅雁雪雷霖露韵飞骏麒麟黛婧妮姗嫣昕晖晗晟旭阳]";
    private static final Pattern GIVEN_NAME = Pattern.compile("[\\p{IsHan}]{1,2}" + GIVEN_CHAR + "|[\\p{IsHan}]建[国军平华民强生新]");
    // 付清华, 权益民 and 金华明 start like a word but end like a given name.
    private static final Pattern GIVEN_LAST = Pattern.compile("[\\p{IsHan}]{2}(?:[华明民国军强辉荣福贵海春亮]|" + GIVEN_CHAR + ")");
    // Rare surnames that mostly begin ordinary words (官方, 晋升, 撒谎): two characters need more than a clause around them.
    private static final Pattern WORDY_SURNAME = Pattern.compile("[官晋楚撒揭敬漆麦鹿揣侍丘练尧綦祁矫亢迟苟帅]");
    private static final Pattern TITLE = Pattern.compile("先\\n?生|女\\n?士");
    private static final Pattern NOT_BEFORE_TITLE = Pattern.compile("的|长$|大使|总[统理]|参赞|领事|博士|教授|老师|同志|医生|诸位|贵客|来宾|全体|任何|单位|相应|各位|两位|几位|多位|[这那该某]位|尊敬|上述|前述|所有|有关|相关|名[男女]?$|的$|位$|(?:主[席任持]|总[裁监]|经理|委员|董事|监事|律师|法官|代表|处长|局长|院长|会长|部长|书记|秘书|[甲乙丙丁]方)$");
    private static final Pattern LINKING = Pattern.compile("[和与及同对向由经为系任应从于时]");
    private static final Pattern LIST_SEPARATOR = Pattern.compile("、|以及|[和与及]");
    private static final Pattern GIVEN_SECOND = Pattern.compile("[\\p{IsHan}](?:"
            + GIVEN_CHAR + ")");
    private static final Pattern UNLABELLED = Pattern.compile("(?:^|[\\r\\n，,。；;：:、]|(?<=[\\p{IsHan}])[由向与])\\h*(?=[\\p{IsHan}]{3})", Pattern.MULTILINE);
    private static final Pattern NOT_IN_NAMES = Pattern.compile("[未不应须需已于在将的是系诉与及和向为或被却虽欠有无自本其此该按对]");
    // 「华润置地」 is a company, not a person.
    private static final Pattern COMPANY_NEARBY = Pattern.compile("[\\p{IsHan}]{2,7}?(?:公司|集团|置地|地产|物业|银行|科技|实业|股份|大学|医院|事务所|合伙)");
    private static final Pattern FUNCTION_SURNAME = Pattern.compile("[应须能从向时和相后都满连双](?![付还交收缴退补][应须未不自])");
    private static final Pattern SECOND_MODAL = Pattern.compile("应(?![付收缴急用])|须|未|自愿|不得|有权|无权");
    // 自 is a rare surname and a very common word: only after a label with a colon.
    private static final Pattern SURNAME_ZI = Pattern.compile("自(?![行愿己然费营有提付动主理备用住由本签收次当即交验合通上到发生成取完起])[\\p{IsHan}]{1,2}");

    // 「支付自」「申请自」：支/申/向也是姓，但以动作动词开头的片段不是姓名（dev-board#1713 #94）。
    private static boolean startsWithAction(String value) {
        // 「及时支付」 leaves 时支付 after the introducing word 及.
        return PERSON_ACTION.matcher(value.startsWith("时") ? value.substring(1) : value).lookingAt();
    }

    static int organizationStart(String value) {
        var party = PERSON_BEFORE_COMPANY.matcher(value);
        return party.find() && SensitiveType.CHINESE_NAME.isPlausible(party.group(1)) ? party.end() : 0;
    }

    static BitSet protectedRanges(String text) {
        BitSet protectedText = new BitSet(text.length());
        var company = SensitiveType.COMPANY.getPattern().matcher(text);
        while (company.find()) {
            int start = company.start() + organizationStart(company.group());
            protectedText.set(start, company.end());
        }
        for (var address : ChineseAddressRecognizer.find(text)) protectedText.set(address.start(), address.end());
        return protectedText;
    }

    /** 「王\n强制执行」 is not the known 王强: a short name that a line break splits must end cleanly. */
    static boolean allowsBroken(String text, int start, int end, int length, BitSet protectedText) {
        return !isProtected(text, start, end, protectedText) && (length > 2 || endsCleanly(text, end));
    }

    /** 「黄山先生」 is a person, whatever stands before. */
    static boolean hasTitle(String text, int end) { return PERSON_PROOF.matcher(text).region(end, text.length()).lookingAt(); }

    static boolean isAmbiguous(String name) { return AMBIGUOUS.matcher(name).matches(); }

    private static boolean inClause(String text, int end) { return IN_CLAUSE.matcher(text).region(end, text.length()).lookingAt(); }

    private static boolean isProtected(String text, int start, int end, BitSet protectedText) {
        int next = protectedText.nextSetBit(start);
        // A company match reaches back to the start of the clause: 「张建国未向北京星河科技有限公司…」.
        return next >= 0 && next < end && !AFTER_NAME.matcher(text).region(end, text.length()).lookingAt() && !inClause(text, end);
    }

    /** A name recognized elsewhere in the document is hidden whatever follows, except inside a longer company or address. */
    static boolean allowsKnown(String text, int start, int end, BitSet protectedText) {
        return !isProtected(text, start, end, protectedText)
                && !NON_PERSON_SUFFIX.matcher(text).region(end, text.length()).lookingAt();
    }

    static boolean allowsOccurrence(String text, int start, int end, BitSet protectedText) {
        return !isProtected(text, start, end, protectedText)
                && !NON_PERSON_SUFFIX.matcher(text).region(end, text.length()).lookingAt()
                && (end == text.length() || Character.UnicodeScript.of(text.charAt(end)) != Character.UnicodeScript.HAN
                    || AFTER_NAME.matcher(text).region(end, text.length()).lookingAt() || inClause(text, end));
    }

    /** 「…选举公\n司独立董事」: the line of a PDF ends in the middle of a sentence, so nothing starts here. */
    private static boolean isWrapped(String text, int start) {
        if (start < 2 || text.charAt(start - 1) != '\n' || Character.UnicodeScript.of(text.charAt(start - 2)) != Character.UnicodeScript.HAN) return false;
        return start - 2 - text.lastIndexOf('\n', start - 2) >= 12;
    }

    /** 「赵积清、邢越、潘毅华采取…」: the names that share a list with a recognized one. */
    static List<Span> listed(String text, int start, int end, BitSet protectedText) {
        List<Span> result = new ArrayList<>();
        for (int at = end; at < text.length(); ) {
            var separator = LIST_SEPARATOR.matcher(text).region(at, text.length());
            if (!separator.lookingAt()) break;
            var next = listItem(text, separator.end(), protectedText);
            // 「A、B和C作为…」: after 和 the sentence may go on, so the end must be clear there.
            if (next == null || !separator.group().equals("、") && !endsCleanly(text, next.end())) break;
            result.add(next);
            at = next.end();
        }
        for (int at = start; at > 0 && text.charAt(at - 1) == '、'; ) {
            int from = at - 1;
            while (from > 0 && at - 1 - from < 4 && Character.UnicodeScript.of(text.charAt(from - 1)) == Character.UnicodeScript.HAN) from--;
            // Only a whole item between two separators: before it the sentence may simply go on.
            if (from == 0 || Character.UnicodeScript.of(text.charAt(from - 1)) == Character.UnicodeScript.HAN) break;
            var previous = listItem(text, from, protectedText);
            if (previous == null || previous.end() != at - 1) break;
            result.add(previous);
            at = previous.start();
        }
        return result;
    }

    /** 陈李美珍 (two surnames), 王林雅婷 (a given-name character), or any four characters with personal details after them. */
    private static boolean isPersonOfFour(String text, int start, int end) {
        String value = text.substring(start, end);
        return PERSONAL_DETAIL.matcher(text).region(end, text.length()).lookingAt()
                || !NOT_A_PERSON.matcher(value).matches() && !COMPANY_NEARBY.matcher(text).region(start, text.length()).lookingAt()
                    && (isSurname(value.charAt(1)) || GIVEN_SECOND.matcher(value.substring(1, 3)).matches() || GIVEN_SECOND.matcher(value.substring(2)).matches());
    }

    private static boolean isSurname(char c) { return SensitiveType.CHINESE_NAME.isPlausible(c + "某"); }

    private static boolean endsCleanly(String text, int end) {
        return end == text.length() || !Character.isLetterOrDigit(text.charAt(end))
                || AFTER_NAME.matcher(text).region(end, text.length()).lookingAt() || inClause(text, end);
    }

    private static Span listItem(String text, int start, BitSet protectedText) {
        if (COMPANY_NEARBY.matcher(text).region(start, text.length()).lookingAt()) return null;
        int unclear = -1;
        for (int end = start + 2; end <= Math.min(text.length(), start + 4); end++) {
            String value = text.substring(start, end);
            if (value.length() == 4 && !COMPOUND.matcher(value).lookingAt()) break;
            if (!SensitiveType.CHINESE_NAME.isPlausible(value) || ORDINARY.matcher(value).lookingAt() || NON_NAME.matcher(value).find()
                    || NOT_A_PERSON.matcher(value).matches() || isAmbiguous(value) || startsWithAction(value)
                    || isWording(text, start, end, false) || isProtected(text, start, end, protectedText)) continue;
            boolean stops = end == text.length() || !Character.isLetterOrDigit(text.charAt(end));
            if (stops || AFTER_NAME.matcher(text).region(end, text.length()).lookingAt() || inClause(text, end)) return new Span(start, end);
            if (text.charAt(end) == '由') return new Span(start, end); // 「…、汪亮由股东推荐」
            if (value.length() == 3 && !WORD_START.matcher(value).lookingAt()) unclear = end;
        }
        return unclear < 0 ? null : new Span(start, unclear);
    }

    /** Does the name also end cleanly one character later (张三 and 张三丰, 李英 and 李英才)? */
    static boolean endsCleanlyLater(String text, int start, int end, BitSet protectedText) {
        int later = end + 1;
        if (later > text.length() || later - start > (COMPOUND.matcher(text).region(start, text.length()).lookingAt() ? 4 : 3)) return false;
        if (PERSON_AFTER.matcher(text).region(end, text.length()).lookingAt()) return false; // 「鲁骏先\n生」
        String value = text.substring(start, later);
        // 「张英也。」: no clause word stands before a full stop, so there it belongs to the name.
        boolean stops = later == text.length() || !Character.isLetterOrDigit(text.charAt(later));
        return (stops || !NOT_IN_NAMES.matcher(text).region(end, text.length()).lookingAt())
                && SensitiveType.CHINESE_NAME.isPlausible(value) && !NON_NAME.matcher(value).find()
                && allowsOccurrence(text, start, later, protectedText);
    }

    /** A recognized two-character name that runs on into other words. */
    static boolean runsOn(String text, int end) {
        return end < text.length() && Character.UnicodeScript.of(text.charAt(end)) == Character.UnicodeScript.HAN
                && !AFTER_NAME.matcher(text).region(end, text.length()).lookingAt() && !inClause(text, end);
    }

    /** Is a clause word after the candidate enough, given how the candidate starts? */
    private static boolean namedInClause(String text, int start, int end, boolean afterLabel) {
        if (!(afterLabel ? IN_CLAUSE : PARTY_CLAUSE).matcher(text).region(end, text.length()).lookingAt()) return false;
        String value = text.substring(start, end);
        if (AMBIGUOUS.matcher(value).matches() || value.substring(1).matches(".*[不未仍必须应可并亲共均又也即则若且或所其此该等及与和在将已向由于为是的了把被给对从经].*")) return false;
        if (value.length() == 4 && !COMPOUND.matcher(value).lookingAt()) return false;
        if (!afterLabel && value.length() < 3 && (start == 0 || text.charAt(start - 1) != '、')) return false;
        // 应/须 and similar open a clause themselves: 「应承担因此…」 is no person, 「应建国应…」 is.
        return !FUNCTION_SURNAME.matcher(value).lookingAt() || SECOND_MODAL.matcher(text).region(end, text.length()).lookingAt();
    }

    /**
     * 「出租人傅雷损坏…」: a name follows the party label, but the words after it do not show where it ends.
     * Three characters (four after a compound surname) hide it; at worst one character too many.
     */
    static List<Span> unclearEnds(String text, BitSet protectedText, List<Span> doubtful) {
        List<Span> result = new ArrayList<>();
        // 「，张建芳搬离房屋」 without a label: only shown for checking.
        var alone = UNLABELLED.matcher(text);
        while (alone.find()) {
            int start = alone.end(), end = start + 3;
            if (end > text.length()) break;
            // 「赵敏未到」: the second character is a given name already and a clause word follows.
            if (GIVEN_SECOND.matcher(text).region(start, end).lookingAt()
                    && (NOT_IN_NAMES.matcher(text).region(start + 2, text.length()).lookingAt() || inClause(text, start + 2))) end = start + 2;
            // A whole item of four characters is listed whole, and not at all when the line breaks inside it.
            if (end == start + 3 && end < text.length() && Character.UnicodeScript.of(text.charAt(end)) == Character.UnicodeScript.HAN
                    && endsCleanly(text, end + 1)) end++;
            else if (end + 1 < text.length() && text.charAt(end) == '\n' && Character.UnicodeScript.of(text.charAt(end + 1)) == Character.UnicodeScript.HAN) continue;
            String value = text.substring(start, end);
            if (GIVEN_NAME.matcher(value).lookingAt() && SensitiveType.CHINESE_NAME.isPlausible(value) && !startsWithAction(value)
                    && !ORDINARY.matcher(value).lookingAt() && !NON_NAME.matcher(value).find()
                    && !isProtected(text, start, end, protectedText)) doubtful.add(new Span(start, end));
        }
        var prefix = PREFIX.matcher(text);
        while (prefix.find()) {
            int start = prefix.end();
            if (prefix.group().strip().matches("[由与和及向经]|联系|通知|感谢|交给|委托")) continue;
            int run = start;
            while (run < text.length() && run - start < 4
                    && Character.UnicodeScript.of(text.charAt(run)) == Character.UnicodeScript.HAN) run++;
            if (run - start < 3) continue;
            // 「丁方：华峰华锦」: a whole value of four characters is for checking, see find().
            if (run - start == 4 && prefix.group().matches("(?s).*[:：]\\s*") && endsCleanly(text, run)) continue;
            if (COMPANY_NEARBY.matcher(text).region(start, text.length()).lookingAt()
                    || NOT_A_PERSON.matcher(text).region(start, text.length()).lookingAt()) continue;
            // Never three characters of a name with four: 陈李美珍.
            boolean four = run - start == 4 && (COMPOUND.matcher(text).region(start, run).lookingAt()
                    || isSurname(text.charAt(start + 1)) && GIVEN_NAME.matcher(text.substring(start + 1, run)).lookingAt());
            int end = start + (four ? 4 : 3);
            String value = text.substring(start, end);
            if (!SensitiveType.CHINESE_NAME.isPlausible(value)
                    || WORD_START.matcher(value).lookingAt() && !GIVEN_NAME.matcher(value).lookingAt() || ORDINARY.matcher(value).lookingAt()
                    || AMBIGUOUS.matcher(value.substring(0, 2)).matches() || NON_NAME.matcher(value.substring(0, 2)).find()
                    || startsWithAction(value) || isProtected(text, start, end, protectedText)) continue;
            result.add(new Span(start, end));
        }
        return result;
    }

    /** 「同意徐朝山女士为候选人」: whoever stands directly before 先生 or 女士, also in the middle of a sentence. */
    private static void beforeTitle(String text, BitSet protectedText, List<Span> result) {
        var title = TITLE.matcher(text);
        while (title.find()) {
            int end = title.start(), run = end;
            StringBuilder before = new StringBuilder(); // the four characters before the title, without a line break
            List<Integer> at = new ArrayList<>();
            while (run > 0 && at.size() < 5) {
                char c = text.charAt(run - 1);
                boolean han = Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
                if (!han && !(c == '\n' && run > 1 && Character.UnicodeScript.of(text.charAt(run - 2)) == Character.UnicodeScript.HAN)) break;
                run--;
                if (han) { before.insert(0, c); at.add(0, run); }
            }
            int size = before.length(), found = 0;
            if (size >= 4 && COMPOUND.matcher(before).region(size - 4, size).lookingAt()) found = 4;
            else if (size >= 3 && COMPOUND.matcher(before).region(size - 3, size).lookingAt()) found = 3;
            // 「和黄宾先生」「关联方黄山先生」: there the third character links or ends a label, so try two first.
            boolean linked = size >= 3 && LINKING.matcher(before).region(size - 3, size).lookingAt()
                    || size >= 4 && (before.charAt(size - 3) == '方' || before.charAt(size - 3) == '谢' && "感致答".indexOf(before.charAt(size - 4)) >= 0);
            for (int length : linked ? new int[]{2, 3} : new int[]{3, 2}) {
                if (found > 0 || length > size) continue;
                String value = before.substring(size - length);
                if (NOT_BEFORE_TITLE.matcher(value).find() || NON_NAME.matcher(value).find()) continue;
                // 「敬请王女士」「感谢刘女士」「应张先生要求」: a word and a surname alone, not a name.
                if (length == 2 && isSurname(value.charAt(1)) && (LINKING.matcher(value).lookingAt()
                        || value.charAt(0) == '谢' && size > 2 && "感致答多".indexOf(before.charAt(size - 3)) >= 0)) break;
                // Between two marks of a list, or after 和, it is a name whatever the surname.
                boolean certain = !linked && length == size && run > 0 && text.charAt(run - 1) == '、'
                        || linked && length == 2 && "和与及".indexOf(before.charAt(size - 3)) >= 0;
                if (certain || SensitiveType.CHINESE_NAME.isPlausible(value)) found = length;
            }
            if (found > 0 && !isProtected(text, at.get(size - found), end, protectedText)) result.add(new Span(at.get(size - found), end));
        }
    }

    static List<Span> find(String text, BitSet protectedText) { return find(text, protectedText, new ArrayList<>()); }

    /** @param doubtful collects names after a party label that read as ordinary words as well (「承租人明月未…」) */
    static List<Span> find(String text, BitSet protectedText, List<Span> doubtful) {
        BitSet starts = new BitSet(text.length());
        BitSet fieldStarts = new BitSet(text.length());
        BitSet valueStarts = new BitSet(text.length()); // right after a label with a colon
        var prefix = PREFIX.matcher(text);
        while (prefix.find()) {
            starts.set(prefix.end());
            if (!prefix.group().strip().matches("[由与和及向经]")) fieldStarts.set(prefix.end());
            if (prefix.group().matches("(?s).*[:：]\\s*")) valueStarts.set(prefix.end());
        }
        List<Span> result = new ArrayList<>();
        beforeTitle(text, protectedText, result);
        BitSet spacedNames = new BitSet(text.length());
        var party = PERSON_FIELD.matcher(text);
        while (party.find()) {
            starts.set(party.end());
            fieldStarts.set(party.end());
            valueStarts.set(party.end());
            var spaced = SPACED_FIELD_NAME.matcher(text).region(party.end(), text.length());
            if (spaced.lookingAt() && spaced.group().matches(".*[ 　].*")) {
                // Block partial-name fallback even when the complete candidate is rejected.
                spacedNames.set(spaced.start(), spaced.end());
                String compact = spaced.group().replace(" ", "").replace("　", "");
                if (SensitiveType.CHINESE_NAME.isPlausible(compact) && !NON_NAME.matcher(compact).find()
                        && !startsWithAction(compact) && allowsOccurrence(text, spaced.start(), spaced.end(), protectedText)) {
                    result.add(new Span(spaced.start(), spaced.end()));
                }
            }
        }
        BitSet prefixed = (BitSet) starts.clone();
        var delimited = DELIMITED.matcher(text);
        while (delimited.find()) if (!isWrapped(text, delimited.start())) starts.set(delimited.start());
        for (int start = starts.nextSetBit(0); start >= 0; start = starts.nextSetBit(start + 1)) {
            if (spacedNames.get(start)) continue;
            int limit = start;
            while (limit < text.length() && limit - start < 4
                    && Character.UnicodeScript.of(text.charAt(limit)) == Character.UnicodeScript.HAN) limit++;
            for (int end = start + 2; end <= limit; end++) {
                String value = text.substring(start, end);
                // 「承租人方可入住」「承租人周转困难」: four characters are a name only with a compound surname or a label.
                if (value.length() == 4 && !valueStarts.get(start) && !COMPOUND.matcher(value).lookingAt()
                        && (WORD_START.matcher(value).lookingAt() || isAmbiguous(value.substring(0, 2)))) continue;
                boolean secondModal = prefixed.get(start) && SECOND_MODAL.matcher(text).region(end, text.length()).lookingAt();
                if (NOT_A_PERSON.matcher(value).matches()) continue;
                if (value.length() == 4 && !COMPOUND.matcher(value).lookingAt() && !isPersonOfFour(text, start, end)
                        && !PERSONAL_FIELD.matcher(text.substring(Math.max(0, start - 16), start)).find()) {
                    // 「丁方：华峰华锦」 is a company's short name far more often than a person.
                    if (valueStarts.get(start) && endsCleanly(text, end)) doubtful.add(new Span(start, end));
                    continue;
                }
                boolean labelled = valueStarts.get(start) || value.startsWith("自") && fieldStarts.get(start)
                        && (secondModal || text.substring(end).matches("(?s)[已（(].*"));
                if (!SensitiveType.CHINESE_NAME.isPlausible(value) && !(labelled && SURNAME_ZI.matcher(value).matches())
                        || !labelled && value.length() == 2 && WORDY_SURNAME.matcher(value).lookingAt() && !GIVEN_NAME.matcher(value).lookingAt()
                            && !PERSON_PROOF.matcher(text).region(end, text.length()).lookingAt()
                        || !labelled && ORDINARY.matcher(value).lookingAt() && !(value.length() == 3 && GIVEN_LAST.matcher(value).lookingAt())
                            && !PERSON_PROOF.matcher(text).region(end, text.length()).lookingAt()
                            && !(value.length() == 3 && PERSON_AFTER.matcher(text).region(end, text.length()).lookingAt()) || NON_NAME.matcher(value).find()
                        || startsWithAction(value)) continue;
                boolean boundary = end == text.length() || !Character.isLetterOrDigit(text.charAt(end));
                boolean contextAfter = AFTER_NAME.matcher(text).region(end, text.length()).lookingAt();
                if (secondModal && fieldStarts.get(start) && isAmbiguous(value)) doubtful.add(new Span(start, end));
                boolean clause = !boundary && !contextAfter && namedInClause(text, start, end, prefixed.get(start));
                if (!boundary && !contextAfter && !clause || isWording(text, start, end, boundary)) continue;
                boolean personAction = clause || PERSON_ACTION.matcher(text).region(end, text.length()).lookingAt();
                var peer = COORDINATED_PERSON.matcher(text).region(end, text.length());
                if (!personAction && peer.lookingAt()) {
                    // Check each possible peer length so the next action cannot be swallowed into its name.
                    int peerStart = peer.start(1);
                    for (int peerEnd = peerStart + 2; peerEnd <= peer.end(1); peerEnd++) {
                        String name = text.substring(peerStart, peerEnd);
                        if (SensitiveType.CHINESE_NAME.isPlausible(name) && !NON_NAME.matcher(name).find()
                                && (PERSON_ACTION.matcher(text).region(peerEnd, text.length()).lookingAt()
                                    || PARTY_CLAUSE.matcher(text).region(peerEnd, text.length()).lookingAt() && !ORDINARY.matcher(name).lookingAt())) personAction = true;
                    }
                }
                if (!fieldStarts.get(start) && !personAction) {
                    int lineStart = text.lastIndexOf('\n', start - 1) + 1;
                    int lineEnd = text.indexOf('\n', end);
                    if (lineEnd < 0) lineEnd = text.length();
                    boolean alone = text.substring(lineStart, start).isBlank()
                            && text.substring(end, lineEnd).matches("[\\h。.!！?？]*");
                    var header = LIST_HEADER.matcher(text).region(Math.max(lineStart, start - 500), start);
                    boolean list = false;
                    while (header.find()) {
                        list = !text.substring(header.end(), start).matches(".*[:：（(].*");
                    }
                    if (Pattern.compile("\\h*[:：]").matcher(text).region(end, text.length()).lookingAt()) list = false;
                    if (!alone && !list) continue;
                }
                if (!allowsOccurrence(text, start, end, protectedText)) continue;
                result.add(new Span(start, end));
                // 「李英才诉称」 ends cleanly after 李英 and after 李英才: hide the longer one, and know both.
                if (!boundary && endsCleanlyLater(text, start, end, protectedText)) result.add(new Span(start, end + 1));
                break;
            }
        }
        return result;
    }
}
