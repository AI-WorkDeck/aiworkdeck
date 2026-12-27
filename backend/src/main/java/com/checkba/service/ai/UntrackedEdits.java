// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 电脑版编辑器里留不下修订痕迹的文档（dev-board#2839）：编辑器拒写之后问律师一次，并记住答复。
 *
 * <p>「直接改」对这段对话里的这份文件一直有效；「只写批注」「不要动」只管答复的那一轮。都只在内存里，重启后再问。
 * 问题 id 用自己的前缀：Office / WPS 窗格自己问的同类问题走同一个后端，两边不能互认。
 */
final class UntrackedEdits {

    static final String QUESTION_ID_PREFIX = "editor-track-";
    /** worker 回执里的码：开不了修订所以没写；律师已经说了不要直接改。 */
    static final String UNAVAILABLE = "TRACKING_UNAVAILABLE";
    static final String DECLINED = "TRACKING_DECLINED";

    private static final List<String> CHOICES = List.of("direct", "comments", "stop");
    private static final int MAX_REMEMBERED = 2000;
    private static final Pattern ANSWER = Pattern.compile(
            "<" + AskUserQuestion.ANSWER_TAG + " id=\"(" + QUESTION_ID_PREFIX + "[a-z0-9]{1,32})\">");
    private static final Map<String, Map<String, String>> TEXT = load();

    private record Target(String conversationId, String fileId) {}

    /** 这一轮被拒写的文件，等编排器来取。 */
    private final Map<String, String> refused = new ConcurrentHashMap<>();
    /** 只管这一轮的答复。 */
    private final Map<String, Map<String, String>> thisRun = new ConcurrentHashMap<>();
    private final Map<Target, Boolean> direct = bounded();
    private final Map<String, Target> asked = bounded();

    private static <K, V> Map<K, V> bounded() {
        return Collections.synchronizedMap(new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > MAX_REMEMBERED;
            }
        });
    }

    private static Map<String, Map<String, String>> load() {
        try (var input = UntrackedEdits.class.getResourceAsStream("/i18n/tracked-changes.json")) {
            if (input == null) throw new IllegalStateException("Tracked-change messages missing");
            return new ObjectMapper().readValue(input, new TypeReference<>() {});
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    static String text(String token) {
        return LangText.of(TEXT.get(token));
    }

    void clearForNewRun(String conversationId) {
        refused.remove(conversationId);
        thisRun.remove(conversationId);
    }

    void noteRefused(String conversationId, String fileId) {
        refused.put(conversationId, fileId);
    }

    /** 随每条编辑器命令下发：文件 id -> 律师的选择。 */
    Map<String, String> choices(String conversationId) {
        Map<String, String> out = new LinkedHashMap<>();
        synchronized (direct) {
            for (Target t : direct.keySet()) {
                if (t.conversationId().equals(conversationId)) out.put(t.fileId(), "direct");
            }
        }
        out.putAll(thisRun.getOrDefault(conversationId, Map.of()));
        return out;
    }

    /** 刚才那一步因为留不下修订而没写：给出要问律师的问题，读后即清；没有则 null。 */
    AskUserQuestion takeQuestion(String conversationId) {
        String fileId = conversationId == null ? null : refused.remove(conversationId);
        if (fileId == null) return null;
        String id = QUESTION_ID_PREFIX + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        asked.put(id, new Target(conversationId, fileId));
        var options = new cn.hutool.json.JSONArray();
        for (String choice : CHOICES) options.add(new cn.hutool.json.JSONObject().set("label", text(choice)));
        return AskUserQuestion.of(text("ask"), options.toString(), false,
                LangText.of(DestructiveConfirmation.HEADER_ZH, DestructiveConfirmation.HEADER_EN), id).withoutOther();
    }

    /**
     * 这条消息是不是对上面那个问题的答复：是就记住选择，并返回写给模型的现状（上一轮的工具回执不会带进这一轮）；不是返回 null。
     */
    String applyAnswer(String conversationId, String message) {
        Matcher answer = message == null ? null : ANSWER.matcher(message.strip());
        if (answer == null || !answer.lookingAt()) return null;
        Target target = asked.get(answer.group(1));
        String choice = choiceOf(message);
        // 重启过，或不是这段对话问的：不记选择，再改时会重新问
        if (target == null || !target.conversationId().equals(conversationId)) {
            return note("上次因为留不下修订痕迹而停下的那一步没有写入。要改就重新调用工具，需要时会再问律师。",
                    "The step that stopped because it could leave no tracked change was not written. "
                            + "Call the tool again if the edit is still wanted; the lawyer will be asked again if needed.");
        }
        if ("direct".equals(choice)) {
            direct.put(target, true);
            return note("律师选了「直接改」。停下的那一步还没有写入：现在重新调用工具完成它。这份文档里的改动不留修订痕迹，"
                            + "汇报时如实说明，不要说可以接受或拒绝修订。",
                    "The lawyer chose to edit directly. The step that stopped has NOT been written yet: call the tool again now. "
                            + "Edits in this document leave no tracked changes; say so in your report and do not say they can be accepted or rejected.");
        }
        thisRun.computeIfAbsent(conversationId, k -> new ConcurrentHashMap<>()).put(target.fileId(), choice);
        return "comments".equals(choice)
                ? note("律师选了「只写批注」。停下的那一步没有写入，正文不要改：把修改建议用批注工具写在对应位置。",
                        "The lawyer chose comments only. The step that stopped was not written. Do not change the text: "
                                + "put the suggested changes in comments at the matching places.")
                : note("律师选了「不要动」。停下的那一步没有写入。这一轮不要再改这份文档，也不要写批注。告诉律师这一步没有做；这次请求里前面已经做成的步骤照实说，不要说成都没改。",
                        "The lawyer chose to leave the document as is. The step that stopped was not written. "
                                + "Do not edit or comment on this document in this turn; tell the lawyer that this step was not done. "
                                + "If earlier steps of this request were done, say so; do not say that nothing was changed.");
    }

    private static String note(String zh, String en) {
        return LangText.of("[系统提醒] " + zh, "[System note] " + en);
    }

    /** 按钮文字任何界面语言都认；认不出、多选一律当「不要动」。 */
    private static String choiceOf(String body) {
        int at = body.indexOf("Selected:");
        List<String> labels = at < 0 ? List.of() : body.substring(at).lines()
                .filter(line -> line.startsWith("-")).map(line -> line.substring(1).strip()).toList();
        if (labels.size() != 1) return "stop";
        String label = labels.get(0);
        return CHOICES.stream().filter(c -> TEXT.get(c).containsValue(label)).findFirst().orElse("stop");
    }
}
