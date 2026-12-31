// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.LangText;
import com.checkba.util.LogSafe;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.context.FileContentExtractorService;
import io.methvin.watcher.DirectoryChangeEvent;
import io.methvin.watcher.DirectoryWatcher;
import io.methvin.watcher.hashing.FileHasher;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * 团队 vault（A1）：本机磁盘上一个普通的 Markdown 文件夹，可被 Obsidian 同时打开。
 *
 * <ul>
 *   <li>位置：每个团队一个（无团队为个人 vault），默认 {@code <user.home>/<产品名> Vault/<团队名>}；
 *       桌面端用 AWD_HOME 隔离时后端 JVM 的 user.home 已指向隔离目录。用户可改到任意已有文件夹（原样接管）。</li>
 *   <li>所有路径经 {@link VaultPaths} 校验；{@code .obsidian/}、{@code .trash/} 等隐藏目录不列出、不读写。</li>
 *   <li>写入带期望版本（文件 mtime 毫秒），不一致即冲突，不覆盖 Obsidian 刚保存的内容。</li>
 *   <li>文件夹监听（与 {@code LocalRootWatchService} 同一套 DirectoryWatcher + mtime 指纹，不读穿 iCloud 占位文件），
 *       防抖后更新内存链接索引并经 {@link VaultEventService} 推给前端。</li>
 * </ul>
 * 不发任何出站请求；团队名只经既有的账户接口取（{@link #teamAnswered}）。
 */
@Service
public class VaultService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VaultService.class);

    static final String SCOPE_KEY = "vault.scope";
    /** 当前范围是哪个账户的答案：同一台电脑换人登录不是「离开团队」。 */
    static final String SCOPE_ACCOUNT_KEY = "vault.scopeAccount";
    /** 离开的团队：{@code <scopeKey>\n<文件夹>\n<账户>}。文件夹留在本机、不再更新，界面据此提示一行。 */
    static final String LEFT_KEY = "vault.left";
    /** 默认文件夹 → 用着它的范围。 */
    static final String OWNER_KEY_PREFIX = "vault.folderOwner.";
    static final String PATH_KEY_PREFIX = "vault.path.";
    static final String PERSONAL_SCOPE = "personal";
    static final String PERSONAL_FOLDER = "Personal";
    static final String TRASH = ".trash";
    static final long MAX_NOTE_BYTES = 5L * 1024 * 1024;
    static final long MAX_RAW_BYTES = 50L * 1024 * 1024;
    static final int MAX_FILES = 50_000;
    static final long DEBOUNCE_MILLIS = 300;
    /** 上次得到回答多久之后，知识库问答在后台再问一次。 */
    static final long TEAM_REFRESH_MILLIS = 3 * 60_000L;

    /** truncated：文件数超过上限，只索引了前 maxFiles 个——前端据此提示「知识库过大」。 */
    public record Info(String path, String defaultPath, boolean custom, String scope, String scopeName,
                       int notes, int files, boolean watching, boolean truncated, String leftPath) {}

    public record Entry(String path, String name, boolean dir, long size, long modified) {}

    public record LinkState(String target, String resolved) {}

    /**
     * revision = 文件字节的 SHA-256（不用 mtime：exFAT/SMB 只有 2 秒精度，同一秒内两次写会撞）。
     * readOnly：文件不是合法 UTF-8（例如 GBK 写的笔记），只能看不能改——按 UTF-8 写回会把它改坏。
     */
    public record NoteView(String path, String content, String revision, List<String> tags, List<LinkState> links,
                           boolean readOnly, String readOnlyReason) {}

    public record SearchHit(String path, String snippet, boolean nameMatch) {}

    public record Suggestion(String path, String linkText) {}

    /** skipped：链到被改名文件、但不是合法 UTF-8 而没有改写的笔记（链接需手动更新）。 */
    public record RenameResult(String path, List<String> updated, List<String> skipped) {}

    /** 导入内置模板等本地文件的结果：imported（新建）/ skipped（已有同内容未改动）/ copied（已有同名但内容不同，另存副本）。 */
    public record ImportedFile(String path, String absPath, String status) {}

    public static class VaultException extends RuntimeException {
        private final String code;
        public VaultException(String code, String message) {
            super(message);
            this.code = code;
        }
        public String code() { return code; }
    }

    public static final class ConflictException extends VaultException {
        private final String currentRevision;
        /** currentRevision 为 null 表示文件已不存在。 */
        public ConflictException(String currentRevision) {
            super("conflict", "file changed on disk");
            this.currentRevision = currentRevision;
        }
        public String currentRevision() { return currentRevision; }
    }

    private final SystemSettingService settings;
    private final ObjectProvider<AccountService> account;
    private final VaultEventService events;

    private final Object lock = new Object();
    private final VaultLinkIndex index = new VaultLinkIndex();
    private Path root;
    /** 持 lock 修改；每次换范围或换位置加一。 */
    private volatile long selectionNumber;
    /** How often a read is redone because the knowledge base changed while it ran, before giving up with vault_changed. */
    static final int SELECTION_TRIES = 3;
    private String scopeKey;
    private String scopeName;
    private DirectoryWatcher watcher;
    private final Set<String> pending = new LinkedHashSet<>();
    private boolean pendingRebuild;
    private ScheduledFuture<?> pendingFlush;
    private int maxFiles = MAX_FILES;
    /** 同步层设置：路径 → 锁定它的文件夹（对当前成员只读）；null 表示可写。 */
    private volatile java.util.function.Function<String, String> lockGuard = p -> null;
    private boolean truncated;
    private final java.util.concurrent.atomic.AtomicLong asked = new java.util.concurrent.atomic.AtomicLong();
    /** 已采用的回答里最新的号（持 lock）与得到它的时间。 */
    private long answered;
    private volatile long answeredAt;
    private final java.util.concurrent.atomic.AtomicBoolean lookingUp = new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<String, String> syncedOwners = new java.util.concurrent.ConcurrentHashMap<>();
    private List<Entry> treeCache;

    private final ExecutorService watchExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "vault-watch");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "vault-index");
        t.setDaemon(true);
        return t;
    });

    public VaultService(SystemSettingService settings, ObjectProvider<AccountService> account, VaultEventService events) {
        this.settings = settings;
        this.account = account;
        this.events = events;
    }

    // ---------------------------------------------------------------- 位置

    public void setLockGuard(java.util.function.Function<String, String> guard) {
        this.lockGuard = guard == null ? p -> null : guard;
    }

    /** dev-board#3009: told of every move before it happens; what it returns runs once the move is done. */
    private volatile java.util.function.BiFunction<String, String, Runnable> folderMoves = (from, to) -> () -> { };

    void setFolderMoves(java.util.function.BiFunction<String, String, Runnable> moves) {
        this.folderMoves = moves;
    }

    private void checkLock(String rel) {
        String folder = lockGuard.apply(rel);
        if (folder != null) throw new VaultException("folder_locked", folder);
    }

    /**
     * 选中的知识库：属于谁、文件夹在哪、第几次选择。三样一次读出、不再变；换团队、换位置都会得到新的号。
     * 凡是要同时用到「哪个团队」与「哪个文件夹」的，拿一份用到底，不要分两次问（dev-board#2669）。
     */
    public record Selection(String scope, String name, Path root, long number) {
        public boolean team() {
            return scope.startsWith("team:");
        }
    }

    public interface Op<T> {
        T run() throws IOException;
    }

    /** 选中的团队知识库；现在是个人知识库时为 null（也不替人建文件夹）。 */
    public Selection teamSelection() throws IOException {
        synchronized (lock) {
            return scope().startsWith("team:") ? selection() : null;
        }
    }

    /** 选中的知识库，个人的也算；文件夹还没有就建出来。 */
    public Selection selection() throws IOException {
        synchronized (lock) {
            Path folder = ensureOpen();
            return new Selection(scopeKey, scopeName, folder, selectionNumber);
        }
    }

    public long selectionNumber() {
        return selectionNumber;
    }

    public boolean isSelected(long number) {
        return number == selectionNumber;
    }

    /** 做一件事，期间不会换知识库；从取号到现在已经换过就什么都不做，抛 vault_changed。op 里不许联网。 */
    public <T> T whileSelected(long number, Op<T> op) throws IOException {
        synchronized (lock) {
            if (number != selectionNumber) {
                throw changed();
            }
            return op.run();
        }
    }

    static VaultException changed() {
        return new VaultException("vault_changed", LangText.of("知识库刚换了，请重试", "The knowledge base has just changed; please try again"));
    }

    /** 当前 vault 根（realpath）。要同时知道它属于谁时用 {@link #teamSelection()}。 */
    public Path root() throws IOException {
        synchronized (lock) {
            return ensureOpen();
        }
    }

    public String scope() {
        synchronized (lock) {
            if (scopeKey == null) loadScope();
            return scopeKey;
        }
    }

    /**
     * 已经存在的 vault 根；文件夹还不在磁盘上时返回 null 而不新建（AI 检索每轮都会问一次，
     * 不能替没用过知识库的人建出文件夹，dev-board#1998）。
     */
    public Path rootIfPresent() throws IOException {
        synchronized (lock) {
            if (root != null) return root;
            if (scopeKey == null) loadScope();
            String custom = settings.get(PATH_KEY_PREFIX + scopeKey, "");
            Path p = custom.isBlank() ? defaultPath() : Path.of(custom);
            if (!Files.isDirectory(p)) return null;
            return ensureOpen();
        }
    }

    /** 指向该笔记的最短唯一 wiki 链接文字（AI 引用出处用）。 */
    public String linkText(String path) {
        synchronized (lock) {
            return index.linkText(path);
        }
    }

    /** 当前 vault 的位置与概况；refreshTeam 时先经账户接口刷新所属团队（失败沿用上次缓存）。 */
    public Info info(boolean refreshTeam) throws IOException {
        if (refreshTeam) lookUpTeam(true);
        synchronized (lock) {
            Path r = ensureOpen();
            String custom = settings.get(PATH_KEY_PREFIX + scopeKey, "");
            return new Info(r.toString(), defaultPath().toString(), !custom.isBlank(), scopeKey, scopeName,
                    index.notePaths().size(), index.size(), watcher != null, truncated, leftPath(r));
        }
    }

    /**
     * 改 vault 位置；path 为空表示恢复默认。已有文件夹原样接管（例如一个现成的 Obsidian vault），
     * 但非空文件夹要 confirmed=true（前端先让用户确认），否则回 confirm_non_empty。
     * 拒绝文件系统根、主目录本身及其上级、系统/资源库/废纸篓与本应用数据目录。
     */
    public Info setLocation(String path) throws IOException {
        return setLocation(path, true);
    }

    public Info setLocation(String path, boolean confirmed) throws IOException {
        synchronized (lock) {
            if (scopeKey == null) loadScope();
            if (path == null || path.isBlank()) {
                settings.set(PATH_KEY_PREFIX + scopeKey, "");
            } else {
                Path p = Path.of(path.trim());
                if (!p.isAbsolute()) throw new VaultException("invalid_path", "vault path must be absolute");
                if (Files.exists(p) && !Files.isDirectory(p)) throw new VaultException("not_directory", "not a directory");
                Path real = realish(p);
                if (forbiddenLocation(real)) throw new VaultException("forbidden_location", "location not allowed");
                if (!confirmed && Files.isDirectory(real) && hasVisibleEntries(real)) {
                    throw new VaultException("confirm_non_empty", "folder is not empty");
                }
                settings.set(PATH_KEY_PREFIX + scopeKey, p.normalize().toString());
            }
            closeRoot();
        }
        events.reset();
        return info(false);
    }

    /** 不能当 vault 的位置（大小写不敏感比较：APFS/NTFS 默认不分大小写）。 */
    static boolean forbiddenLocation(Path real) {
        if (real.getNameCount() == 0 || real.getParent() == null) return true; // 文件系统根 / 盘符根
        String p = lower(real);
        Path homePath;
        try {
            homePath = Path.of(System.getProperty("user.home")).toRealPath();
        } catch (IOException e) {
            homePath = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        }
        String home = lower(homePath);
        if (home.equals(p) || home.startsWith(p + "/")) return true; // 主目录本身或其上级（/Users）
        for (String inHome : new String[]{"Library", ".Trash", com.checkba.brand.BrandConfig.get().text("ids.dataDirName"), "AppData"}) {
            if (within(p, home + "/" + inHome.toLowerCase(Locale.ROOT))) return true;
        }
        for (String sys : new String[]{"/System", "/Library", "/Applications", "/bin", "/sbin", "/usr",
                "/etc", "/private/etc", "/dev", "/Volumes", "c:/windows", "c:/program files",
                "c:/program files (x86)", "c:/programdata"}) {
            String sl = sys.toLowerCase(Locale.ROOT);
            if ("/volumes".equals(sl) ? p.equals(sl) : within(p, sl)) return true;
        }
        return false;
    }

    /** 存在就取 realpath；不存在就取最深的已存在上级的 realpath 再接上其余部分（/var → /private/var 之类）。 */
    static Path realish(Path p) throws IOException {
        Path n = p.toAbsolutePath().normalize();
        Path existing = n;
        while (existing != null && !Files.exists(existing)) existing = existing.getParent();
        if (existing == null) return n;
        return existing.toRealPath().resolve(existing.relativize(n));
    }

    private static String lower(Path path) {
        return path.toString().replace('\\', '/').toLowerCase(Locale.ROOT).replaceAll("/+$", "");
    }

    private static boolean within(String p, String dir) {
        return p.equals(dir) || p.startsWith(dir + "/");
    }

    private static boolean hasVisibleEntries(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            return s.anyMatch(c -> !c.getFileName().toString().startsWith("."));
        }
    }

    /**
     * 向官网核对是否还在这个团队（{@code VaultSyncService}：运行期间定时、同步被拒时）。不完整的回答、离线、未连接都一切照旧。
     */
    public void refreshScope() {
        lookUpTeam(false);
    }

    /** 知识库问答：用上次的结论，不等官网；太久没有得到回答就在后台问一次，结果从下一个问题起生效。 */
    void refreshTeamInBackground() {
        if (!teamAnswerOlderThan(TEAM_REFRESH_MILLIS) || !scope().startsWith("team:") || !lookingUp.compareAndSet(false, true)) return;
        watchExecutor.execute(() -> {
            try {
                lookUpTeam(false);
            } finally {
                lookingUp.set(false);
            }
        });
    }

    private void lookUpTeam(boolean mayJoin) {
        AccountService acc = account.getIfAvailable();
        if (acc == null) return;
        long number = askTeam();
        try {
            teamAnswered(number, TeamAnswer.ofAccount(acc.fetchTeam()), mayJoin);
        } catch (Exception e) {
            // 未连接账户或离线：沿用上次知道的团队，不能因为断网把人切到另一个 vault。
            log.debug("vault: team lookup failed, keeping cached scope: {}", LogSafe.why(e));
            return;
        }
    }

    /** 每个会带回「我在哪个团队」的请求，发出之前取一个号。 */
    public long askTeam() {
        return asked.incrementAndGet();
    }

    public boolean teamAnswerOlderThan(long millis) {
        return Math.abs(System.currentTimeMillis() - answeredAt) >= millis; // 钟点：睡眠的时间也计入
    }

    /**
     * 所有回答都经过这里，这个账户属于哪个团队只在这里决定。先问的回答晚到就丢掉，不管结论是什么、现在是不是个人知识库。
     * 离开时范围立刻换掉，AI 与同步不再碰旧团队的文件夹；文件留在本机。mayJoin：打开知识库时才从个人知识库换进团队。
     */
    public void teamAnswered(long number, TeamAnswer answer, boolean mayJoin) {
        if (answer == null) return;
        boolean changed;
        synchronized (lock) {
            if (number < answered) return;
            answered = number;
            answeredAt = System.currentTimeMillis();
            String key = answer.teamKey() == null ? PERSONAL_SCOPE : answer.teamKey();
            if (!mayJoin && !scope().startsWith("team:")) return;
            AccountService acc = account.getIfAvailable();
            String me = acc == null || acc.currentAccountIdOrNull() == null ? "" : acc.currentAccountIdOrNull();
            String whose = settings.get(SCOPE_ACCOUNT_KEY, "");
            if (!whose.equals(me)) settings.set(SCOPE_ACCOUNT_KEY, me);
            if (!mayJoin && key.equals(scopeKey)) return;
            changed = applyScope(key, answer.name(), whose);
        }
        if (changed) events.reset();
    }

    /** 离开的团队留在本机的文件夹；没有、已删掉或就是现在的知识库时为 null。 */
    private String leftPath(Path current) {
        String[] record = settings.get(LEFT_KEY, "").split("\n", -1);
        if (record.length < 3 || record[0].equals(scopeKey) || !record[2].equals(settings.get(SCOPE_ACCOUNT_KEY, ""))) return null;
        Path left = Path.of(record[1]);
        return Files.isDirectory(left) && !left.equals(current) ? left.toString() : null;
    }

    /** 持 lock 调用。whose：原来的范围是哪个账户的（空 = 没有记录，当作同一个人）。 */
    private boolean applyScope(String key, String name, String whose) {
        if (scopeKey == null) loadScope();
        boolean changed = !key.equals(scopeKey) || !name.equals(scopeName);
        if (changed) {
            if (!key.equals(scopeKey) && scopeKey.startsWith("team:")) {
                String custom = settings.get(PATH_KEY_PREFIX + scopeKey, "");
                Path old = root != null ? root : custom.isBlank() ? defaultPath() : Path.of(custom);
                if (custom.isBlank()) bindFolder(defaultPath());
                String me = settings.get(SCOPE_ACCOUNT_KEY, "");
                if (whose.isBlank() || whose.equals(me)) settings.set(LEFT_KEY, scopeKey + "\n" + old + "\n" + me);
            }
            settings.set(SCOPE_KEY, key + "\n" + name);
            boolean rootChanged = !key.equals(scopeKey);
            scopeKey = key;
            scopeName = name;
            if (rootChanged) closeRoot();
        }
        return changed;
    }

    private void loadScope() {
        String raw = settings.get(SCOPE_KEY, "");
        int nl = raw.indexOf('\n');
        if (raw.isBlank()) {
            scopeKey = PERSONAL_SCOPE;
            scopeName = "";
        } else if (nl < 0) {
            scopeKey = raw.trim();
            scopeName = "";
        } else {
            scopeKey = raw.substring(0, nl).trim();
            scopeName = raw.substring(nl + 1);
        }
    }

    /**
     * 默认文件夹按团队名取；同名的另一个团队（或个人知识库）已经用着它时，加一个由团队 id 算出的短后缀。
     * 已有的文件夹留在原处，不移动、不转手。
     */
    Path defaultPath() {
        String folder = PERSONAL_SCOPE.equals(scopeKey) ? PERSONAL_FOLDER : VaultPaths.folderName(scopeName, "Team");
        Path path = Path.of(System.getProperty("user.home"), com.checkba.brand.BrandConfig.get().name() + " Vault", folder);
        String owner = settings.get(ownerKey(path), "");
        if (owner.isBlank() && Files.isDirectory(path)) owner = syncedOwners.computeIfAbsent(path.toString(), p -> syncedOwner(path));
        return owner.isBlank() || owner.equals(scopeKey) ? path : path.resolveSibling(folder + " " + hash(scopeKey.getBytes(StandardCharsets.UTF_8)).substring(0, 6));
    }

    private void bindFolder(Path path) {
        if (settings.get(ownerKey(path), "").isBlank()) settings.set(ownerKey(path), scopeKey);
    }

    private static String ownerKey(Path folder) {
        return OWNER_KEY_PREFIX + hash(java.text.Normalizer.normalize(folder.getFileName().toString(), java.text.Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)).substring(0, 32);
    }

    /** 早先的版本没有记下文件夹属于谁，但同步过的团队在同步记录里有。没有记录时为空。 */
    private String syncedOwner(Path folder) {
        Path records = com.checkba.brand.BrandConfig.get().dataDir().resolve("vault-sync");
        if (!Files.isDirectory(records)) return "";
        String owner = "";
        try (var dirs = Files.list(records)) {
            String real = folder.toRealPath().toString();
            for (Path dir : dirs.toList()) {
                Path file = dir.resolve("state.json");
                if (!Files.isRegularFile(file)) continue;
                try {
                    var state = new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile());
                    if (!real.equals(state.path("root").asText()) || state.path("vaultId").asText().isBlank()) continue;
                    owner = state.path("vaultId").asText();
                    if (owner.equals(scopeKey)) return owner;
                } catch (IOException damaged) {
                    log.debug("vault: unreadable sync record {}", file);
                }
            }
        } catch (IOException e) {
            log.debug("vault: sync records not readable: {}", LogSafe.why(e));
        }
        return owner;
    }

    private Path ensureOpen() throws IOException {
        if (root != null) return root;
        if (scopeKey == null) loadScope();
        String custom = settings.get(PATH_KEY_PREFIX + scopeKey, "");
        Path p = custom.isBlank() ? defaultPath() : Path.of(custom);
        if (custom.isBlank()) bindFolder(p);
        Files.createDirectories(p);
        root = p.toRealPath();
        rebuildIndex();
        startWatch(root);
        return root;
    }

    private void closeRoot() {
        selectionNumber++;
        stopWatch();
        root = null;
        index.clear();
        pending.clear();
    }

    // ---------------------------------------------------------------- 列表与读写

    /** 文件树；结果缓存到下一次变化（watcher 事件或本服务的写操作），连续刷新不再反复走磁盘。 */
    public List<Entry> tree() throws IOException {
        synchronized (lock) {
            Path r = ensureOpen();
            if (treeCache == null) {
                List<Entry> out = new ArrayList<>();
                if (walk(r, r, (rel, attrs) -> out.add(new Entry(rel, VaultLinkIndex.baseName(rel), attrs.isDirectory(),
                        attrs.isDirectory() ? 0 : attrs.size(), attrs.lastModifiedTime().toMillis())), true, maxFiles)) {
                    truncated = true;
                }
                out.sort(Comparator.comparing(Entry::path, String.CASE_INSENSITIVE_ORDER));
                treeCache = List.copyOf(out);
            }
            return treeCache;
        }
    }

    public NoteView read(String rel0) throws IOException {
        synchronized (lock) {
            String rel = realFolderCase(ensureOpen(), VaultPaths.nfc(rel0));
            Path abs = existingFile(rel);
            if (!VaultLinkIndex.isNote(rel)) throw new VaultException("not_note", "not a markdown note");
            if (Files.size(abs) > MAX_NOTE_BYTES) throw new VaultException("too_large", "note too large");
            byte[] bytes = Files.readAllBytes(abs);
            Utf8 u = Utf8.decode(bytes);
            String content = u.valid() ? u.text() : FileContentExtractorService.decodeText(bytes);
            List<LinkState> links = new ArrayList<>();
            for (VaultLinks.WikiLink l : VaultLinks.parseLinks(content)) {
                links.add(new LinkState(l.target(), index.resolve(l.target(), rel)));
            }
            String locked = lockGuard.apply(rel);
            boolean ro = !u.valid() || locked != null;
            return new NoteView(rel, content, hash(bytes), VaultLinks.parseTags(content), links,
                    ro, !u.valid() ? "not_utf8" : locked != null ? "folder_locked" : null);
        }
    }

    /** 附件原始字节的磁盘路径（供嵌入预览），调用方负责流式输出。 */
    public Path raw(String rel) throws IOException {
        synchronized (lock) {
            Path abs = existingFile(VaultPaths.nfc(rel));
            if (Files.size(abs) > MAX_RAW_BYTES) throw new VaultException("too_large", "file too large");
            return abs;
        }
    }

    /**
     * 保存笔记。expectedRevision 非空时必须与磁盘上的 mtime 一致，否则抛 {@link ConflictException}
     * （说明 Obsidian 或别的程序在此期间改过/删过它）。返回新版本号。
     */
    public String write(String rel0, String content, String expectedRevision) throws IOException {
        synchronized (lock) {
            Path r = ensureOpen();
            String rel = canonical(realFolderCase(r, VaultPaths.nfc(rel0)));
            Path abs = VaultPaths.resolve(r, rel, false);
            requireNote(rel);
            checkLock(rel);
            if (Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS)) throw new VaultException("not_note", "is a folder");
            boolean exists = Files.exists(abs, LinkOption.NOFOLLOW_LINKS);
            byte[] old = exists ? Files.readAllBytes(abs) : null;
            // 已存在的文件必须带上次读到的版本才能写：不带等于盲写，会覆盖 Obsidian 刚存的内容
            String current = old == null ? null : hash(old);
            if (exists ? !current.equals(expectedRevision) : expectedRevision != null) throw new ConflictException(current);
            boolean bom = false;
            if (old != null) {
                Utf8 u = Utf8.decode(old);
                if (!u.valid()) throw new VaultException("not_utf8", "note is not UTF-8; refusing to re-encode it");
                bom = u.bom();
            }
            if (!exists && !VaultPaths.isValidName(VaultLinkIndex.baseName(rel))) throw new VaultException("invalid_name", "bad name");
            String text = content == null ? "" : content;
            byte[] bytes = Utf8.encode(text, bom);
            // 与 create/read 同一上限：写进去就再也打不开的笔记不让写
            if (bytes.length > MAX_NOTE_BYTES) throw new VaultException("too_large", "note too large");
            atomicWrite(abs, bytes);
            index.put(rel, text);
            treeCache = null;
            return hash(bytes);
        }
    }

    /** 新建笔记或文件夹；已存在时报 exists。 */
    public Entry create(String rel0, String content, boolean dir) throws IOException {
        synchronized (lock) {
            Path r = ensureOpen();
            String rel = realFolderCase(r, VaultPaths.nfc(rel0));
            Path abs = VaultPaths.resolve(r, rel, false);
            if (!VaultPaths.isValidName(VaultLinkIndex.baseName(rel))) throw new VaultException("invalid_name", "bad name");
            checkLock(rel);
            // 大小写不敏感：Acme.md 已在时新建 acme.md 等于覆盖它
            if (Files.exists(abs, LinkOption.NOFOLLOW_LINKS) || index.caseVariant(rel) != null || caseVariantOnDisk(abs) != null) {
                throw new VaultException("exists", "already exists");
            }
            treeCache = null;
            if (dir) {
                Files.createDirectories(abs);
                return new Entry(rel, VaultLinkIndex.baseName(rel), true, 0, mtime(abs));
            }
            requireNote(rel);
            Files.createDirectories(abs.getParent());
            String text = content == null ? "" : content;
            if (text.getBytes(StandardCharsets.UTF_8).length > MAX_NOTE_BYTES) throw new VaultException("too_large", "note too large");
            Files.writeString(abs, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            index.put(rel, text);
            return new Entry(rel, VaultLinkIndex.baseName(rel), false, Files.size(abs), mtime(abs));
        }
    }

    /** 在 folder 下按 name 新建笔记；重名时像 Obsidian 一样加「 1」「 2」。用于「存入 vault」。 */
    public Entry createUnique(String folder, String name, String content) throws IOException {
        String base = name == null ? "" : name.trim();
        if (base.toLowerCase(Locale.ROOT).endsWith(".md")) base = base.substring(0, base.length() - 3).trim();
        base = VaultPaths.folderName(base, "Untitled");
        String dir = folder == null ? "" : folder.replaceAll("^/+|/+$", "");
        synchronized (lock) {
            Path r = ensureOpen();
            for (int i = 0; i < 1000; i++) {
                String fileName = (i == 0 ? base : base + " " + i) + ".md";
                String rel = dir.isEmpty() ? fileName : dir + "/" + fileName;
                Path candidate = VaultPaths.resolve(r, rel, false);
                if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && index.caseVariant(rel) == null
                        && caseVariantOnDisk(candidate) == null) {
                    return create(rel, content, false);
                }
            }
        }
        throw new VaultException("exists", "no free name");
    }

    /**
     * 在 vault 根下按候选名查找已存在的顶层文件夹（大小写不敏感），用于复用已有「Templates」或「范本」目录。
     */
    public String findExistingTopFolder(String... candidates) throws IOException {
        synchronized (lock) {
            Path r = ensureOpen();
            if (candidates == null) return null;
            for (String c : candidates) {
                if (c == null || c.isBlank()) continue;
                String real = folderNamed(r, VaultPaths.nfc(c.trim()));
                if (real != null) return real;
            }
            return null;
        }
    }

    /**
     * 幂等、不覆盖地向 vault 写入本地模板/文件（dev-board#2563）：
     * <ul>
     *   <li>目标不存在 → 原子新建并返回 {@code imported}；</li>
     *   <li>目标已存在且字节 SHA-256 完全一致（且 !duplicateIfSame）→ 跳过不改盘，返回 {@code skipped}；</li>
     *   <li>目标已存在但内容不同（用户改过模板）→ 绝不覆盖，自动另存为 {@code 名称 (1).docx} 并返回 {@code copied}。</li>
     * </ul>
     */
    public ImportedFile importFileIdempotent(String folder, String rawFilename, byte[] bytes,
                                             boolean duplicateIfSame) throws IOException {
        if (bytes == null || bytes.length == 0) throw new VaultException("invalid_request", "empty file");
        if (bytes.length > MAX_RAW_BYTES) throw new VaultException("too_large", "file too large");
        String filename = VaultPaths.nfc(rawFilename == null ? "" : rawFilename.trim());
        if (!VaultPaths.isValidName(filename)) throw new VaultException("invalid_name", "bad name");
        String dir = folder == null ? "" : VaultPaths.nfc(folder.trim()).replaceAll("^/+|/+$", "");
        String baseRel = dir.isEmpty() ? filename : dir + "/" + filename;

        String incomingHash = hash(bytes);
        String createdRel = null;
        ImportedFile result;

        synchronized (lock) {
            Path r = ensureOpen();
            String rel = realFolderCase(r, baseRel);
            Path abs = VaultPaths.resolve(r, rel, false);
            checkLock(rel);

            Path existing = findExistingCaseInsensitive(r, rel, abs);
            if (existing != null) {
                if (!duplicateIfSame && Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS)) {
                    String existingHash = hash(Files.readAllBytes(existing));
                    if (incomingHash.equals(existingHash)) {
                        String existingRel = VaultPaths.relativize(r, existing);
                        return new ImportedFile(existingRel != null ? existingRel : rel, existing.toString(), "skipped");
                    }
                }
                // 内容不同或要求另存副本：绝不覆盖原文件，查找已有同内容副本（严格重试幂等）或生成不重名副本
                int dot = filename.lastIndexOf('.');
                String stem = dot > 0 ? filename.substring(0, dot) : filename;
                String ext = dot > 0 ? filename.substring(dot) : "";
                String parentPrefix = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/') + 1) : "";
                ImportedFile copied = null;
                for (int i = 1; i < 1000; i++) {
                    String copyName = stem + " (" + i + ")" + ext;
                    String copyRel = parentPrefix + copyName;
                    Path copyAbs = VaultPaths.resolve(r, copyRel, false);
                    Path existingCopy = findExistingCaseInsensitive(r, copyRel, copyAbs);
                    if (existingCopy != null) {
                        if (!duplicateIfSame && Files.isRegularFile(existingCopy, LinkOption.NOFOLLOW_LINKS)) {
                            String copyHash = hash(Files.readAllBytes(existingCopy));
                            if (incomingHash.equals(copyHash)) {
                                String existingCopyRel = VaultPaths.relativize(r, existingCopy);
                                return new ImportedFile(existingCopyRel != null ? existingCopyRel : copyRel,
                                        existingCopy.toString(), "skipped");
                            }
                        }
                        continue;
                    }
                    checkLock(copyRel);
                    writeNewBinary(copyAbs, bytes);
                    index.put(copyRel, VaultLinkIndex.isNote(copyRel) ? readTextQuiet(copyAbs) : null);
                    treeCache = null;
                    createdRel = copyRel;
                    copied = new ImportedFile(copyRel, copyAbs.toString(), "copied");
                    break;
                }
                if (copied == null) throw new VaultException("exists", "no free name");
                result = copied;
            } else {
                writeNewBinary(abs, bytes);
                index.put(rel, VaultLinkIndex.isNote(rel) ? readTextQuiet(abs) : null);
                treeCache = null;
                createdRel = rel;
                result = new ImportedFile(rel, abs.toString(), "imported");
            }
        }
        if (createdRel != null) events.changed(List.of(createdRel));
        return result;
    }

    private Path findExistingCaseInsensitive(Path r, String rel, Path abs) throws IOException {
        if (Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) return abs;
        String idxVar = index.caseVariant(rel);
        if (idxVar != null) {
            Path p = r.resolve(idxVar);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return p;
        }
        return caseVariantOnDisk(abs);
    }

    private static void writeNewBinary(Path abs, byte[] bytes) throws IOException {
        Files.createDirectories(abs.getParent());
        Files.write(abs, bytes, StandardOpenOption.CREATE_NEW);
    }

    /**
     * 重命名/移动文件或文件夹。updateLinks 时像 Obsidian 一样把其他笔记里指向它的 [[链接]] 改成新名字
     * （#标题、|别名、! 嵌入保留）。
     */
    public RenameResult rename(String from0, String to0, boolean updateLinks) throws IOException {
        String from = VaultPaths.nfc(from0);
        if (isTeamMemoryRoot(from)) {
            throw new VaultException("system_folder", "system folder cannot be renamed");
        }
        synchronized (lock) {
            treeCache = null;
            Path r = ensureOpen();
            String to = realFolderCase(r, VaultPaths.nfc(to0));
            Path src = VaultPaths.resolve(r, from, false);
            Path dst = VaultPaths.resolve(r, to, false);
            checkLock(from);
            checkLock(to);
            if (!Files.exists(src, LinkOption.NOFOLLOW_LINKS)) throw new VaultException("not_found", "not found");
            if (!VaultPaths.isValidName(VaultLinkIndex.baseName(to))) throw new VaultException("invalid_name", "bad name");
            boolean caseOnly = !from.equals(to) && from.equalsIgnoreCase(to);
            if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS) && !(caseOnly && Files.isSameFile(src, dst))) {
                throw new VaultException("exists", "target exists");
            }
            if (dst.startsWith(src) && !dst.equals(src)) throw new VaultException("invalid_path", "move into itself");
            boolean isDir = Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS);

            Map<String, String> moves = new LinkedHashMap<>();
            if (isDir) {
                for (String p : index.under(from)) moves.put(p, to + p.substring(from.length()));
            } else {
                moves.put(from, to);
            }
            List<String> affected = updateLinks ? index.notesLinkingTo(moves) : List.of();
            VaultLinkIndex after = index.withMoves(moves);

            Runnable moved = folderMoves.apply(from, to);
            Files.createDirectories(dst.getParent());
            if (caseOnly) {
                Path tmp = src.resolveSibling("." + src.getFileName() + ".awd-rename-" + UUID.randomUUID());
                Files.move(src, tmp);
                try {
                    Files.move(tmp, dst);
                } catch (IOException e) {
                    // 第二步失败时把笔记放回原名：点开头的临时名在树、索引与监听里都看不见
                    Files.move(tmp, src);
                    throw e;
                }
            } else {
                Files.move(src, dst);
            }
            moved.run();

            List<String> updated = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            Map<String, String> rewritten = new LinkedHashMap<>();
            for (String note : affected) {
                String loc = moves.getOrDefault(note, note);
                Path abs = r.resolve(loc);
                Utf8 u = Utf8.decode(Files.readAllBytes(abs));
                if (!u.valid()) {
                    // 非 UTF-8 的笔记不改写：按 UTF-8 写回会把整篇改坏，链接留给用户手动改
                    skipped.add(loc);
                    continue;
                }
                String next = VaultLinkIndex.rewriteForMoves(u.text(), note, index, after, moves);
                if (!next.equals(u.text())) {
                    atomicWrite(abs, Utf8.encode(next, u.bom()));
                    updated.add(loc);
                    rewritten.put(loc, next);
                }
            }
            for (Map.Entry<String, String> m : moves.entrySet()) {
                index.remove(m.getKey());
                String np = m.getValue();
                index.put(np, VaultLinkIndex.isNote(np) ? readTextQuiet(r.resolve(np)) : null);
            }
            rewritten.forEach(index::put);
            return new RenameResult(to, updated, skipped);
        }
    }

    private static boolean isTeamMemoryRoot(String rel) {
        if (rel == null) return false;
        String clean = rel.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        return "ai memory".equalsIgnoreCase(clean);
    }

    /** 删除 = 移进 vault 的 .trash/（与 Obsidian「移到 Obsidian 回收站」同一位置），重名加序号。 */
    public String delete(String rel0) throws IOException {
        String rel = VaultPaths.nfc(rel0);
        synchronized (lock) {
            Path r = ensureOpen();
            Path src = VaultPaths.resolve(r, rel, false);
            if (!Files.exists(src, LinkOption.NOFOLLOW_LINKS)) throw new VaultException("not_found", "not found");
            checkLock(rel);
            Path trash = r.resolve(TRASH);
            if (Files.isSymbolicLink(trash) || isSystemTrash(trash)) throw new VaultException("invalid_path", "unsafe trash location");
            treeCache = null;
            Files.createDirectories(trash);
            String name = src.getFileName().toString();
            Path target = trash.resolve(name);
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 && !Files.isDirectory(src) ? name.substring(0, dot) : name;
            String ext = dot > 0 && !Files.isDirectory(src) ? name.substring(dot) : "";
            for (int i = 1; Files.exists(target, LinkOption.NOFOLLOW_LINKS); i++) {
                target = trash.resolve(stem + " " + i + ext);
            }
            Runnable moved = folderMoves.apply(rel, null);
            Files.move(src, target);
            moved.run();
            removeUnder(rel);
            return TRASH + "/" + target.getFileName();
        }
    }

    // ---------------------------------------------------------------- 链接与搜索

    public List<VaultLinkIndex.Backlink> backlinks(String rel0) throws IOException {
        String rel = VaultPaths.nfc(rel0);
        synchronized (lock) {
            Path r = ensureOpen();
            VaultPaths.resolve(r, rel, false);
            return index.backlinks(rel, p -> readTextQuiet(r.resolve(p)));
        }
    }

    public Map<String, List<String>> unresolved() throws IOException {
        synchronized (lock) {
            ensureOpen();
            return index.unresolved();
        }
    }

    public Map<String, Integer> tags() throws IOException {
        synchronized (lock) {
            ensureOpen();
            return index.tags();
        }
    }

    public String resolve(String target, String from) throws IOException {
        synchronized (lock) {
            ensureOpen();
            return index.resolve(target, from);
        }
    }

    public List<Suggestion> suggest(String q, int limit) throws IOException {
        synchronized (lock) {
            ensureOpen();
            return index.suggest(q, Math.max(1, Math.min(limit, 50))).stream()
                    .map(p -> new Suggestion(p, index.linkText(p))).toList();
        }
    }

    /**
     * 简单搜索（A3 再做全文索引）：文件名命中在前，其后是正文命中（带一段上下文）；
     * 以 # 开头按标签搜。
     */
    public List<SearchHit> search(String query, int limit) throws IOException {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        int max = Math.max(1, Math.min(limit, 200));
        if (q.isEmpty()) return List.of();
        Path r;
        List<String> all;
        Map<String, List<String>> noteTags = new LinkedHashMap<>();
        synchronized (lock) {
            r = ensureOpen();
            all = index.allPaths().stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
            for (String p : index.notePaths()) noteTags.put(p, index.note(p).tags());
        }
        List<SearchHit> hits = new ArrayList<>();
        if (q.startsWith("#") && q.length() > 1) {
            String tag = q.substring(1);
            for (String p : all) {
                List<String> tags = noteTags.get(p);
                if (tags == null) continue;
                if (tags.stream().anyMatch(t -> t.equals(tag) || t.startsWith(tag + "/"))) {
                    hits.add(new SearchHit(p, "#" + tag, false));
                    if (hits.size() >= max) break;
                }
            }
            return hits;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String p : all) {
            if (p.toLowerCase(Locale.ROOT).contains(q)) {
                hits.add(new SearchHit(p, null, true));
                seen.add(p);
                if (hits.size() >= max) return hits;
            }
        }
        for (String p : all) {
            if (seen.contains(p) || !noteTags.containsKey(p)) continue;
            Path abs = r.resolve(p);
            try {
                if (Files.isSymbolicLink(abs) || Files.size(abs) > MAX_NOTE_BYTES) continue;
                String text = readText(abs);
                int at = text.toLowerCase(Locale.ROOT).indexOf(q);
                if (at < 0) continue;
                int s = Math.max(0, at - 60);
                int e = Math.min(text.length(), at + q.length() + 60);
                String snip = (s > 0 ? "…" : "") + text.substring(s, e).replaceAll("\\s+", " ") + (e < text.length() ? "…" : "");
                hits.add(new SearchHit(p, snip, false));
                if (hits.size() >= max) break;
            } catch (IOException ignored) {
                // 文件刚被外部删掉：跳过
            }
        }
        return hits;
    }

    // ---------------------------------------------------------------- 索引与监听

    private void rebuildIndex() throws IOException {
        index.clear();
        treeCache = null;
        Path r = root;
        truncated = walk(r, r, (rel, attrs) -> {
            if (attrs.isDirectory()) return;
            boolean note = VaultLinkIndex.isNote(rel) && attrs.size() <= MAX_NOTE_BYTES;
            index.put(rel, note ? readTextQuiet(r.resolve(rel)) : null);
        }, false, maxFiles);
        if (truncated) log.warn("vault: more than {} files; indexing stopped", maxFiles);
    }

    /** 测试用：调小文件数上限。 */
    void setMaxFilesForTest(int max) {
        this.maxFiles = max;
    }

    private void startWatch(Path r) {
        try {
            DirectoryWatcher w = DirectoryWatcher.builder()
                    .path(r)
                    .fileHasher(FileHasher.LAST_MODIFIED_TIME) // 不读文件内容：iCloud 占位文件不被拉下来
                    .listener(event -> onWatchEvent(r, event))
                    .build();
            watcher = w;
            w.watchAsync(watchExecutor);
        } catch (Exception e) {
            // 监听起不来只降级：外部改动在重新打开 vault 时全量重扫可见
            log.warn("vault: watcher unavailable for {}: {}", LogSafe.chars(r), LogSafe.why(e));
            watcher = null;
        }
    }

    private void stopWatch() {
        if (pendingFlush != null) pendingFlush.cancel(false);
        pendingFlush = null;
        DirectoryWatcher w = watcher;
        watcher = null;
        if (w != null) {
            try { w.close(); } catch (Exception ignored) { }
        }
    }

    void onWatchEvent(Path watchedRoot, DirectoryChangeEvent event) {
        synchronized (lock) {
            if (!watchedRoot.equals(root)) return;
            Path changed = event.path();
            if (event.eventType() == DirectoryChangeEvent.EventType.OVERFLOW || changed == null) {
                pendingRebuild = true;
            } else {
                String rel = VaultPaths.relativize(watchedRoot, changed);
                if (rel == null) return; // 根本身、.obsidian/.trash/临时文件等隐藏条目
                pending.add(rel);
            }
            if (pendingFlush != null) pendingFlush.cancel(false);
            pendingFlush = scheduler.schedule(this::flushPending, DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    void flushPending() {
        List<String> changed;
        synchronized (lock) {
            if (root == null) return;
            treeCache = null;
            if (pendingRebuild) {
                pendingRebuild = false;
                pending.clear();
                try {
                    rebuildIndex();
                } catch (IOException e) {
                    log.warn("vault: rebuild failed: {}", LogSafe.why(e));
                }
                changed = List.of();
            } else {
                changed = new ArrayList<>(pending);
                pending.clear();
                for (String rel : changed) refreshPath(rel);
            }
        }
        events.changed(changed);
    }

    private void refreshPath(String rel) {
        Path abs = root.resolve(rel);
        try {
            if (Files.isSymbolicLink(abs)) {
                removeUnder(rel);
            } else if (Files.isRegularFile(abs, LinkOption.NOFOLLOW_LINKS)) {
                if (!index.contains(rel) && index.size() >= maxFiles) {
                    truncated = true; // 运行中越过上限：不再登记，并让界面提示「知识库过大」
                    return;
                }
                boolean note = VaultLinkIndex.isNote(rel) && Files.size(abs) <= MAX_NOTE_BYTES;
                index.put(rel, note ? readTextQuiet(abs) : null);
            } else if (Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS)) {
                // 整个文件夹拖进来/改名：把它下面的文件补登记，旧前缀交给各自的删除事件
                walk(root, abs, (child, attrs) -> {
                    if (attrs.isDirectory() || index.contains(child)) return;
                    if (index.size() >= maxFiles) {
                        truncated = true;
                        return;
                    }
                    boolean note = VaultLinkIndex.isNote(child) && attrs.size() <= MAX_NOTE_BYTES;
                    index.put(child, note ? readTextQuiet(root.resolve(child)) : null);
                }, false, maxFiles);
            } else {
                removeUnder(rel);
            }
        } catch (IOException e) {
            log.debug("vault: refresh {} failed: {}", LogSafe.chars(rel), LogSafe.why(e));
        }
    }

    private void removeUnder(String rel) {
        index.removeUnder(rel);
    }

    // ---------------------------------------------------------------- 小工具

    /** 遍历 from 之下（不跟随符号链接，跳过隐藏条目），回调相对 r 的路径。 */
    /** @return true 表示超过 max 个条目而提前停下 */
    private static boolean walk(Path r, Path from, BiConsumer<String, BasicFileAttributes> visit, boolean includeDirs,
                                int max) throws IOException {
        int[] count = {0};
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(r)) return FileVisitResult.CONTINUE;
                String rel = VaultPaths.relativize(r, dir);
                if (rel == null || attrs.isSymbolicLink()) return FileVisitResult.SKIP_SUBTREE;
                if (includeDirs && !dir.equals(from)) visit.accept(rel, attrs);
                return ++count[0] >= max ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                String rel = VaultPaths.relativize(r, file);
                if (rel != null) visit.accept(rel, attrs);
                return ++count[0] >= max ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return count[0] >= max;
    }

    private Path existingFile(String rel) throws IOException {
        Path abs = VaultPaths.resolve(ensureOpen(), rel, false);
        if (!Files.isRegularFile(abs, LinkOption.NOFOLLOW_LINKS)) throw new VaultException("not_found", "not found");
        return abs;
    }

    private static void requireNote(String rel) {
        if (!VaultLinkIndex.isNote(rel)) throw new VaultException("not_note", "only .md notes can be written");
    }

    static void atomicWrite(Path abs, byte[] content) throws IOException {
        Files.createDirectories(abs.getParent());
        // 临时文件以 . 开头：监听与列表都忽略它
        Path tmp = abs.resolveSibling("." + abs.getFileName() + ".awd-" + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, content, StandardOpenOption.CREATE_NEW);
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static long mtime(Path abs) throws IOException {
        return Files.getLastModifiedTime(abs, LinkOption.NOFOLLOW_LINKS).toMillis();
    }

    /** 内容版本：字节的 SHA-256。 */
    static String hash(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 严格 UTF-8 解码（记下 BOM）；不是合法 UTF-8 时 valid=false。 */
    record Utf8(String text, boolean bom, boolean valid) {
        private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

        static Utf8 decode(byte[] bytes) {
            boolean bom = bytes.length >= 3 && bytes[0] == BOM[0] && bytes[1] == BOM[1] && bytes[2] == BOM[2];
            try {
                String t = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes, bom ? 3 : 0, bytes.length - (bom ? 3 : 0))).toString();
                return new Utf8(t, bom, true);
            } catch (java.nio.charset.CharacterCodingException e) {
                return new Utf8(null, false, false);
            }
        }

        static byte[] encode(String text, boolean bom) {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            if (!bom) return body;
            byte[] out = new byte[body.length + 3];
            System.arraycopy(BOM, 0, out, 0, 3);
            System.arraycopy(body, 0, out, 3, body.length);
            return out;
        }
    }

    /** 索引里已有只差大小写的文件时，用它的真实名字（大小写不敏感的文件系统上是同一个文件）。 */
    private String canonical(String rel) {
        // 大小写敏感的卷上 Note.md 与 note.md 是两篇：自己在索引里就用自己，不能写进另一篇
        if (index.note(rel) != null) return rel;
        String v = index.caseVariant(rel);
        return v != null ? v : rel;
    }

    /**
     * 把 rel 的上级文件夹换成磁盘上已有文件夹的真实大小写（{@code [[notes/y]]} 而文件夹叫 Notes/）。
     * 不换的话：大小写不敏感的卷上文件落进 Notes/、索引却记成 notes/y.md，监听再按真名记一条 Notes/y.md，
     * 删掉后 notes/y.md 成了幽灵条目；大小写敏感的卷上又会另建一个 notes/ 文件夹。
     * 两种卷一律按「大小写不敏感、沿用已有文件夹」处理，与链接解析一致。文件名本身不动（交给 canonical / caseVariant）。
     */
    private static String realFolderCase(Path r, String rel) throws IOException {
        VaultPaths.resolve(r, rel, false); // 先过路径校验，再列目录
        int slash = rel.lastIndexOf('/');
        if (slash < 0) return rel;
        String[] segs = rel.substring(0, slash).split("/");
        Path dir = r;
        for (int i = 0; i < segs.length && dir != null; i++) {
            String real = folderNamed(dir, segs[i]);
            if (real == null) break; // 尚不存在：其余部分照原样新建
            segs[i] = real;
            dir = dir.resolve(real);
        }
        return String.join("/", segs) + rel.substring(slash);
    }

    /** dir 下名为 name 的子文件夹的真实名字（NFC）：有完全一致的就用它，否则取只差大小写的（字典序第一个）。 */
    private static String folderNamed(Path dir, String name) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null;
        String match = null;
        try (var s = Files.list(dir)) {
            for (Path c : (Iterable<Path>) s::iterator) {
                String n = VaultPaths.nfc(c.getFileName().toString());
                if (!n.equalsIgnoreCase(name) || !Files.isDirectory(c, LinkOption.NOFOLLOW_LINKS)) continue;
                if (n.equals(name)) return n;
                if (match == null || n.compareTo(match) < 0) match = n;
            }
        }
        return match;
    }

    /** 同一文件夹里只差大小写的已有条目（索引之外的兜底：大小写敏感的卷上它们是两个文件）。 */
    private static Path caseVariantOnDisk(Path abs) throws IOException {
        Path dir = abs.getParent();
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null;
        String name = abs.getFileName().toString();
        try (var s = Files.list(dir)) {
            return s.filter(c -> {
                String n = c.getFileName().toString();
                return !n.equals(name) && n.equalsIgnoreCase(name);
            }).findFirst().orElse(null);
        }
    }

    /** vault 的 .trash 绝不能就是系统废纸篓（APFS 不分大小写：~/.trash == ~/.Trash）。 */
    static boolean isSystemTrash(Path trash) {
        Path sys = Path.of(System.getProperty("user.home"), ".Trash");
        String a = lower(trash.toAbsolutePath().normalize());
        if (a.equals(lower(sys.toAbsolutePath().normalize()))) return true;
        try {
            return Files.exists(trash) && Files.exists(sys) && Files.isSameFile(trash, sys);
        } catch (IOException e) {
            return true;
        }
    }

    private static String readText(Path abs) throws IOException {
        return FileContentExtractorService.decodeText(Files.readAllBytes(abs));
    }

    private static String readTextQuiet(Path abs) {
        try {
            return readText(abs);
        } catch (IOException e) {
            return "";
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (lock) {
            stopWatch();
        }
        scheduler.shutdownNow();
        watchExecutor.shutdownNow();
    }
}
