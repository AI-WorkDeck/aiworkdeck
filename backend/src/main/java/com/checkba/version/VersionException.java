// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

/**
 * 版本记录相关异常。调用方一律捕获后降级，不得阻断主流程。
 *
 * message 默认视为技术性内部消息（可能带 Git 术语/分支名），不得原样回显给前端——
 * VersionController 的异常处理器只会展示业务措辞。极少数消息本来就是写给律师看的
 * 业务话术（例如"当前没有进行中的工作"），需要原样展示时用 {@link #userFacing}
 * 显式标记，不靠字符串匹配去猜。
 */
public class VersionException extends RuntimeException {

    private final boolean userFacing;
    private final String kind;
    /** FOREIGN_REPOSITORY 时那个版本库目录：前端按界面语言自己组句，路径单独给（dev-board#2204）。 */
    private String repoPath;

    public VersionException(String message, Throwable cause) {
        super(message, cause);
        this.userFacing = false;
        this.kind = null;
    }

    public VersionException(String message) {
        super(message);
        this.userFacing = false;
        this.kind = null;
    }

    private VersionException(String message, Throwable cause, boolean userFacing, String kind) {
        super(message, cause);
        this.userFacing = userFacing;
        this.kind = kind;
    }

    private VersionException(String message, boolean userFacing, String kind) {
        super(message);
        this.userFacing = userFacing;
        this.kind = kind;
    }

    /** 业务性错误：message 本身就是写给律师看的话术，可以原样回显给前端。 */
    public static VersionException userFacing(String message) {
        return new VersionException(message, true, null);
    }

    /** 带底层原因的业务性错误：前端只看 message，服务端日志保留完整 cause 堆栈。 */
    public static VersionException userFacing(String message, Throwable cause) {
        return new VersionException(message, cause, true, null);
    }

    /** 版本库属于另一个项目（dev-board#2204）。 */
    public static final String KIND_FOREIGN_REPOSITORY = "FOREIGN_REPOSITORY";

    static VersionException foreignRepository(String message, String repoPath) {
        VersionException e = new VersionException(message, true, KIND_FOREIGN_REPOSITORY);
        e.repoPath = repoPath;
        return e;
    }

    public String getRepoPath() { return repoPath; }

    /** 大文件存版本时一直被另一个程序改写，这一次没有存（dev-board#2913）。 */
    public static final String KIND_FILE_CHANGING = "FILE_CHANGING";

    public static VersionException fileChanging(String fileName) {
        return new VersionException(com.checkba.service.LangText.of(
                "「" + fileName + "」正在被另一个程序改写，这次没有存成新版本。请等它写完再试",
                "Another program is still changing \"" + fileName + "\", so no new version was saved this time. "
                        + "Please try again when it has finished."), true, KIND_FILE_CHANGING);
    }

    /** 存版本的途中才冒出来的大文件：过滤器不知道它的路径，没法边复制边核对，这一次不存（dev-board#2913）。 */
    public static VersionException fileAppeared() {
        return new VersionException(com.checkba.service.LangText.of(
                "存版本时有新文件正在写入，这次没有存成新版本。请等它写完再试",
                "A new file was being written while the version was saved, so no new version was saved this time. "
                        + "Please try again when it has finished."), true, KIND_FILE_CHANGING);
    }

    /**
     * 「版本库属于另一个项目」（移走目录再重开）和「文件正在被改写」（等它写完）是律师自己能处理的话，但调用链里
     * 有不少 {@code catch (Exception) → new VersionException(...)} 的再包装，会把它们吞成笼统的「请重试」。
     * 回显前沿 cause 链找；找不到原样返回 {@code e}。
     */
    public static VersionException surfaceActionable(VersionException e) {
        for (Throwable t = e; t != null && t.getCause() != t; t = t.getCause()) {
            if (t instanceof VersionException v && (KIND_FOREIGN_REPOSITORY.equals(v.getKind())
                    || KIND_FILE_CHANGING.equals(v.getKind()))) return v;
        }
        return e;
    }

    /** What to tell the user about {@code e}: its own words where they are meant for the user, else {@code otherwise}. */
    public static String userMessage(Exception e, String otherwise) {
        if (!(e instanceof VersionException version)) return otherwise;
        VersionException shown = surfaceActionable(version);
        return shown.isUserFacing() ? shown.getMessage() : otherwise;
    }

    /**
     * 云端写权限门禁（权限代次）对不上、要律师明确重新连接云端。kind 回给前端，
     * 协作弹窗据此显示「重新连接云端」按钮，不靠匹配文案去猜。
     */
    public static final String CLOUD_RECONNECT_REQUIRED = "CLOUD_RECONNECT_REQUIRED";

    public static VersionException cloudReconnectRequired(String message) {
        return new VersionException(message, true, CLOUD_RECONNECT_REQUIRED);
    }

    /** 案件库上这个项目没有负责人，写不进去（dev-board#2715）。 */
    public static final String PROJECT_OWNERLESS = "PROJECT_OWNERLESS";

    /** The case library's own words and reason about a project's owner. */
    static VersionException ownership(String message, String kind) {
        return new VersionException(message, true, kind);
    }

    public static VersionException busy(String message) {
        return new VersionException(message, true, "VERSION_BUSY");
    }

    /** 设了打开密码的 Office 文件抽不出文本/比对不了；kind 与前端 DIAG_DOC_ENCRYPTED 同名。 */
    public static final String DOC_ENCRYPTED = "DOC_ENCRYPTED";

    public static VersionException passwordProtected(String message) {
        return new VersionException(message, true, DOC_ENCRYPTED);
    }

    /**
     * C12：版本里有大文件 / 音视频，交稿要先开文件云端备份。kind 回给前端，交稿处弹一个不会自己
     * 消失、带「开启文件云端备份」按钮的说明，不靠匹配文案去猜。
     */
    public static final String LARGE_FILES_NEED_BACKUP = "LARGE_FILES_NEED_BACKUP";

    public static VersionException largeFilesNeedBackup(String message) {
        return new VersionException(message, true, LARGE_FILES_NEED_BACKUP);
    }

    public String getKind() { return kind; }

    public boolean isUserFacing() {
        return userFacing;
    }
}
