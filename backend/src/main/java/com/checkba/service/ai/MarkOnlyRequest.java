// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 合同审查里，律师是不是<b>只</b>要求标出问题（dev-board#2826）。
 *
 * <p><b>白名单剩余法</b>：把审查、标注、立场、「不要改」和虚词逐个去掉，一个字都不剩才算。不去列「改」的说法——
 * 「违约金定为 5%」「划掉第 8 条」「make the cap 10%」列不完，漏一个就会把律师真要的修改拒掉。
 * 拿不准一律不算，回到原来的行为。新增词时只加不可能单独构成修改要求的词。
 */
final class MarkOnlyRequest {

    private static final int F = Pattern.CASE_INSENSITIVE;
    /** 「不要改」：否定词与「改」之间只许夹固定的宾语，「别客气直接改」「发现不对直接改」不算。 */
    private static final String OBJECT = "(?:正文|原文|合同|协议|条款|文字|内容|文本|文件)";
    private static final Pattern NO_CHANGE = Pattern.compile(
            "(?:请)?(?:不要|不用|别|勿|无需|不必|不需要|先不要|先不|先别|暂不|不)(?:直接|先|再)?(?:对" + OBJECT + "|" + OBJECT + ")?(?:做|作|进行)?(?:任何)?"
                    + "(?:改动|修改|修订|更改|改|动)" + OBJECT + "?(?=[\\s，,。；;！!、]|$)"
                    + "|" + OBJECT + "(?:本身)?(?:不要|不用|别|不)(?:改动|修改|改|动)(?=[\\s，,。；;！!、]|$)"
                    + "|\\b(?:do not|don['’]?t|without|no)\\s+(?:mak(?:e|ing)\\s+)?(?:any\\s+)?(?:edits?|editing|changes?|changing|modify(?:ing)?|modifications?|amend(?:ing|ments?)?|revis(?:e|ing|ions?)|touch(?:ing)?|alter(?:ing)?)"
                    + "(?:\\s+(?:to|the|any|of|text|contract|agreement|document|wording|body))*\\s*(?=[.,;!]|$)", F);
    /** 作名词用的「修改建议」「需要修改的地方」。 */
    private static final Pattern CHANGE_AS_NOUN = Pattern.compile(
            "(?:修改|修订)(?:建议|意见)(?:也)?(?:(?:写在|放在)(?:批注|旁边))?(?=里|[\\s，,。；;！!]|$)|(?:需要|应当|应该|建议)(?:修改|改)的(?:地方|条款|内容|问题)", F);
    /**
     * 合同名称：书名号、前面有空格的文件名、列得出的合同类型。名称里有「增资」「补偿」不代表要改；
     * 类型逐个列，不用「这份……合同」这种任意字——「这份帮我重写成有利的合同」会被整句吞掉。
     */
    private static final Pattern NAME = Pattern.compile(
            "《[^》]{1,60}》|(?<=\\s)(?![^\\s，,。；;]*(?:直接|帮|把|请|给我|改成|改为))(?!修订|修改|改|重写|更新|调整|完善|补)[^\\s，,。；;《》]{1,60}\\.(?:docx?|wps|pdf)(?![\\w])"
                    + "|(?<=份|审|审查|审阅|审核|看|一下)补充协议|(?:增资|补偿|股权|转让|买卖|采购|设备|租赁|房屋|办公|用房|商铺|场地|车辆|软件|开发|服务|技术|咨询|保密|竞业限制|劳动|劳务|合作|框架|投资|认购|借款|贷款|担保|保证|抵押|质押"
                    + "|委托|代理|建设|工程|施工|装修|物业|许可|授权|居间|经销|合伙|股东|战略|供货|供应|销售|加工|承揽|运输|仓储|保险|和解|广告|运维){1,4}(?:合同|协议)(?:书)?", F);
    private static final Pattern MARK = Pattern.compile(
            "标出|标注|标记|标明|标一下|标上|圈出|指出|只批注|(?:加|写|用|以|做|添加)(?:上)?批注|批注(?:出|即可|就行)"
                    + "|\\b(?:mark|flag|annotate|point\\s+out|comment\\s+on|comments?\\s+only|only\\s+comments?|(?:add|with)\\s+comments?)\\b", F);

