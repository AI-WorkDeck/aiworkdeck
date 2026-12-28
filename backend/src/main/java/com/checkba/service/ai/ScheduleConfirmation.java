// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;
import com.checkba.service.ai.tools.TaskTools;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.assistant.AssistantPrompt;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 日程确认卡（dev-board#2895）：用户没要求记日程、模型却调了 {@code task_create} 时，同一条回复里的几条合成一张卡，
 * 点「确认」才写库。先存后标记不行：自托管时案件的客户成员当场就看得到。
 *
 * <p>出卡前让 {@code task_create} 自己走一遍全部检查（{@link #propose}），只是最后不写库、把条目交回来；
 * 确认后按卡上的参数与案件再走一遍（{@link #confirmed}），这次写。MCP 等不经编排器的调用两态都没有，行为不变。
 */
public final class ScheduleConfirmation {

    public static final String TOOL = "task_create";

    private static final int NOTES_SHOWN = 120;

    private ScheduleConfirmation() {}

    /**
     * 卡上的一条。projectId 为 null = 没有解析到（只会出现在桩掉工具的回放里）。
     * computed = 出卡时服务端查到 deadline_compute 真的算出过这一天（不是模型自称的）。
     */
    public record Entry(String title, LocalDate date, LocalTime time, String notes, Long projectId, String projectName,
                        boolean computed) {}

    /** 挂起的一条：模型给的原参数 + 卡上写明的案件 + 服务端核实过的计算日期（没有就是 null）。 */
    record Item(String argsJson, Long projectId, LocalDate computedDate) {}

    private static final ThreadLocal<List<Entry>> PROPOSING = new ThreadLocal<>();
    private static final ThreadLocal<Item> CONFIRMED = new ThreadLocal<>();

    /** 只核对、不写库地跑一次工具；collected 收到它交回的条目。 */
    static <T> T propose(List<Entry> collected, Supplier<T> call) {
        PROPOSING.set(collected);
        try {
            return call.get();
        } finally {
            PROPOSING.remove();
        }
    }

    /** 用户确认过的一条：写进卡上写明的那个案件。 */
    static <T> T confirmed(Item item, Supplier<T> call) {
        CONFIRMED.set(item);
        try {
            return call.get();
        } finally {
            CONFIRMED.remove();
        }
    }

    public static boolean proposing() {
        return PROPOSING.get() != null;
    }

    public static void collect(Entry entry) {
        PROPOSING.get().add(entry);
    }

    public static Long confirmedProject() {
        Item item = CONFIRMED.get();
        return item == null ? null : item.projectId();
    }

    /** 正在写的这一条，出卡时核实过的计算日期。算过的记录只在内存里，重启后靠它，用户点了确认才不会落空。 */
    public static boolean confirmedAsComputed(LocalDate date) {
        Item item = CONFIRMED.get();
        return item != null && date != null && date.equals(item.computedDate());
    }

    /** 卡片；写不下时抛 IllegalArgumentException（不截掉任何一条）。 */
    static AskUserQuestion question(List<Entry> entries, String id) {
        StringBuilder q = new StringBuilder(entries.size() == 1
                ? LangText.of("要把这一项加到日程吗？", "Add this item to the schedule?")
                : LangText.of("要把这 " + entries.size() + " 项加到日程吗？", "Add these " + entries.size() + " items to the schedule?"));
        for (Entry e : entries) {
            q.append("\n\n").append(AssistantPrompt.oneLine(e.title(), 500)).append('\n').append(TaskTools.weekdayDate(e.date()));
            if (e.time() != null) q.append(' ').append(e.time());
            if (e.projectName() != null && !e.projectName().isBlank()) q.append(" · ").append(AssistantPrompt.oneLine(e.projectName(), 80));
            if (e.notes() != null && !e.notes().isBlank()) {
                q.append('\n').append(LangText.of("备注：", "Notes: ")).append(AssistantPrompt.oneLine(e.notes(), NOTES_SHOWN));
            }
        }
        JSONArray options = new JSONArray();
        options.add(new JSONObject()
                .set("label", LangText.of(AssignmentConfirmation.CONFIRM_ZH, AssignmentConfirmation.CONFIRM_EN))
                .set("description", LangText.of("加到日程", "Add to the schedule")));
        options.add(new JSONObject()
                .set("label", LangText.of(AssignmentConfirmation.CANCEL_ZH, AssignmentConfirmation.CANCEL_EN))
                .set("description", LangText.of("不加", "Do not add")));
        return AskUserQuestion.of(q.toString(), options.toString(), false,
                LangText.of(DestructiveConfirmation.HEADER_ZH, DestructiveConfirmation.HEADER_EN), id).withoutOther();
    }

    /** 工具没把条目交回来（回放评测里工具是桩）：按模型给的参数写卡。 */
    static Entry fromArgs(String argsJson) {
        JSONObject args;
        try {
            args = JSONUtil.parseObj(argsJson);
        } catch (RuntimeException e) {
            args = new JSONObject();
        }
        LocalDate date = null;
        LocalTime time = null;
        try {
            date = LocalDate.parse(args.getStr("dueDate", "").strip());
        } catch (RuntimeException ignored) { /* 没有可读的日期 */ }
        try {
            time = LocalTime.parse(args.getStr("dueTime", "").strip());
        } catch (RuntimeException ignored) { /* 全天 */ }
        return new Entry(args.getStr("title", ""), date, time, args.getStr("notes"), null, args.getStr("project"), false);
    }

    /** 挂起的内容：几条原参数，和同一条回复里因为等确认而没有执行的其他调用。 */
    static String pendingArgs(List<Item> items, List<String> notRun) {
        JSONArray list = new JSONArray();
        for (Item i : items) {
            list.add(new JSONObject().set("args", i.argsJson()).set("projectId", i.projectId())
                    .set("computedDate", i.computedDate() == null ? null : i.computedDate().toString()));
        }
        return new JSONObject().set("items", list).set("notRun", new JSONArray(notRun)).toString();
    }

    static List<Item> items(String pendingArgs) {
        List<Item> out = new ArrayList<>();
        for (Object o : JSONUtil.parseObj(pendingArgs).getJSONArray("items")) {
            JSONObject i = (JSONObject) o;
            String computed = i.getStr("computedDate");
            out.add(new Item(i.getStr("args"), i.getLong("projectId"), computed == null ? null : LocalDate.parse(computed)));
        }
        return out;
    }

    /** 给模型：同一条回复里还有哪些调用没执行；没有就是空串。 */
    static String notRunNote(String pendingArgs) {
        JSONArray notRun = JSONUtil.parseObj(pendingArgs).getJSONArray("notRun");
        return notRun == null || notRun.isEmpty() ? ""
                : "\n同一条回复里的这些调用因为等用户确认没有执行，仍需要就重新调用：" + String.join("、", notRun.toList(String.class)) + "。";
    }

    /** 几条里有一条没过检查：不出缺了它的卡，其余的也先不写。 */
    static String heldBack() {
        return LangText.of("错误：同一批里有事项没通过检查，这一条也还没有创建。改好出错的那条后，把这些事项一起重新提交。",
                "Error: another item in this batch did not pass the checks, so this one was not created either. "
                        + "Fix that one and submit these items again together.");
    }

    static String tooMany() {
        return LangText.of("错误：事项太多，一张确认卡写不下，都没有创建。请分几次提交，每次少几条。",
                "Error: too many items for one confirmation card; none was created. Submit them in smaller groups.");
    }

    /** 交办运行里没人能点确认，交办内容也没要求记日程。 */
    static String unattendedRefusal() {
        return LangText.of("这次运行不能往日程里加事项。请把这些日期写在结果里，由用户决定要不要加。",
                "This run cannot add items to the schedule. List these dates in the result instead, and the user will decide.");
    }
}
