// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 合同审查里，律师要的是只写批注，还是可以改正文（dev-board#2826）。
 *
 * <p>三种结论，以最后一次表态为准：{@link Decision#EDIT} 只在听到明白的修改要求时给；{@link Decision#MARK} 是说了只标注或不要改；
 * 其余都是 {@link Decision#UNCLEAR}——改正文的工具不给，由 AI 问一句。判错的代价不对称：多问一句只费几秒，
 * 没让改却改了合同，律师就不敢再用。所以同一小句里有否定、条件、「我自己改」的，一律不算修改要求。
 */
final class MarkOnlyRequest {

    enum Decision { MARK, EDIT, UNCLEAR }

    private static final int F = Pattern.CASE_INSENSITIVE;

    // ---- 听出「改」「不改」「只批注」

    /** 繁体写法先换成简体；只换判断用得到的字。 */
    private static final String TRAD = "註標條刪訂動寫換為將開請幫別後時審閱協議這們應該須內記並調減擬補劃義從準錯誤說對還來處";
    private static final String SIMP = "注标条删订动写换为将开请帮别后时审阅协议这们应该须内记并调减拟补划义从准错误说对还来处";
    /** 引号里的是合同原文或举例，文件名里的「修订版」也不是要求。 */
    private static final Pattern QUOTED = Pattern.compile("《[^》]{1,80}》|「[^」]*」|“[^”]*”|\"[^\"\\n]*\"|(?<![^\\s，,。；;、《》()（）])(?!直接|帮|把|请|改|修改|修订(?!版)|标|指出|圈)[^\\s，,。；;、《》()（）]{1,80}\\.(?:docx?|wps|pdf)(?![\\w])", F);
    private static final Pattern CLAUSE = Pattern.compile("[，,。；;！!:：\\n—–…()（）]+|\\s-+\\s|(?<=[？?])|\\.(?=\\s|$)");
    /** 「别只写批注」「not just comments」：批注之外还要别的，不是「不要」。 */
    private static final Pattern MORE_THAN_COMMENTS = Pattern.compile(
            "(?:不要|不用|别|不能|不)(?:再)?(?:光|只|仅|单)[^，,。；;]{0,6}?(?:批注|标注|标)|除了[^，,。；;]{0,30}?(?:批注|标注|标出)[^，,。；;]{0,20}?(?:之外|以外|外)"
                    + "|\\b(?:don['’]?t|do\\s+not|not)\\s+(?:just|only|merely)\\s+(?:leave|add|write|make|give\\s+me|want|need)?\\s*(?:margin\\s+)?(?:comments?|notes?|annotations?)|rather\\s+than\\s+(?:just\\s+)?(?:comments?|notes?)", F);
    /** 「其他条款别动」只管其余部分。 */
    private static final Pattern REST_UNCHANGED = Pattern.compile(
            "(?:其他|其它|其余|别的|剩下)[^，,。；;]{0,8}?(?:不要|不用|别|不|勿|保持)[^，,。；;]{0,6}|(?:不要|不用|别|勿)[^，,。；;]{0,3}(?:其他|其它|其余|别的)[^，,。；;]{0,6}"
                    + "|\\b(?:leave|keep)\\s+(?:the\\s+rest|everything\\s+else|all\\s+other\\s+\\w+)[^,.;]*|(?:do\\s+not|don['’]?t|without)\\s+(?:chang|touch|alter|edit|modify)\\w*\\s+(?:the\\s+rest|anything\\s+else|other)[^,.;]*", F);
    private static final String ZH_VERB = "(?:改|修订|修正|修改|动|碰|删|重写|留痕|track|redline)";
    private static final Pattern NOT_CHANGE = Pattern.compile(
            "(?:不要|不用|别|勿|无需|不必|不需要(?!的)|不能|不许|不得|不可以?|暂不|先不)(?:直接|再|先|帮我|给我|自己|随便|擅自|暂时|现在|急着|对|把|将|在|去|做|作|进行|任何|开启|开|用|更|正文|正纹|原文件|原文|原稿|文件|文档|合同|协议|条款|内容|文字|文本|本身|上|里|的|\\s)*" + ZH_VERB
                    + "|(?:正文|原文|原稿|原件|合同|文字|条款|文件|内容)[^，,。；;]{0,8}?(?:不要|不用|别|不|勿)(?:做|作|再|先|去|直接)*(?:改|动|变|碰|修)|不(?:做|作)?(?:任何)?(?:改动|修改|修订|改(?:正文|原文|合同)|动(?:字|正文|原文|原稿|手))|一字不|保持[^，,。；;]{0,10}(?:原样|不变|不动)"
                    + "|\\b(?:do\\s+not|don['’]?t|never|without|no|not|hold\\s+off(?:\\s+on)?|avoid|refrain\\s+from|aren['’]?t\\s+allowed\\s+to|nothing)\\b[^,.;]{0,25}?\\b(?:edit|chang|modif|amend|revis|touch|alter|redlin|rewrit|reword|track)\\w*"
                    + "|\\b(?:keep|leave)\\b[^,.;]{0,40}\\b(?:intact|clean|untouched|unchanged|as\\s+is|as\\s+it\\s+is)\\b", F);
    private static final Pattern ONLY_COMMENTS = Pattern.compile(
            "(?:只|仅|先|暂时|光)[^，,。；;]{0,12}?(?:批注|标注|标出|标记|圈出)|批注[^，,。；;]{0,14}?(?:就行|即可|就好|就可以|就够)|(?:标出|标注|标记|圈出|指出|列出)[^，,。；;]{0,8}?(?:就行|即可|就好|就可以)"
                    + "|(?:只|仅)(?:给|要|写|出|提)[^，,。；;]{0,8}?(?:建议|意见)|\\bcomments?[-\\s]only\\b|\\bonly\\b[^,.;]{0,30}\\bcomments?\\b|\\bjust\\b[^,.;]{0,40}\\b(?:comments?|annotat\\w+|flag|mark|call\\s+out)\\b|\\bcomments?\\b[^,.;]{0,30}\\bonly\\b", F);
    private static final Pattern MARK = Pattern.compile(
            "标出|标注|标记|标明|标清|标一下|标上|圈出|指出|批注|批住|备注|\\b(?:flag|annotat\\w*|point(?:ing)?\\s+out|call(?:ing)?\\s+out|mark(?:ing)?(?!\\s*up)|com[men]{1,4}t(?:s|ing)?)\\b", F);
    /** 这一小句里有否定、条件、由别人来做，或者是在问：里面的「改」不是要求。 */
    private static final Pattern NOT_A_REQUEST = Pattern.compile(
            "不要|不用|别(?!处)|勿|无需|不必|不需要|不能|不许|不得|暂不|先不|暂时|没有?|是否|要不要|能不能|可不可以|怎么|如何|哪|什么|为何|吗|呢|(?:之|以|确认|签字|同意|批准)后(?!直接)|等我|等[^，,。；;]{1,12}后|如果|要是|假如|若|除非|明天|下次|回头|我自己|我来|我们自己|由我|自行|让对方|对方(?:自己|已经?|刚|把|将|在|给|提)|[甲乙丙买卖]方(?:把|将)|他们|擅自|有权|应当|须|未经|刚才?改|改过(?!来)|改了很多"
                    + "|\\b(?:not|don['’]?t|never|without|no|nothing|hold\\s+off|avoid|refrain|unless|until|before|after|once|if|whether|when|later|tomorrow|myself|ourselves|i['’]ll|i\\s+will|we['’]ll|we\\s+will|they|he|she|already|instead\\s+of)\\b", F);
    /** 「需要改的地方」「修改建议」：名词或转述，先去掉。 */
    private static final Pattern CHANGE_TALK = Pattern.compile(
            "(?:需要|需|应该|应|该|要|建议|值得|待|必须|还得|得|可以|能|可|拟|被|漏|所)(?:作|做|进一步|直接)?(?:修改|修订|修正|改|删|重写|调整|替换|补充|新增|增加|明确|完善)[^，,。；;、]{0,8}?(?:的|之处|处|事项|文本|措辞)|(?:修改|修订|修正|调整|完善)(?:的)?(?:建议|意见|思路|方向|方案|文本|之处|处|要点|理由|说明|事项|幅度|稿|版)"
                    + "|(?:修改|删|改(?![成为])|重写|调整)[^，,。；;、]{0,6}?的(?:地方|条款|内容|问题|句子|部分|事项|字眼|表述|位置|理由|原因|建议)|(?:需要|需|应该|应|该|要|建议|待|必须|还得|能否|是否)(?:修改|修订|修正|改|删|重写|调整|替换)", F);
    private static final String ZH_EDIT = "(?:修改|修订|修正|改写|改正|改好|改掉|改了|改成|改为|改到|改|重写|重拟|替换|换成|删掉|删除|删去|删|划掉|去掉|调整|优化|补上|delete|revise|redline|edit|fix|amend)";
    private static final Pattern ZH_REQUEST = Pattern.compile(
            "直接[^，,。；;]{0,16}?" + ZH_EDIT + "|(?:开|用|开启|打开|以)[^，,。；;]{0,6}?(?:修订|留痕|track\\s*changes?|追踪)|(?:把|将)[^，,。；;]{1,60}?" + ZH_EDIT + "|(?:帮我|帮忙|请|给我|麻烦你?|顺手|顺便|一并|并|然后|后|再|都|全部?)" + ZH_EDIT
                    + "|(?:改成|改为|改到|换成|替换成|调整为|调到|降到|降为|提高到|定为|统一到|统一为|删掉|删除|删去|划掉)[^，,。；;]+|(?:按|照|根据)[^，,。；;]{0,16}?" + ZH_EDIT + "|^\\s*" + ZH_EDIT + "|(?:出|做)(?:个|一)?(?:版|轮|份)?\\s*(?:修订版|修订|改稿|(?:full\\s+)?redline)"
                    + "|(?:加|加上|增加|补充|新增|插入)[^，,。；;]{0,3}?一?(?:条|款|句)|有问题[^，,。；;]{0,4}?(?:修订|修改|改)|留痕(?:改|修)|(?:改|修)吧|(?<!审)(?:改|修改|修订)一(?:下|版|改|遍)", F);
    private static final String EN_EDIT = "(?:edit|change|redline|revise|rewrite|reword|rephrase|replace|delete|remove|strike|tighten|fix|amend|modify|update|insert|cut|cap|narrow"
            + "|make\\s+(?:the|all|those|these|your)\\s+(?:\\w+\\s+)?(?:changes?|edits?|revisions?)|(?:apply|use|turn\\s+on|make)\\s+track(?:ed)?[-\\s]changes?|mark\\s*up\\s+[^,.;]{0,40}track(?:ed)?[-\\s]changes?|(?:do|prepare|produce|send\\s+me|give\\s+me|need|provide)\\s+a\\s+(?:\\w+\\s+)?redlin(?:e|ed))";
    private static final Pattern EN_REQUEST = Pattern.compile(
            "^(?:\\s|please|pls|plz|kindly|just|now|then|and|also|so|ok|okay|yes|actually|literally|directly|go\\s+ahead(?:\\s+and)?|(?:could|can|would|will)\\s+(?:you|u)|i(?:['’]d|\\s+would)\\s+like\\s+you\\s+to|i\\s+(?:want|need)\\s+you\\s+to)*\\b(?:" + EN_EDIT + "|(?:apply|implement|incorporate)\\s+(?:all\\s+)?(?:the|your|these|those)\\s+(?:\\w+\\s+)?(?:comments?|suggestions?|changes?))\\b", F);
    /** 「review it and fix it」：and 后面另起的动作；前面有 should、what、to 的是在讲该改什么。 */
    private static final Pattern EN_SECOND_REQUEST = Pattern.compile("^(?!.*\\b(?:should|shuld|need|needs|must|ought|to|which|what|where|how|that|would|we|require)\\b.*\\band\\b).*\\band\\s+(?:(?:please|then|also|actually|directly|just|go\\s+ahead\\s+and)\\s+)*" + EN_EDIT + "\\b", F);
    /** 「delete comment 3」改的是批注，不是正文。 */
    private static final Pattern EDITS_COMMENTS = Pattern.compile("\\b" + EN_EDIT + "\\s+(?:the|your|my|all|those|these)?\\s*(?:\\w+\\s+)?comments?\\b", F);
    /** 在讲对方改过的地方。 */
    private static final Pattern OTHERS_CHANGES = Pattern.compile("他们|对方(?:把|将|改|在|自己|已经?|刚|提|给)|改了很多|改过(?!来)|\\b(?:they|their|he|she|already)\\b", F);
    /** 又要标又要改，挤在一个小句里：「做批注和修订」「flag the risks and add a clause」。 */
    private static final Pattern MARKS_AND_CHANGES = Pattern.compile(
            "(?:和|及|与|并|加|\\+|、|后|\\s)\\s*(?:帮我|直接|请)?(?:修|改)(?!版|稿)|标[^，,。；;]{0,6}?(?:改动|修订)"
                    + "|\\band\\s+(?:add\\s+(?!(?:\\w+\\s+){0,3}(?:comment|note|annotation))|draft|act\\s+on|comment\\s+out)|\\b(?:mark|annotate)\\s+(?:your|the|all|any)\\s+(?:changes|edits|revisions)|\\bmark\\s+(?:it|this|them|everything)\\s+up\\b|\\bresolve\\b|^\\s*tracked\\s+changes", F);
    /** 「按批注修改」里的批注是依据，不是要做的事；对方的批注也不是；「don't hesitate to」不是「不要」。 */
    private static final Pattern NOT_THE_TASK = Pattern.compile("(?:(?<=按)|(?<=按照)|(?<=依照)|(?<=根据))[^，,。；;]{0,8}?(?:批注|标注|标出|标记)(?:的)?|(?:对方|他们)的?批注|(?:do\\s+not|don['’]?t)\\s+hesitate\\s+to|feel\\s+free\\s+to|their\\s+comments?", F);
    /** 提到了动手，但说不准是不是要求：不猜，问。 */
    private static final Pattern WEAK_CHANGE = Pattern.compile(
            "改|修订|修正|修一|我修|优化|删|划掉|换成|换为|加(?!盖|批|上批|注)|增加|补充|补上|降|减|调到|调整|定为|弄|搞|处理|统一到|统一为|更名|变更|更正|应为|应是|标为|写上|写进|放在正文|上正文|列上|放宽|转移|推给|挪|都给|重拟|起草|翻译|出个|少了"
                    + "|\\b(?:edit|chang|redlin|revis|rewrit|reword|replac|delet|remov|strik|tighten|fix|amend|modif|updat|insert|resolv|draft|translat|mark\\s*up|act\\s+on|comment\\s+out|set|make|reduce|increase|add(?!\\w*\\s+(?:\\w+\\s+)?comments?))\\w*", F);
    /** 收回前一句：「等等，先别急着定」「not sure」。 */
    private static final Pattern TAKEN_BACK = Pattern.compile("等等|等一下|先别急|不确定|再想想|算了|\\b(?:wait|hold\\s+on|not\\s+sure|scratch\\s+that|never\\s*mind|on\\s+second\\s+thought)\\b", F);
    /** 问题卡的选项是模型写的短语，没有「请」「直接」这些字，出现「改」就算。 */
    private static final Pattern EDIT_IN_OPTION = Pattern.compile("改|修订|修正|替换|删|留痕|\\b(?:edit|chang|revis|redlin|fix|rewrit|amend|track)\\w*", F);

    // ---- 只有标注、立场和虚词的句子：不用猜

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
    private static final Pattern ZH = Pattern.compile("按你的判断|标注出来|标记出来|标出来|圈出来|指出来|添加批注|全部|所有|逐条|标出|标注|标记|标明|标一下|标上|圈出|指出|出来|(?:加|写|用|以|做)(?:上)?批注|批注"
            + "|审查|审阅|审核|过一遍|看一遍|检查|把关|帮我|帮忙|麻烦|一下|一遍|这份|这个|该份|合同|协议|合约|契约|条款|文件|文本|全文|整份|正文|内容|原文"
            + "|地方|之处|问题点|问题|风险点|风险|瑕疵|错误|漏洞|不利于|不利|不妥|不合理|矛盾|硬伤|即可|就行|就好|可以|谢谢|辛苦|尽快|直接|以及|可能|存在|潜在|需要注意|值得注意|注意|重点|关注|看看|主要|重要"
            + "|我方|我司|我们|咱们|甲方|乙方|丙方|买方|卖方|买受人|出卖人|出租方|承租方|出租人|承租人|委托方|受托方|委托人|受托人|披露方|接收方|投资方|投资人|发包方|承包方|双方|对方|客户|代表|站在|角度|立场|中立|都行|随便|都可以"
            + "|请|你|您|我|审|看|把|将|里|中|内|(?:合同|协议|文档|文件|正文|原文)上|有|的|处|点|都|来|对|及|和|与|或|只|仅|了|吧|呢|哦|好|嗯|在|是|从|标|边|方|甲|乙");
    /** 单词拆开就可能是另一件事的（act on、comment out），只认整个短语。 */
    private static final Pattern EN_PHRASE = Pattern.compile("\\bpoint(?:ing)?\\s+out\\b|\\bact(?:ing)?\\s+for\\b|\\bon\\s+behalf\\s+of\\b", F);
    private static final Set<String> EN = Set.copyOf(java.util.Arrays.asList(("review check read look go through at over this the that attached a an my our contract agreement lease nda document file "
            + "clause clauses provision provisions term terms and or then please kindly can could would you for me us any all every each issue issues problem problems risk risks error errors "
            + "concern concerns mistake mistakes inconsistency inconsistencies flag mark annotate comment comments on with in as only just to it them of is are "
            + "buyer buyers seller sellers landlord tenant lessor lessee party b client side from perspective we i am represent representing thanks thank "
            + "margin potential important key main neutral either both s go ahead your own judgement judgment behalf").split(" ")));
    /** 直接打字回答「哪一方」时写的公司名：「上海那家」「某某公司」。带人称、动作的不算。 */
    private static final Pattern PARTY_NAME = Pattern.compile(
            "(?!.*(?:我|你|他|们|帮|给|把|将|让|按|请|都|全|推|偏|直接|处理|改|换|删|加|减|定|写|成|划|弄|出|为|更|修|正|补|拟|护|归|移|免|照|由|转|替|去|用|按|不|于|也|列|放|挪|到|是|了|一版|名称|支持))"
                    + "(?:[\\u4e00-\\u9fa5（）()]{2,30}(?:有限公司|有限责任公司|股份公司)|[\\u4e00-\\u9fa5]{1,8}(?:那家|这家))");
    /** 问题卡里回答「代表哪一方」的选项，常带着公司名或说明。 */
    private static final Pattern SIDE = Pattern.compile("[甲乙丙丁买卖双]方|出租|承租|受让|出让|转让方|特许|委托|受托|中立|\\b(?:buyer|seller|customer|supplier|landlord|tenant|party|licensor|licensee|franchis\\w+|neutral)\\b", F);

    private MarkOnlyRequest() {
    }

    /**
     * @param instructions 律师到现在为止的全部指令：原请求、对提问的回答、插话
     * @param typedReply   直接打字回答提问的那一条；没有为 null
     */
    static Decision decide(List<String> instructions, String typedReply) {
        Decision decided = Decision.UNCLEAR;
        for (String instruction : instructions) {
            Decision now = AskUserQuestion.isAnswerMessage(instruction) ? card(instruction) : said(instruction, instruction.equals(typedReply));
            if (now != null) decided = now;
        }
        return decided;
    }

    /**
     * 到现在为止说的只是「审这份合同、标出问题」和代表哪一方，没有别的事要做、要答。
     * 拿不准时返回 false：多走一轮模型，不会漏掉律师的另一个要求。
     */
    static boolean onlyReview(List<String> instructions, String typedReply) {
        for (String instruction : instructions) {
            boolean card = AskUserQuestion.isAnswerMessage(instruction), options = card;
            for (String line : instruction.split("\\R")) {
                String said = line.strip();
                if (card && (said.startsWith("<ask_user_answer") || said.startsWith("</ask_user_answer") || said.startsWith("Question:") || said.equals("Selected:"))) continue;
                if (options && said.startsWith("- ")) {
                    String label = said.substring(2);
                    if (nothingElse(label) || option(label) != null || SIDE.matcher(label).find()) continue;
                    return false;
                }
                options = false;
                if (card) said = said.replaceFirst("^Other:\\s*", "");
                boolean party = (card || instruction.equals(typedReply)) && PARTY_NAME.matcher(said.replaceAll("[。.！!\\s]+$", "")).matches();
                if (!party && !nothingElse(said)) return false;
            }
        }
        return true;
    }

    /** 标签与 Question 一行不是律师的话；自己写的「Other」比点的选项更算数。 */
    private static Decision card(String answer) {
        Decision chosen = null;
        StringBuilder own = new StringBuilder();
        boolean options = true;
        for (String line : answer.split("\\R")) {
            String said = line.strip();
            if (said.startsWith("<ask_user_answer") || said.startsWith("</ask_user_answer") || said.startsWith("Question:") || said.equals("Selected:")) continue;
            if (options && said.startsWith("- ")) {
                Decision option = option(said.substring(2));
                if (option != null) chosen = chosen != null && chosen != option ? Decision.UNCLEAR : option;
                continue;
            }
            options = false;
            own.append(said.replaceFirst("^Other:\\s*", "")).append('\n');
        }
        Decision written = own.toString().isBlank() ? null : said(own.toString().strip(), true);
        return written != null ? written : chosen;
    }

    private static Decision option(String label) {
        if (said(label, false) == Decision.EDIT) return Decision.EDIT;
        String said = CHANGE_TALK.matcher(plain(label)).replaceAll(" ");
        if (NOT_CHANGE.matcher(said).find() || ONLY_COMMENTS.matcher(said).find()) return Decision.MARK;
        if (EDIT_IN_OPTION.matcher(said).find()) return NOT_A_REQUEST.matcher(said).find() ? Decision.UNCLEAR : Decision.EDIT;
        return MARK.matcher(said).find() ? Decision.MARK : null;
    }

    /** 这段话对「能不能改正文」怎么说；没有提到返回 null。 */
    private static Decision said(String text, boolean reply) {
        if (reply && PARTY_NAME.matcher(text.replaceAll("[。.！!\\s]+$", "")).matches()) return null;
        String plain = plain(text);
        if (nothingElse(text)) return NO_CHANGE.matcher(text).find() || MARK.matcher(plain).find() ? Decision.MARK : null;
        String rest = REST_UNCHANGED.matcher(MORE_THAN_COMMENTS.matcher(NOT_THE_TASK.matcher(plain).replaceAll(" ")).replaceAll(" ")).replaceAll(" ");
        boolean request = false, weak = false;
        for (String clause : CLAUSE.split(rest)) {
            String c = CHANGE_TALK.matcher(clause).replaceAll(" ");
            boolean marks = MARK.matcher(c).find();
            boolean english = EN_REQUEST.matcher(c).find() && !EDITS_COMMENTS.matcher(c).find();
            boolean wanted = english || ZH_REQUEST.matcher(c).find() || EN_SECOND_REQUEST.matcher(c).find();
            weak |= marks ? wanted || MARKS_AND_CHANGES.matcher(c).find() : WEAK_CHANGE.matcher(c).find() && !OTHERS_CHANGES.matcher(c).find();
            boolean asks = c.contains("？") || c.contains("?") && !c.strip().matches("(?i)(?:could|can|would|will)\\b.*");
            // 同一小句里又标又改，多半在讲「该改什么」；英文以动词开头的祈使句除外
            request |= wanted && (!marks || english) && !asks && !NOT_A_REQUEST.matcher(c).find();
        }
        boolean onlyMark = NOT_CHANGE.matcher(rest).find() || ONLY_COMMENTS.matcher(rest).find();
        if (request) return onlyMark ? Decision.UNCLEAR : Decision.EDIT;
        if (onlyMark) return Decision.MARK;
        if (weak || TAKEN_BACK.matcher(plain).find()) return Decision.UNCLEAR;
        return MARK.matcher(rest).find() ? Decision.MARK : null;
    }

    private static String plain(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (char ch : text.toCharArray()) {
            int at = TRAD.indexOf(ch);
            out.append(at < 0 ? ch : SIMP.charAt(at));
        }
        return QUOTED.matcher(out).replaceAll(" X ");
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