    private static final Pattern ZH = Pattern.compile("按你的判断|标注出来|标记出来|标出来|圈出来|指出来|添加批注|全部|所有|逐条|标出|标注|标记|标明|标一下|标上|圈出|指出|出来|(?:加|写|用|以|做)(?:上)?批注|批注"
            + "|审查|审阅|审核|过一遍|看一遍|检查|把关|帮我|帮忙|麻烦|一下|一遍|这份|这个|该份|合同|协议|合约|契约|条款|文件|文本|全文|整份|正文|内容|原文"
            + "|地方|之处|问题点|问题|风险点|风险|瑕疵|错误|漏洞|不利于|不利|不妥|不合理|矛盾|硬伤|即可|就行|就好|可以|谢谢|辛苦|尽快|直接|以及|可能|存在|潜在|需要注意|值得注意|注意|重点|关注|看看|主要|重要"
            + "|我方|我司|我们|咱们|甲方|乙方|丙方|买方|卖方|买受人|出卖人|出租方|承租方|出租人|承租人|委托方|受托方|委托人|受托人|披露方|接收方|投资方|投资人|发包方|承包方|双方|对方|客户|代表|站在|角度|立场|中立|都行|随便|都可以"
            + "|请|你|您|我|审|看|把|将|里|中|内|(?:合同|协议|文档|文件|正文|原文)上|有|的|处|点|都|来|对|及|和|与|或|只|仅|了|吧|呢|哦|好|嗯|在|是|从|标|边|方|甲|乙");
    /** 单词拆开就可能是另一件事的（act on、comment out），只认整个短语。 */
    private static final Pattern EN_PHRASE = Pattern.compile("\\bpoint(?:ing)?\\s+out\\b|\\bact(?:ing)?\\s+for\\b|\\bon\\s+behalf\\s+of\\b", F);
    private static final Set<String> EN = Set.of(("review check read look go through at over this the that attached a an my our contract agreement lease nda document file "
            + "clause clauses provision provisions term terms and or then please kindly can could would you for me us any all every each issue issues problem problems risk risks error errors "
            + "concern concerns mistake mistakes inconsistency inconsistencies flag mark annotate comment comments on with in as only just to it them of is are "
            + "buyer buyers seller sellers landlord tenant lessor lessee party b client side from perspective we i am represent representing thanks thank "
            + "margin potential important key main neutral either both s").split(" "));
    /** 直接打字回答「哪一方」时写的公司名：「上海那家」「某某公司」。带人称、动作的不算。 */
    private static final Pattern PARTY_NAME = Pattern.compile(
            "(?!.*(?:我|你|他|们|帮|给|把|将|让|按|请|都|全|推|偏|直接|处理|改|换|删|加|减|定|写|成|划|弄|出|为|更|修|正|补|拟|护|归|移|免|照|由|转|替|去|用|按|不|于|也|列|放|挪|到|是|了|一版|名称|支持))"
                    + "(?:[\\u4e00-\\u9fa5（）()]{2,30}(?:有限公司|有限责任公司|股份公司)|[\\u4e00-\\u9fa5]{1,8}(?:那家|这家))");
    private static final Pattern EDIT_IN_OPTION = Pattern.compile("改|修订|修正|替换|删|\\b(?:edit|chang|revis|redlin|fix)\\w*", F);

    private MarkOnlyRequest() {
    }

    /**
     * @param instructions 律师到现在为止的全部指令：原请求、对提问的回答、插话
     * @param typedReply   直接打字回答提问的那一条；没有为 null
     */
    static boolean matches(List<String> instructions, String typedReply) {
        boolean marks = false;
        for (String instruction : instructions) {
            boolean card = AskUserQuestion.isAnswerMessage(instruction);
            for (String line : instruction.split("\\R")) {
                String said = line.strip();
                if (card) {
                    // 标签与 Question 一行不是律师的话；选项是模型写、律师点的，只看有没有「改」
                    if (said.startsWith("<ask_user_answer") || said.startsWith("</ask_user_answer") || said.startsWith("Question:") || said.equals("Selected:")) continue;
                    if (said.startsWith("- ")) {
                        if (EDIT_IN_OPTION.matcher(said).find()) return false;
                        continue;
                    }
                    said = said.replaceFirst("^Other:\\s*", "");
                }
                if ((card || instruction.equals(typedReply)) && PARTY_NAME.matcher(said.replaceAll("[。.！!\\s]+$", "")).matches()) continue;
                if (!nothingElse(said)) return false;
                marks |= MARK.matcher(said).find();
            }
        }
        return marks;
    }

    /** 去掉认得的说法之后什么都不剩。 */
    private static boolean nothingElse(String said) {
        String rest = NAME.matcher(said).replaceAll(" ");
        rest = NO_CHANGE.matcher(rest).replaceAll(" ");
        rest = CHANGE_AS_NOUN.matcher(rest).replaceAll(" ");
        rest = EN_PHRASE.matcher(rest).replaceAll(" ");
        rest = ZH.matcher(rest).replaceAll(" ");
        for (String word : rest.split("[^\\p{L}\\p{N}%]+")) {
            if (!word.isEmpty() && !EN.contains(word.toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }
}
