// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.util.LogSafe;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 云端同步业务语义（上传/更新/共享/接入）。只有这里认识 CloudConnection/ProjectRemote；
 * Git 细节在 ProjectRepoService，工作段语义在 WorkSessionService。
 * 与 WorkSessionService 同包：复用同一把 repoLock（包内可见），云端操作与本地
 * 提交路径互斥是硬要求。
 * 网络失败纪律：云端不可达只置状态（pendingUpload/黄灯），绝不阻断本地流程。
 */
@Service
public class CloudSyncService {

    private static final Logger log = LoggerFactory.getLogger(CloudSyncService.class);

    private final ProjectRepoService repoService;
    private final WorkSessionService sessionService;
    private final ProjectTreeManifestService manifestService;
    private final ProjectFileRepository fileRepository;
    private final CloudConnectionRepository connectionRepository;
    private final ProjectRemoteRepository remoteRepository;
    private final ProjectRepository projectRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.addin.GitRepoLinkStore gitRepoLinks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.version.cloud.ProjectObjectSyncService objectSync;

    private void uploadObjects(long projectId, CloudConnection connection, String remoteId) {
        if (objectSync != null) objectSync.upload(projectId,
                connection.getServerUrl() + "/git/" + remoteId + ".git",
                connection.getUsername(), connection.getDeviceToken());
        else if (!repoService.objectPointersAt(projectId, repoService.mainBranch(), true).isEmpty())
            throw VersionException.userFacing(LangText.of("大文件同步暂不可用，版本仍保存在本机", "Large-file sync is unavailable; your versions remain saved locally."));
    }

    private void downloadObjects(long projectId, CloudConnection connection, String remoteId, String ref) {
        if (objectSync != null) objectSync.download(projectId,
                connection.getServerUrl() + "/git/" + remoteId + ".git",
                connection.getUsername(), connection.getDeviceToken(), ref);
        else if (!repoService.objectPointersAt(projectId, ref, true).isEmpty())
            throw VersionException.userFacing(LangText.of("大文件同步暂不可用，尚未替换本地文件", "Large-file sync is unavailable; local files have not been replaced."));
    }

    /**
     * 提交署名解析（spec 2026-09-14 §2.1）。**字段注入不是构造器参数**：本类的构造器被
     * 五个单测手工 new，加参数是纯 churn。required=false，authorEmail 自带回落。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VersionAuthorResolver authorResolver;

    /** 单测用：走字段注入，手工 new 出来的实例得有地方补上。 */
    void setAuthorResolverForTest(VersionAuthorResolver resolver) {
        this.authorResolver = resolver;
    }

    /**
     * 本机连着的官网账户（{@link #ensureRemoteUserId} 回填 remoteUserId 要用它做判据）。
     * 同样字段注入，理由同上；required=false，自建服务器上没有官网账户也照常跑。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountService accountService;

    /** 单测用：同上。 */
    void setAccountServiceForTest(com.checkba.service.account.AccountService service) {
        this.accountService = service;
    }

    /**
     * 三方合并（spec 2026-09-14 §4.3/§4.4）：冲突窗口 payload 里的
     * {@code mergeBase}/{@code documentMerges}/{@code sides} 由分析服务统一拼，
     * 逐处合好的文件由待决记录佐证。同样字段注入、{@code required=false}——
     * 手工 new 出本服务的那几个单测不关心这一档，缺席时冲突窗口就是 v2 的老形状。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.version.merge.MergeAnalysisService mergeAnalysisService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.version.merge.PendingMergeStore pendingMergeStore;

    /** 单测/跨包装配用：走字段注入，手工 new 出来的实例得有地方补上。 */
    public void setMergeServicesForTest(com.checkba.version.merge.MergeAnalysisService analysis,
                                        com.checkba.version.merge.PendingMergeStore store) {
        this.mergeAnalysisService = analysis;
        this.pendingMergeStore = store;
    }

    /** 取回时带进来的「不给 AI 看」的文件，写盘到登记、裁决期间 AI 读不到（dev-board#3044）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private IncomingFiles incomingFiles;

    public void setIncomingFilesForTest(IncomingFiles incomingFiles) {
        this.incomingFiles = incomingFiles;
    }

    private <T> T receive(long projectId, String from, List<String> refs, java.util.function.Supplier<T> body) {
        return incomingFiles == null ? body.get() : incomingFiles.receive(projectId, from, refs, body);
    }

    /**
     * 取回到自选文件夹（dev-board#1040）用的路径校验与监听挂载。惰性取用：LocalProjectService
     * 的依赖链很长，直接注入容易成环；手工 new 的测试取不到时整条「自选文件夹」路径不可用。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.checkba.service.LocalProjectService>
            localProjectServiceProvider;

    private com.checkba.service.LocalProjectService localProjectServiceOverride;

    /** 仅供测试注入。 */
    public void setLocalProjectServiceForTest(com.checkba.service.LocalProjectService service) {
        this.localProjectServiceOverride = service;
    }

    private com.checkba.service.LocalProjectService localProjectService() {
        if (localProjectServiceOverride != null) return localProjectServiceOverride;
        return localProjectServiceProvider == null ? null : localProjectServiceProvider.getIfAvailable();
    }

    public CloudSyncService(ProjectRepoService repoService,
                             WorkSessionService sessionService,
                             ProjectTreeManifestService manifestService,
                             ProjectFileRepository fileRepository,
                             CloudConnectionRepository connectionRepository,
                             ProjectRemoteRepository remoteRepository,
                             ProjectRepository projectRepository) {
        this.repoService = repoService;
        this.sessionService = sessionService;
        this.manifestService = manifestService;
        this.fileRepository = fileRepository;
        this.connectionRepository = connectionRepository;
        this.remoteRepository = remoteRepository;
        this.projectRepository = projectRepository;
    }

    /**
     * CONFLICT（Task 9）：被拒后自动合并遇到冲突，仓库停在 MERGING 等裁决（同云端更新的冲突窗口）。
     *
     * <p>NOTHING_TO_SUBMIT（dev-board 0.44.1 清单 B3）：这次 push 一个字节都没送出去
     * （主线与案件库本来就一样），而本机还有一段没收尾的活——那段活还在工作段分支上，
     * 还没收成任何一版，所以确实没有可交的东西。**没有复用 REMOTE_AHEAD**：它的语义是
     * 「案件库比我新」，与这里「两边一模一样」正相反，而 cloudStatus 的 remoteAhead 标志、
     * 前端三步清单的第 ② 步都跟着那个词走，混用会让三处对同一个字说不同的话。
     */
    public enum UploadStatus { UPLOADED, REMOTE_AHEAD, OFFLINE_PENDING, NOT_LINKED, CONFLICT, NOTHING_TO_SUBMIT }

    /** affectedFileIds：前台上传触发自动整合时，整合改写的文件 id（重载链用）；其余路径恒空列表。 */
    public record UploadResult(UploadStatus status, String message, List<Long> affectedFileIds) {
        public UploadResult(UploadStatus status, String message) {
            this(status, message, List.of());
        }
    }

    public enum UpdateStatus { UP_TO_DATE, UPDATED, CONFLICT, OFFLINE, NOT_LINKED }

    /**
     * landedOnCloud：这次整合的结果是不是已经到了云端。真合并路径要看
     * {@link #completeCloudMerge} 的重推有没有落地；快进/已最新两条路径压根不用推
     * （本地本就是云端的祖先），天然为真——所以缺省构造器给 true，别拿
     * ProjectRemote.pendingUpload 的历史值反推，会把本就同步的项目误判成失败。
     */
    public record UpdateResult(UpdateStatus status, List<Long> affectedFileIds,
                               Map<String, Object> conflict, boolean landedOnCloud, List<String> notes) {
        public UpdateResult(UpdateStatus status, List<Long> affectedFileIds,
                            Map<String, Object> conflict) {
            this(status, affectedFileIds, conflict, true);
        }
        public UpdateResult(UpdateStatus status, List<Long> affectedFileIds,
                            Map<String, Object> conflict, boolean landedOnCloud) {
            this(status, affectedFileIds, conflict, landedOnCloud, List.of());
        }
    }

    private static final String ORIGIN_MASTER = "refs/remotes/origin/master";
    private static String cloudMergeTitle() {
        return LangText.of("取回最新稿", "Pull Latest");
    }

    /**
     * C40 (D2 audit 11-29): a pull where the lawyer chose 「两份都留着」 is titled 「取回最新稿 · 两份都留：…」 and says
     * which file holds whose text. The same sentence is shown to whoever pulls that version later — on their computer
     * their own text has just moved into the copy. {@link HistoryTypeClassifier} still files it under 取回.
     */
    static final List<String> KEEP_BOTH_TITLE_PREFIXES = List.of("取回最新稿 · ", "Pull Latest · ");

    /** Whose text the library side holds: the author of the library's tip, by the case-library display name. */
    private String cloudSideName(long projectId, String cloudTip) {
        try {
            List<VersionEntry> tip = repoService.log(projectId, cloudTip, 1);
            if (!tip.isEmpty()) {
                String name = VersionAuthorResolver.preferredAuthorName(tip.get(0), remoteDisplayNames(projectId, false));
                if (name != null && !name.isBlank()) return name;
            }
        } catch (Exception e) {
            log.debug("读取案件库一侧的作者失败，副本名退回「团队案件库」: project={}", projectId, e);
        }
        return cloudSideLabel();
    }

    private static String keptBothSentence(String path, String copy, String me, String side) {
        return LangText.of(path + " 是" + me + "的稿，" + side + "的稿另存为《" + copy + "》",
                path + " is " + me + "'s text; " + side + "'s text was saved as \u201c" + copy + "\u201d");
    }

    /** The 「两份都留」 sentences of every version that arrives with this pull (the lawyer's own included). */
    private List<String> keepBothNotes(long projectId, String tipBefore) {
        List<String> out = new ArrayList<>();
        try {
            for (VersionEntry e : repoService.commitsBetween(projectId, tipBefore, "HEAD", 50)) {
                String title = e.message() == null ? "" : e.message().trim();
                for (String prefix : KEEP_BOTH_TITLE_PREFIXES) {
                    if (title.startsWith(prefix)) { out.add(title.substring(prefix.length())); break; }
                }
            }
        } catch (Exception e) {
            log.debug("读取取回的版本标题失败（不影响取回）: project={}", projectId, e);
        }
        return out;
    }

    private static String cloudSideLabel() {
        return LangText.of("团队案件库", "Team Case Library");
    }

    /** 用账号密码换一个长期设备令牌，本地存下来（服务端 `/api/auth/device-token`）。 */
    public CloudConnection connect(String serverUrl, String username,
                                    String password, String deviceName, Long userId) {
        int end = serverUrl.length();
        while (end > 0 && serverUrl.charAt(end - 1) == '/') end--;
        String base = serverUrl.substring(0, end);
        String body = JSONUtil.toJsonStr(Map.of(
                "username", username, "password", password, "name", deviceName));
        JSONObject resp = JSONUtil.parseObj(httpPost(base + "/api/auth/device-token", body));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "连不上团队案件库：" + resp.getStr("message", "账号或密码不对"),
                    "Couldn't connect to the Team Case Library: " + resp.getStr("message", "incorrect username or password")));
        }
        JSONObject data = resp.getJSONObject("data");
        CloudConnection conn = new CloudConnection();
        conn.setUserId(userId);
        conn.setServerUrl(base);
        conn.setUsername(data.getStr("username"));
        conn.setDisplayName(data.getStr("displayName"));
        conn.setDeviceToken(data.getStr("token"));
        conn.setTokenId(data.getLong("tokenId", null));
        // 案件库那一侧的 userId：协作事件行判「这条是不是我干的」只能靠它
        conn.setRemoteUserId(data.getLong("userId", null));
        conn.setCreatedAt(LocalDateTime.now());
        return connectionRepository.save(conn);
    }

    /** 断开一个云端连接：尽力撤远端令牌 + 删本地连接与所有关联的项目绑定。 */
    public void disconnect(long connectionId, Long userId) {
        connectionRepository.findById(connectionId).filter(c -> ownedBy(c, userId)).ifPresent(conn -> {
            revokeRemoteToken(conn.getServerUrl(), conn.getTokenId(), conn.getDeviceToken());
            remoteRepository.findByConnectionId(connectionId).forEach(remoteRepository::delete);
            connectionRepository.delete(conn);
        });
    }

    /**
     * 尽力撤掉远端一枚长期设备令牌：断开连接、官方连接重桥换令牌之后共用。失败只记日志——
     * 撤不掉最多是远端多一枚不再有人用的令牌，不值得为它让断开或改名失败。
     */
    void revokeRemoteToken(String serverUrl, Long tokenId, String sessionToken) {
        revokeRemoteTokenReporting(serverUrl, tokenId, sessionToken);
    }

    /** 去对方服务器作废设备令牌的结果。除 {@link #REVOKED} 外都是固定的失败类别，可以落库、记日志。 */
    public enum RevokeOutcome {
        /** 远端已作废，或远端已不认这枚令牌（4010）。 */
        REVOKED,
        /** 本机没有记远端令牌行 id（旧连接），无从作废。 */
        NO_REMOTE_TOKEN_ID,
        /** 远端回了非 0 的业务码。 */
        REJECTED,
        /** 连不上、非 200 或回包读不懂。 */
        UNREACHABLE,
        /** 本机没有可用的云端同步服务。 */
        NOT_ATTEMPTED
    }

    /**
     * 同上，但把结果交给调用方。注销账号用它，失败要告诉用户并留记录（dev-board#2701）。
     * 日志只记 {@link #serverIdentifier} 与失败类别：不记完整地址、对方回包的说明或异常文字——
     * 那些可能带着租户名、凭据、手机号或令牌（dev-board#2701 复审 P2）。
     */
    public RevokeOutcome revokeRemoteTokenReporting(String serverUrl, Long tokenId, String sessionToken) {
        RevokeOutcome outcome;
        if (tokenId == null) {
            outcome = RevokeOutcome.NO_REMOTE_TOKEN_ID;
        } else {
            try {
                JSONObject resp = JSONUtil.parseObj(httpPost(
                        serverUrl + "/api/auth/device-token/" + tokenId + "/revoke", "{}", sessionToken));
                int code = resp.getInt("code", 1);
                outcome = code == 0 || code == com.checkba.config.GlobalExceptionHandler.CODE_UNAUTHENTICATED
                        ? RevokeOutcome.REVOKED : RevokeOutcome.REJECTED;
            } catch (Exception e) {
                outcome = RevokeOutcome.UNREACHABLE;
            }
        }
        if (outcome != RevokeOutcome.REVOKED && outcome != RevokeOutcome.NO_REMOTE_TOKEN_ID) {
            log.warn("远端撤销设备令牌未成功: server={}, tokenId={}, kind={}", serverIdentifier(serverUrl), tokenId, outcome);
        }
        return outcome;
    }

    /**
     * 可以落库、记日志、给用户看的服务器标识：只留 scheme://host[:port]，去掉用户名口令、路径、查询与片段。
     * 不是 http/https 或读不出主机名的，一律 {@code unknown}。
     */
    public static String serverIdentifier(String serverUrl) {
        if (serverUrl == null) return "unknown";
        try {
            java.net.URI uri = new java.net.URI(serverUrl.trim());
            String scheme = uri.getScheme(), host = uri.getHost();
            if (scheme == null || host == null) return "unknown";
            scheme = scheme.toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return "unknown";
            String id = scheme + "://" + host.toLowerCase(java.util.Locale.ROOT) + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
            return id.length() > 255 ? "unknown" : id;
        } catch (java.net.URISyntaxException e) {
            return "unknown";
        }
    }

    /**
     * 明确「重新连接云端」换了令牌之后，把这条连接下每份已入库案卷的写门禁（awdCloudScope）
     * 换到新令牌上——与 share/clone 同一条显式绑定路径（{@link ProjectRepoService#bindCloudEpoch}），
     * 后台同步绝不调。逐份尽力：云端那份已经没了或没权限的，换不过来就留着，界面给
     * 「重新绑定这份案卷」（教程第 11 集）。
     */
    public void refenceConnectionProjects(long connectionId, Long userId) {
        CloudConnection conn = ownedConnection(connectionId, userId);
        explicitCloudOperation(conn, () -> {
            for (ProjectRemote remote : remoteRepository.findByConnectionId(connectionId)) {
                ReentrantLock lock = sessionService.repoLock(remote.getProjectId());
                lock.lock();
                try {
                    repoService.bindCloudEpoch(remote.getProjectId(),
                            conn.getServerUrl() + "/git/" + remote.getRemoteProjectId() + ".git",
                            conn.getUsername(), conn.getDeviceToken());
                } catch (RuntimeException e) {
                    log.warn("重新连接后案卷写门禁未换过来: project={} {}", remote.getProjectId(), e.getMessage());
                } finally {
                    lock.unlock();
                }
            }
            return null;
        });
    }

    /**
     * 「重新绑定这份案卷」的前半步：只拆掉本机这份案卷与云端案卷的绑定（{@code ProjectRemote}）。
     * 本机文件与版本历史不动，云端那份案卷也不动；随后由界面明确地再放进案件库一次
     * （{@link #shareToCloud}，带幂等键）。origin 与写门禁留着，下一次共享会整份覆盖。
     * 只许拆挂在自己连接上的绑定：多人共用一个后端时，别人的连接与绑定不归我拆。
     */
    public void unbindProject(long projectId, Long userId) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            if (repoService.repositoryMerging(projectId)) {
                throw VersionException.userFacing(LangText.of("请先把等你做选择的文件处理完", "Please finish choosing your files first"));
            }
            remoteRepository.findByProjectId(projectId).ifPresent(remote -> {
                ownedConnection(remote.getConnectionId(), userId);
                remoteRepository.delete(remote);
            });
            remoteNameCache.remove(projectId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * dev-board#2143 (privacy): takes this case off the client case library. The case server deletes the remote copy
     * with its members and access codes, so invited clients lose access at once; then the local binding goes (the
     * local case and its files stay). Only the remote owner may do this (the case server checks). Fails closed: if
     * the server refuses or can't be reached, nothing changes locally and the caller must not delete the local case.
     */
    public void removeFromCaseLibrary(long projectId, Long userId) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            ProjectRemote remote = requireRemoteBinding(projectId);
            CloudConnection conn = ownedConnection(remote.getConnectionId(), userId);
            JSONObject resp;
            try {
                resp = JSONUtil.parseObj(httpDelete(conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId(), conn.getDeviceToken()));
            } catch (RuntimeException unreachable) {
                throw VersionException.userFacing(LangText.of("连不上团队案件库，没有移除，请稍后再试",
                        "Couldn't reach the Team Case Library; nothing was removed. Please try again later"));
            }
            if (resp.getInt("code", 1) != 0) {
                throw VersionException.userFacing(LangText.of("没能从团队案件库移除：" + resp.getStr("message", "请重试"),
                        "Couldn't remove it from the Team Case Library: " + resp.getStr("message", "please try again")));
            }
            remoteRepository.delete(remote);
            remoteNameCache.remove(projectId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 移除之前先问：案件库那份还有哪些别处问不到的内容会一起删，{@code {assessments}}（dev-board#3020）。
     * 连不上、老版本没有这个接口、或回的不是这个形状都抛错：不知道，不能说成没有。
     */
    public Map<String, Object> libraryAlsoDeleted(long projectId, Long userId) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = ownedConnection(remote.getConnectionId(), userId);
        JSONObject resp = JSONUtil.parseObj(httpGet(
                conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/also-deleted",
                conn.getDeviceToken()));
        JSONObject data = resp.getInt("code", 1) == 0 ? resp.getJSONObject("data") : null;
        if (data == null || !(data.get("assessments") instanceof Boolean assessments)) {
            throw VersionException.userFacing(LangText.of(
                    "没能从案件库读到会一起删除的内容，请重试",
                    "Couldn't read from the case library what else would be deleted. Please try again."));
        }
        return Map.of("assessments", assessments);
    }

    public java.util.List<CloudConnection> listConnections(Long userId) {
        return connectionRepository.findByUserId(userId);
    }

    /**
     * 连接里存着长期设备令牌，等同于归属人在云端的身份：多人共用一个后端时，
     * 只要能引用别人的 connectionId 就能借他的令牌列/克隆对方的云端项目。
     * 归属为空的旧行（本列上线前建的）一律当作不可用，重新连接一次即可。
     */
    private boolean ownedBy(CloudConnection conn, Long userId) {
        return userId != null && userId.equals(conn.getUserId());
    }

    /** 找不到与不归属一律用同一句话，避免成为连接是否存在的探测口。 */
    private CloudConnection ownedConnection(long connectionId, Long userId) {
        return connectionRepository.findById(connectionId)
                .filter(c -> ownedBy(c, userId))
                .orElseThrow(() -> new VersionException("云端连接不存在: " + connectionId));
    }

    // ==================== 共享上云 / 从云端接入（Task 10） ====================

    /**
     * 把一个还没共享过的本地项目上云：服务端建一个新项目 → prepare-remote（建空仓等首推）→
     * 本地配好 origin → 首推整段历史（不同于日常上传，这里 master 在服务端是分支新建，
     * WorkSessionService.ingestPushedMainline 走 zeroId 全量物化分支）。
     * 守卫：项目未共享过；本地已开版本记录（否则律师看不懂"共享"是什么意思）；
     * 仓库不在合并窗口中（同上传/更新的既有纪律）。
     */
    public Map<String, Object> shareToCloud(long projectId, long connectionId, Long userId) {
        CloudConnection connection=ownedConnection(connectionId,userId);
        return explicitCloudOperation(connection,()->shareToCloudBound(projectId,connectionId,userId));
    }

    private final Map<String, String> shareRequestIds = new java.util.concurrent.ConcurrentHashMap<>();

    private Map<String,Object> shareToCloudBound(long projectId,long connectionId,Long userId) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            if (remoteRepository.findByProjectId(projectId).isPresent()) {
                throw VersionException.userFacing(LangText.of("这份案卷已经在团队案件库里了", "This case file is already in the Team Case Library"));
            }
            if (!repoService.isInitialized(projectId)) {
                throw VersionException.userFacing(LangText.of("请先开启版本记录，再放进团队案件库", "Please enable version history before adding this to the Team Case Library"));
            }
            if (repoService.repositoryMerging(projectId)) {
                throw VersionException.userFacing(LangText.of("请先把等你做选择的文件处理完", "Please finish choosing your files first"));
            }
            CloudConnection conn = ownedConnection(connectionId, userId);
            String localName = projectRepository.findById(projectId)
                    .map(Project::getName).orElse(LangText.of("未命名项目", "Untitled Project"));

            // 建项目 POST 非幂等且读超时只有 15s：服务端建成但应答慢时客户端看到「不可达」，重试会造第二个。
            // 带 clientRequestId 让服务端按键去重；键在本进程内跟随（项目, 连接），收到应答后才丢弃。
            // 旧服务端不认这个字段会忽略它，行为退回原样。
            String shareKey = projectId + ":" + connectionId;
            String requestId = shareRequestIds.computeIfAbsent(shareKey, k -> java.util.UUID.randomUUID().toString());
            String createBody = JSONUtil.toJsonStr(Map.of("projectType", "BLANK", "name", localName, "clientRequestId", requestId));
            JSONObject created = JSONUtil.parseObj(
                    httpPost(conn.getServerUrl() + "/api/projects", createBody, conn.getDeviceToken()));
            shareRequestIds.remove(shareKey);
            long remoteProjectId = created.getLong("id");

            // 服务端项目已经建好：往后任何一步失败都会留下云端孤儿项目，整段包
            // try/catch 补偿删除（尽力而为，删除失败只 log.warn），再原样重抛。
            try {
                JSONObject prep = JSONUtil.parseObj(httpPost(
                        conn.getServerUrl() + "/api/projects/" + remoteProjectId + "/version/prepare-remote",
                        "{}", conn.getDeviceToken()));
                if (prep.getInt("code", 1) != 0) {
                    throw VersionException.userFacing(LangText.of(
                            "没能放进团队案件库：" + prep.getStr("message", "请重试"),
                            "Couldn't add this to the Team Case Library: " + prep.getStr("message", "please try again")));
                }

                repoService.setRemoteOrigin(projectId, conn.getServerUrl() + "/git/" + remoteProjectId + ".git");
                repoService.bindCloudEpoch(projectId,conn.getServerUrl() + "/git/" + remoteProjectId + ".git",conn.getUsername(),conn.getDeviceToken());
                uploadObjects(projectId, conn, String.valueOf(remoteProjectId));
                ProjectRepoService.PushOutcome out = repoService.pushMainlineToOrigin(
                        projectId, conn.getUsername(), conn.getDeviceToken());
                if (!out.pushed()) {
                    throw new VersionException("首推云端失败: project=" + projectId + " " + out.message());
                }

                ProjectRemote remote = new ProjectRemote();
                remote.setProjectId(projectId);
                remote.setConnectionId(connectionId);
                remote.setRemoteProjectId(String.valueOf(remoteProjectId));
                remote.setPendingUpload(false);
                remote.setLastSyncSha(repoService.resolveRef(projectId, repoService.mainBranch()));
                remote.setCreatedAt(LocalDateTime.now());
                remoteRepository.save(remote);

                Map<String, Object> result = new HashMap<>();
                result.put("remoteProjectId", remoteProjectId);
                return result;
            } catch (RuntimeException e) {
                deleteRemoteProjectBestEffort(conn, remoteProjectId);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /** 共享上云半途失败的补偿：尽力删掉刚建好的云端孤儿项目，删除失败只 log.warn，不掩盖原异常。 */
    private void deleteRemoteProjectBestEffort(CloudConnection conn, long remoteProjectId) {
        try {
            JSONObject resp = JSONUtil.parseObj(httpDelete(
                    conn.getServerUrl() + "/api/projects/" + remoteProjectId, conn.getDeviceToken()));
            if (resp.getInt("code", 1) != 0) {
                log.warn("补偿删除云端孤儿项目未成功: remoteProjectId={}, message={}",
                        remoteProjectId, resp.getStr("message"));
            }
        } catch (Exception e) {
            log.warn("补偿删除云端孤儿项目失败: remoteProjectId={}", remoteProjectId, e);
        }
    }

    /**
     * 从云端接入一个项目：有编辑权限时 prepare-remote（升级旧清单），只读参与人跳过远端写操作 →
     * 本地建一个新项目行 → 整仓克隆 → 读 HEAD 清单落库。清单必须是 v2——v1 清单里的节点
     * 没有跨机器一致的 uid，v2 是本机制的立身之本，旧格式一律拒绝、指引律师先在云端更新一次。
     */
    public Map<String, Object> cloneFromCloud(long connectionId, long remoteProjectId, Long localUserId) {
        return cloneFromCloud(connectionId, remoteProjectId, localUserId, null);
    }

    /**
     * localRoot 非空（dev-board#1040）：取回到用户自选的文件夹，新项目按「本机文件夹项目」落地
     * （{@code Project.localRoot} = 该目录，workTree 随之指向它，gitDir 仍在全局 data 根下，
     * 用户文件夹里不会多出 .git）。目录不存在就建、非空拒绝；校验与 open-local 同一套
     * （{@code LocalProjectService.prepareCloneTarget}）。是否允许走这条路由调用方按
     * local-folder-projects 开关判定。localRoot 为空时行为与原来完全一样（托管目录）。
     */
    public Map<String, Object> cloneFromCloud(long connectionId, long remoteProjectId, Long localUserId,
                                              String localRoot) {
        CloudConnection connection=ownedConnection(connectionId,localUserId);
        var alreadyHere=remoteRepository.findByConnectionIdAndRemoteProjectId(connectionId,String.valueOf(remoteProjectId));
        if(alreadyHere.isPresent()) {
            Map<String,Object> existing=new HashMap<>();
            existing.put("localProjectId",alreadyHere.get().getProjectId());existing.put("alreadyLocal",true);
            return existing;
        }
        return explicitCloudOperation(connection,()->cloneFromCloudBound(connectionId,remoteProjectId,localUserId,localRoot));
    }

    private Map<String,Object> cloneFromCloudBound(long connectionId,long remoteProjectId,Long localUserId,String localRoot) {
        CloudConnection conn = ownedConnection(connectionId, localUserId);

        // 换机器取回的查重：这份案卷本机已经有了就把既有的本机 id 还回去，不再造第二个
        // ——两份各带一个 origin 绑定，律师会在两个项目里各改一半而谁也不知道另一半的存在。
        var alreadyHere = remoteRepository.findByConnectionIdAndRemoteProjectId(
                connectionId, String.valueOf(remoteProjectId));
        if (alreadyHere.isPresent()) {
            Map<String, Object> existing = new HashMap<>();
            existing.put("localProjectId", alreadyHere.get().getProjectId());
            existing.put("alreadyLocal", true);
            return existing;
        }

        Map<String, Object> remoteProject = listRemoteProjects(connectionId, localUserId).stream()
                .filter(m -> m.get("id") != null)
                .filter(m -> remoteProjectId == ((Number) m.get("id")).longValue())
                .findFirst().orElse(Map.of());
        // prepare-remote 可建仓、重置空仓或提交旧清单升级，只能由明确的写角色尝试。
        // 列表只是快照；服务端仍校验当前写权限。未知角色不尝试写操作，Git 读取仍独立鉴权。
        Object role = remoteProject.get("myRole");
        if ("OWNER".equals(role) || "ADMIN".equals(role) || "PARTICIPANT".equals(role)) {
            JSONObject prep = JSONUtil.parseObj(httpPost(
                    conn.getServerUrl() + "/api/projects/" + remoteProjectId + "/version/prepare-remote",
                    "{}", conn.getDeviceToken()));
            if (prep.getInt("code", 1) != 0) {
                throw VersionException.userFacing(LangText.of(
                        "没能取到本机：" + prep.getStr("message", "请重试"),
                        "Couldn't pull this to your machine: " + prep.getStr("message", "please try again")));
            }
        }
        String remoteName = (String) remoteProject.get("name");
        if (remoteName == null) remoteName = LangText.of("案件库里的案卷", "A case file in the library");

        // 列表读取与可选 prepare-remote 完成后才创建目标文件夹；后续失败统一补偿清理。
        com.checkba.service.LocalProjectService.CloneTarget target = null;
        if (localRoot != null && !localRoot.isBlank()) {
            var lps = localProjectService();
            if (lps == null) {
                throw VersionException.userFacing(LangText.of(
                        "当前部署不支持取回到自选文件夹", "This deployment does not support choosing a folder for pulled case files"));
            }
            try {
                target = lps.prepareCloneTarget(localRoot);
            } catch (IllegalArgumentException e) {
                throw VersionException.userFacing(e.getMessage());
            }
        }

        Project project = new Project();
        project.setName(remoteName);
        project.setProjectType("BLANK");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(localUserId);
        if (target != null) project.setLocalRoot(target.root().toString());
        project.setCreatedAt(LocalDateTime.now());
        project = projectRepository.save(project);
        long localProjectId = project.getId();

        ReentrantLock lock = sessionService.repoLock(localProjectId);
        lock.lock();
        // 克隆之前就在的 gitDir 不是这次取回建的（另一份数据库留下的历史，dev-board#2204）：失败清理不许删它
        boolean gitDirExisted = Files.exists(repoService.gitDir(localProjectId), java.nio.file.LinkOption.NOFOLLOW_LINKS);
        try {
            // 本地 Project 行已经落库：往后任何一步失败都会留下打不开的幽灵项目
            // （DB 行 + 磁盘目录），整段包 try/catch 补偿清理，再原样重抛。
            try {
                repoService.cloneFromRemote(localProjectId,
                        conn.getServerUrl() + "/git/" + remoteProjectId + ".git",
                        conn.getUsername(), conn.getDeviceToken(),
                        () -> downloadObjects(localProjectId, conn, String.valueOf(remoteProjectId), "HEAD"));
                if (target != null) {
                    // JGit 带独立 gitDir 克隆时会在工作区写一个 ".git" 指路文件（gitdir: ...）。
                    // 本仓一切读写都显式传 gitDir/workTree，用不到它；留在用户自己的文件夹里
                    // 会让别的工具把它当成一个指向软件内部数据目录的 git 仓库。
                    Path gitLink = target.root().resolve(".git");
                    try {
                        if (Files.isRegularFile(gitLink)) Files.delete(gitLink);
                    } catch (IOException e) {
                        log.warn("清理取回文件夹里的 .git 指路文件失败: project={}, path={}", localProjectId, gitLink, e);
                    }
                }

                TreeManifest manifest = manifestService.readAtRef(localProjectId, "HEAD");
                if (manifest == null || manifest.version() < 2) {
                    throw VersionException.userFacing(LangText.of(
                            "这份案卷在案件库里还是旧格式，请让共享它的人先交一次稿，再来取",
                            "This case file is still in an old format in the library — please have whoever shared it submit a draft first, then pull again"));
                }
                long pulledProjectId = localProjectId;
                receive(pulledProjectId, null, List.of("HEAD"), () -> {
                    manifestService.applyToDatabase(pulledProjectId, manifest);
                    // C33：提交里有、清单里漏登的文件也要进文件树（dev-board#1866）
                    manifestService.indexTrackedFilesMissingFromTree(pulledProjectId, "HEAD");
                    return null;
                });

                ProjectRemote remote = new ProjectRemote();
                remote.setProjectId(localProjectId);
                remote.setConnectionId(connectionId);
                remote.setRemoteProjectId(String.valueOf(remoteProjectId));
                remote.setPendingUpload(false);
                remote.setLastSyncSha(repoService.resolveRef(localProjectId, repoService.mainBranch()));
                remote.setCreatedAt(LocalDateTime.now());
                remoteRepository.save(remote);
                if (target != null) {
                    localProjectService().announceLocalRoot(localProjectId, target.root().toString());
                }

                Map<String, Object> result = new HashMap<>();
                result.put("localProjectId", localProjectId);
                return result;
            } catch (RuntimeException e) {
                cleanupFailedClone(localProjectId, project, target, gitDirExisted);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /** 接入失败留下的本地半成品：删本地 Project 行 + 递归删 gitDir/workTree，清理失败只 log.warn，不掩盖原异常。 */
    private void cleanupFailedClone(long localProjectId, Project project,
                                    com.checkba.service.LocalProjectService.CloneTarget target, boolean gitDirExisted) {
        // 路径先算好再删项目行：workTree 按项目行的 localRoot 解析，行删了就解析回托管目录
        Path gitDir = repoService.gitDir(localProjectId);
        Path workTree = target != null ? target.root() : repoService.workTree(localProjectId);
        try {
            // Preserve the project row if object cleanup fails, so the remaining bytes stay attributable.
            repoService.objects().deleteProject(localProjectId);
            if (gitRepoLinks != null) gitRepoLinks.deleteWithProject(localProjectId);
            else projectRepository.delete(project);
        } catch (Exception e) {
            log.warn("接入失败清理本地项目行失败: project={}", localProjectId, e);
        }
        if (!gitDirExisted) {
            try {
                com.checkba.storage.OwnedTree.delete(gitDir);
            } catch (IOException e) {
                log.warn("接入失败清理版本库失败: project={}, dir={}", localProjectId, gitDir, e);
            }
        }
        if (target != null && !target.created()) {
            // 用户自己选的、原本就存在的空文件夹：清掉取回写进去的东西，文件夹本身留着
            deleteChildrenQuietly(localProjectId, workTree);
        } else {
            deleteDirectoryQuietly(localProjectId, workTree);
        }
    }

    private void deleteChildrenQuietly(long projectId, Path dir) {
        if (!Files.isDirectory(dir)) return;
        try (var children = Files.list(dir)) {
            children.forEach(child -> deleteDirectoryQuietly(projectId, child));
        } catch (Exception e) {
            log.warn("接入失败清理目录失败: project={}, dir={}", projectId, dir, e);
        }
    }

    private void deleteDirectoryQuietly(long projectId, Path dir) {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    log.warn("接入失败清理目录失败: project={}, path={}", projectId, p, e);
                }
            });
        } catch (Exception e) {
            log.warn("接入失败清理目录失败: project={}, dir={}", projectId, dir, e);
        }
    }

    /** 某个云端连接下、本账号能看到的全部项目——{id, name, projectType} 透传，供"从云端接项目"选择列表用。 */
    public List<Map<String, Object>> listRemoteProjects(long connectionId, Long userId) {
        CloudConnection conn = ownedConnection(connectionId, userId);
        String body = httpGet(conn.getServerUrl() + "/api/projects/my", conn.getDeviceToken());
        List<Map<String, Object>> out = new ArrayList<>();
        int skipped = 0;
        for (Object o : JSONUtil.parseArray(body)) {
            JSONObject j = (JSONObject) o;
            Long id = j.getLong("id");
            if (id == null) {
                skipped++;
                continue;
            }
            Map<String, Object> m = new HashMap<>();
            m.put("id", id);
            m.put("name", j.getStr("name"));
            m.put("projectType", j.getStr("projectType"));
            // 「取一份案卷」的列表里显示我在这份案卷里是什么身份（ProjectCardDTO 现成字段）：
            // 被邀请进来的人在取之前就该看得见自己是协作人还是只读。
            m.put("myRole", j.getStr("myRole"));
            out.add(m);
        }
        if (skipped > 0) {
            log.warn("云端项目列表中有 {} 条缺少 id 的脏数据，已跳过: connection={}", skipped, connectionId);
        }
        return out;
    }

    /**
     * 推主线（含里程碑标签）到云端。被拒（PushOutcome.rejected）曾经统一按 REMOTE_AHEAD
     * 归类置黄灯（Task 8），Task 9 升级：**前台**（background=false）且守卫允许时（无
     * ACTIVE 工作段、不在稿上——仓库是否在合并中已经在上面单独判过）自动走
     * {@link #integrateFromCloud} 同一条内核，干净合并/快进后重推成功才算 UPLOADED
     * （整合改写的文件 id 随 affectedFileIds 带回，重载链用），遇到真实内容冲突则
     * UploadStatus.CONFLICT 让仓库停在裁决窗口；守卫不允许（有未收尾的工作/站在稿上）
     * 维持旧行为：只置 pendingUpload，等律师自己处理完再手动上传或从云端更新。
     *
     * **后台路径（background=true，含结束工作的 onMainlineMerged 自动上传）被拒时一律
     * 不自动整合**，只刷新远端引用并置 pendingUpload，让状态区显示新稿，等律师前台处理。
     * 两条理由（v2 终审 I2）：① 后台整合会改写磁盘，却没有任何通道通知打开中的编辑器
     * 重载（v1 地雷 #11 的 autosave 覆盖形态——编辑器把整合前的旧字节写回，整合结果被
     * 静默冲掉）；② 后台整合撞上冲突会开出一个律师不知情的 MERGING 裁决窗口。
     *
     * background 没有真实用户上下文，前台自动合并需要的提交作者身份
     * 用当前云端连接的账号名兜底（conn 在这条路径上总是在场——远端已绑定才走得到这里）。
     *
     * <p>「推成功」还要再分一次真假（dev-board 0.44.1 清单 B3）：
     * {@code PushOutcome.pushed()} 把 git 的 OK 与 UP_TO_DATE 归成同一档，而手头有一段
     * 没收尾的活时主线一动没动（那次编辑还在工作段分支上），推上去的就是 UP_TO_DATE——
     * 一个字节都没送出去。这一档回 {@link UploadStatus#NOTHING_TO_SUBMIT}，两条路都不能走：
     * 不许报 UPLOADED（界面会弹一句「已交稿」而什么都没交），也不许动
     * pendingUpload/lastSyncSha（这次没有发生任何同步）。前端的三步清单本该在点下去
     * 之前就拦住（#848），这一档是它漏拦之后唯一的兜底。
     */
    public UploadResult uploadToCloud(long projectId, boolean background) {
        // dev-board#2035：repoLock 只罩本地步骤（读引用、判合并中、落结果）。版本对象上传、push、
        // 被拒后的 fetch 都走广域网，云端慢或挂了能卡好几分钟；以前整段持锁，结束工作 /
        // 退出前保存 / 其他项目操作全在锁上排队（#2033 退出卡死的根因）。
        // 锁外推送是安全的：JGit push 开始时读一次 master，推的就是那一刻的提交；期间本机再
        // 提交只会让主线比 origin 新，cloudStatus 的 localAhead 照样会报「有改动还没交稿」。
        ReentrantLock lock = sessionService.repoLock(projectId);
        CloudConnection conn;
        String remoteId;
        String mainSha;
        boolean deliversNothing;
        lock.lock();
        try {
            var remoteOpt = remoteRepository.findByProjectId(projectId);
            if (remoteOpt.isEmpty()) {
                return new UploadResult(UploadStatus.NOT_LINKED, null);
            }
            ProjectRemote remote = remoteOpt.get();
            conn = connectionOf(remote);
            remoteId = remote.getRemoteProjectId();
            if (repoService.repositoryMerging(projectId)) {
                return new UploadResult(UploadStatus.REMOTE_AHEAD, LangText.of("请先把等你做选择的文件处理完", "Please finish choosing your files first"));
            }
            // 推之前先记下「这次推得出去东西吗」：主线与本机已知的 origin/master 相同时，
            // git 只会回一句 UP_TO_DATE，一个字节都没送出去。**必须在 push 之前读**——
            // 那次 push 自己就会把 refs/remotes/origin/master 更新掉（file:// 与 http
            // 都一样，探针实测），推完再读就永远相等，每次交稿都会被误判成「没东西可交」。
            mainSha = repoService.resolveRef(projectId, repoService.mainBranch());
            deliversNothing = mainSha != null
                    && mainSha.equals(repoService.originMasterSha(projectId));
        } finally {
            lock.unlock();
        }
        try {
            ProjectRepoService.PushOutcome out = pushOutsideLock(projectId, conn, remoteId, background);
            if (!out.pushed() && background) {
                // 被拒的 push 不会更新 origin/master；只 fetch 引用，让下一次状态快照
                // 看见新稿，不整合、切换分支或改写打开中的文件。失败沿用离线待交稿状态。
                repoService.fetchFromOrigin(projectId, conn.getUsername(), conn.getDeviceToken());
            }
            lock.lock();
            try {
                return recordUpload(projectId, background, conn, mainSha, deliversNothing, out);
            } finally {
                lock.unlock();
            }
        } catch (VersionException e) {
            // Asked outside the lock: a refusal may mean that the project has no owner (dev-board#2715)
            RemoteRole ownerless = isAccessRefused(e) || refusalReason(e).contains("Object endpoint status 403")
                    ? ownerlessOnLibrary(projectId, conn) : null;
            lock.lock();
            try {
                return ownerless != null ? waitForAnOwner(projectId, background, ownerless) : uploadFailed(projectId, background, e);
            } finally {
                lock.unlock();
            }
        }
    }

    /** 后台自动上传的网络段重试间隔（毫秒）；单测置零。前台交稿不重试，律师当场看结果。 */
    long[] backgroundRetryDelaysMs = {2_000L, 8_000L};

    /** 锁外：版本对象（大文件）上传 + 推主线。后台遇网络类失败按 {@link #backgroundRetryDelaysMs} 退避重试。 */
    private ProjectRepoService.PushOutcome pushOutsideLock(long projectId, CloudConnection conn, String remoteId,
                                                           boolean background) {
        int attempt = 0;
        while (true) {
            try {
                try {
                    uploadObjects(projectId, conn, remoteId);
                } catch (VersionException e) {
                    throw e;
                } catch (RuntimeException e) {
                    // 对象传输的网络失败是 UncheckedIOException 等运行时异常：归成 VersionException，
                    // 才会走重试、置「待上传」并按交稿失败如实告诉律师
                    throw new VersionException("版本对象上传失败: project=" + projectId, e);
                }
                return repoService.pushMainlineToOrigin(projectId, conn.getUsername(), conn.getDeviceToken());
            } catch (VersionException e) {
                if (!background || isAccessRefused(e) || e.isUserFacing() || attempt >= backgroundRetryDelaysMs.length) throw e;
                long delay = backgroundRetryDelaysMs[attempt++];
                log.info("后台上传失败，{} ms 后重试（第 {} 次）: project={}, err={}", delay, attempt, projectId, LogSafe.why(e));
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** 持锁：按推送结果落状态（行可能在网络段里被解绑，重新读）。 */
    private UploadResult recordUpload(long projectId, boolean background, CloudConnection conn, String mainSha,
                                      boolean deliversNothing, ProjectRepoService.PushOutcome out) {
        var remoteOpt = remoteRepository.findByProjectId(projectId);
        if (remoteOpt.isEmpty()) {
            return new UploadResult(UploadStatus.NOT_LINKED, null);
        }
        ProjectRemote remote = remoteOpt.get();
        if (out.pushed()) {
            // 什么都没送出去、而本机还有一段没收尾的活：那段活还在工作段分支上，
            // 一版都没收成，所以确实没有可交的东西。报 UPLOADED 就是把「什么都
            // 没交」说成「已交稿」（dev-board 0.44.1 清单 B3 真机实测到的那一句）。
            // 也不许动 pendingUpload / lastSyncSha：这次根本没有同步发生，清掉黄灯
            // 等于替律师宣布都交上去了；置上黄灯同样不对——没有哪一次交稿被拒。
            //
            // 不为此跳过 push：那一次 push 的 refspec 里还带着里程碑标签，主线没动
            // 但律师刚给某一版起了名字时，跳过就等于把这个名字永远留在本机。
            if (deliversNothing && sessionService.activeSession(projectId).isPresent()) {
                return new UploadResult(UploadStatus.NOTHING_TO_SUBMIT, LangText.of(
                        "手头这段工作还没结束，还没有可以交的版。先结束本次工作，再交稿。",
                        "Your current work session isn't wrapped into a version yet, so there's nothing to submit. End this work session first, then submit."));
            }
            remote.setPendingUpload(false);
            remote.setLastSyncSha(mainSha);
            remoteRepository.save(remote);
            return new UploadResult(UploadStatus.UPLOADED, null);
        }
        if (!background && canAutoIntegrate(projectId)) {
            String authorName = conn.getDisplayName() != null ? conn.getDisplayName() : conn.getUsername();
            UpdateResult integrated = integrateFromCloud(projectId, conn, null, authorName);
            if (integrated.status() == UpdateStatus.UPDATED
                    || integrated.status() == UpdateStatus.UP_TO_DATE) {
                if (!integrated.landedOnCloud()) {
                    // 合并在本地落地了，回传却没到云端（重推又被拒/网络断）：报
                    // UPLOADED 就是把真失败说成成功——界面显示「已交稿」，而同事
                    // 永远看不到这份合并。黄灯已由 completeCloudMerge 置上，这里
                    // 只说实话；affectedFileIds 照常带回，整合改写过的磁盘仍要走
                    // 重载链。
                    return new UploadResult(UploadStatus.OFFLINE_PENDING,
                            LangText.of("这次没能交稿，改动已经记下，稍后还可以再交", "This submission didn't go through — your changes are saved and you can submit again later"),
                            integrated.affectedFileIds());
                }
                return new UploadResult(UploadStatus.UPLOADED, null,
                        integrated.affectedFileIds());
            }
            if (integrated.status() == UpdateStatus.CONFLICT) {
                remote.setPendingUpload(true);
                remoteRepository.save(remote);
                // 不说「同一处」：文档类是整份字节比对，两边都动过就整份进裁决清单，
                // 说成同一处会让律师低估选错一边的代价（口径同 AdoptConflictDialog.hintText）。
                return new UploadResult(UploadStatus.CONFLICT, LangText.of("有几份文件同事也改过，需要你选一下整份留哪一边", "A colleague also edited a few files — please pick which version to keep for each"));
            }
            // 走到这里只剩 OFFLINE（fetch 联不上）：整合本身没能进行，落回旧行为。
        }
        remote.setPendingUpload(true);
        remoteRepository.save(remote);
        return new UploadResult(UploadStatus.REMOTE_AHEAD, LangText.of("同事交了新稿，先结束手头这段工作再交稿", "A colleague submitted a new draft — please finish your current work session before submitting"));
    }

    /** What the library says now, or null when the project has an owner or that cannot be told. */
    private RemoteRole ownerlessOnLibrary(long projectId, CloudConnection conn) {
        ProjectRemote remote = remoteRepository.findByProjectId(projectId).orElse(null);
        if (remote == null) return null;
        RemoteRole known = remoteRoleCache.remove(projectId);
        describeMyRole(projectId, remote, conn, new HashMap<>());
        RemoteRole now = remoteRoleCache.get(projectId);
        if (now == null && known != null) remoteRoleCache.put(projectId, known);
        return now != null && now.withoutOwner() ? now : null;
    }

    /** 持锁：这份案卷没有负责人，案件库谁的改动都不收。改动留在本机「待上传」，有了负责人再交。 */
    private UploadResult waitForAnOwner(long projectId, boolean background, RemoteRole role) {
        remoteRepository.findByProjectId(projectId).ifPresent(remote -> {
            remote.setPendingUpload(true);
            remoteRepository.save(remote);
        });
        log.info("交稿未上传：案件库上的项目没有负责人: project={}, state={}", projectId, role.ownerState());
        if (background) return new UploadResult(UploadStatus.OFFLINE_PENDING, null);
        if (!Project.OWNER_OWNERLESS.equals(role.ownerState())) throw VersionException.ownership(LangText.of("归属正在核对，改动已保存在本机。",
                "Ownership is being checked. Your changes are saved on this computer."), VersionException.PROJECT_OWNERLESS);
        throw VersionException.ownership(role.canClaim()
                ? LangText.of("此项目需要新的负责人。改动已保存在此电脑，尚未同步。接手后就能继续编辑。",
                        "This project needs a new owner. Your changes are saved on this computer and not synced yet. Take over the project to keep editing.")
                : LangText.of("此项目需要新的负责人。改动已保存在此电脑，尚未同步。",
                        "This project needs a new owner. Your changes are saved on this computer and not synced yet."),
                VersionException.PROJECT_OWNERLESS);
    }

    /** 持锁：上传/整合失败的统一收尾（行可能已被解绑）。 */
    private UploadResult uploadFailed(long projectId, boolean background, VersionException e) {
        if (isAccessRefused(e)) {
            // C8：案件库按权限拒收（git-receive-pack not permitted）——只读成员或已被移出。重试永远
            // 不会成功，不许说「稍后还可以再交」，也不置「待上传」：改动留在这台电脑的版本记录里，
            // 但没有、也不会交到案件库。说清楚原因和该找谁。
            // C12b retest: the underlying git/HTTP reason must be in the log; the user-facing text replaces it.
            log.warn("交稿被案件库按权限拒绝: project={}, reason={}", projectId, refusalReason(e), e);
            RemoteRole role = remoteRoleCache.get(projectId);
            String owner = role != null && role.ownerName() != null ? role.ownerName()
                    : LangText.of("案卷负责人", "the case owner");
            throw VersionException.userFacing(LangText.of(
                    "交稿没有成功：你在这份案卷里是只读成员（或已不在参与人里），改动不会交到案件库。"
                            + "你的改动仍保存在这台电脑上。需要修改请联系" + owner + "开通协作人权限。",
                    "Not submitted: you're a read-only member of this case file (or no longer a member), so your "
                            + "changes can't reach the Team Case Library. They are still saved on this computer. "
                            + "Ask " + owner + " for edit rights."));
        }
        remoteRepository.findByProjectId(projectId).ifPresent(remote -> {
            remote.setPendingUpload(true);
            remoteRepository.save(remote);
        });
        log.warn("上传/整合失败: project={}", projectId, e);
        if (background) {
            return new UploadResult(UploadStatus.OFFLINE_PENDING, null);
        }
        if(e.isUserFacing())throw e;
        throw VersionException.userFacing(LangText.of("这次没能交稿，改动已经记下，稍后还可以再交", "This submission didn't go through — your changes are saved and you can submit again later"));
    }

    /** 上传被拒后能否自动整合：仓库是否在合并中，调用方已经判过；这里只补活跃工作/稿两道守卫。 */
    private boolean canAutoIntegrate(long projectId) {
        return sessionService.activeSession(projectId).isEmpty() && !sessionService.onDraftBranch(projectId);
    }

    /**
     * 不联网的云端状态快照（/status 与云端状态区吃它）。
     *
     * <p>{@code userId} 只用来回答「这几版新稿是不是我自己在另一台电脑上交的」
     * （spec 2026-09-14 §2.5）：同一个官网账号在两台机器上桥接案件库落到**同一行**
     * app_users，远端提交的署名与本机一模一样，光靠 ref 比较得出的
     * {@code remoteAhead} 只能说出「有新稿」，说不出是谁的——界面于是对着自己
     * 昨晚在办公室交的稿说「同事交了新稿」。传 null 就退化成原来那份纯 ref 快照。
     */
    public Map<String, Object> cloudStatus(long projectId, Long userId) {
        var remoteOpt = remoteRepository.findByProjectId(projectId);
        if (remoteOpt.isEmpty()) {
            return Map.of("linked", false);
        }
        ProjectRemote remote = remoteOpt.get();
        String serverUrl = connectionRepository.findById(remote.getConnectionId())
                .map(CloudConnection::getServerUrl).orElse(null);
        String origin = repoService.originMasterSha(projectId);
        boolean remoteAhead = origin != null
                && !repoService.isAncestor(projectId, origin, repoService.mainBranch());
        Map<String, Object> m = new HashMap<>();
        m.put("linked", true);
        m.put("serverUrl", serverUrl);
        m.put("remoteProjectId", remote.getRemoteProjectId());
        // C35（dev-board#1871）：「有改动还没交稿」不能只看「上次推送被拒/失败」那面旗子——保存版本之后、
        // 交稿落到案件库之前（上传中或上传失败），本机主线有案件库没有的版本，顶栏却会说「和大家的稿一致」，
        // 律师以为同事已经拿到了自己的稿。
        boolean localAhead = origin != null
                && !repoService.isAncestor(projectId, repoService.mainBranch(), origin);
        m.put("pendingUpload", Boolean.TRUE.equals(remote.getPendingUpload()) || localAhead);
        m.put("remoteAhead", remoteAhead);
        if (remoteAhead) {
            describeRemoteAhead(projectId, userId, m);
        }
        // C8/C10 gate (lane C 11-26): this local snapshot is re-read every 15 s and after every action, and it
        // replaced the online /check result, so 「只读成员」 / 「你已不在这份案卷里」 vanished within seconds and
        // 「有改动还没交稿」 + 交稿 came back. Carry the last observed membership; the next /check refreshes it.
        String removedOwner = removedFromLibrary.get(projectId);
        if (removedOwner != null) {
            m.put("removed", true);
            if (!removedOwner.isEmpty()) m.put("ownerName", removedOwner);
        } else {
            RemoteRole role = remoteRoleCache.get(projectId);
            if (role != null && role.myRole() != null) m.put("myRole", role.myRole());
            if (role != null && role.ownerName() != null) m.put("ownerName", role.ownerName());
            if (role != null && role.membersVersion() != null) m.put("membersVersion", role.membersVersion());
            if (role != null) role.describeOwner(m);
        }
        return m;
    }

    /** Last observed 「已被移出」 per project (owner name or ""), cleared when the library is readable again. */
    private final Map<Long, String> removedFromLibrary = new ConcurrentHashMap<>();

    /** 单参版本（userId 未知时的纯 ref 快照）。 */
    public Map<String, Object> cloudStatus(long projectId) {
        return cloudStatus(projectId, null);
    }

    // ========== 案件库展示名缓存（把 git 署名换成案件库账户的名字） ==========

    /**
     * 一个项目的「案件库账号名 → 展示名」快照。{@code expiresAt} 到点即失效；
     * **空表也会被缓存**——案件库连不上时不能让每一次 120 秒轮询都去重试一趟。
     */
    private record RemoteNames(Map<String, String> byUsername, long expiresAt) {}

    /** 缓存有效期。参与人改名是低频事件，十分钟内看到旧名字完全可以接受。 */
    static final long REMOTE_NAME_TTL_MS = 10 * 60 * 1000L;

    private final Map<Long, RemoteNames> remoteNameCache = new ConcurrentHashMap<>();

    /**
     * 案件库那边的「账号名 → 展示名」。版本行的 git 署名是**对方那台机器的本机展示名**
     * （单机模式下人人都叫「本机用户」），而事件行取的是案件库账户的展示名——
     * 同一屏里两种叫法。这张表就是把前者翻译成后者的字典。
     *
     * @param allowFetch 缓存里没有时允不允许打一趟请求。只有「案件库确实领先了、
     *                   此刻非说清是谁不可」的那条路传 true（{@link #describeRemoteAhead}）；
     *                   读历史/时间线一律传 false——列表渲染不该因为一个名字去联网。
     * @return 永不为 null；没有绑定案件库、取不到、或不许联网时是空表（调用方保持 git 署名）
     */
    public Map<String, String> remoteDisplayNames(long projectId, boolean allowFetch) {
        RemoteNames cached = remoteNameCache.get(projectId);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
            return cached.byUsername();
        }
        if (!allowFetch) return Map.of();
        return refreshRemoteDisplayNames(projectId);
    }

    /**
     * 真去案件库取一次参与人表并落缓存。整段吞异常：翻译不出名字只是让界面继续显示
     * git 署名（本列上线前的既有行为），不值得为它把云端状态或提交历史打成错误。
     */
    private Map<String, String> refreshRemoteDisplayNames(long projectId) {
        Map<String, String> names = Map.of();
        try {
            ProjectRemote remote = remoteRepository.findByProjectId(projectId).orElse(null);
            if (remote != null) {
                CloudConnection conn = connectionOf(remote);
                JSONObject resp = JSONUtil.parseObj(httpGet(
                        conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members",
                        conn.getDeviceToken()));
                if (resp.getInt("code", 1) == 0) {
                    names = namesFrom(resp.getJSONArray("data"));
                }
            }
        } catch (Exception e) {
            log.warn("读取案件库参与人展示名失败（历史照常显示 git 署名）: project={}", projectId, e);
        }
        remoteNameCache.put(projectId,
                new RemoteNames(names, System.currentTimeMillis() + REMOTE_NAME_TTL_MS));
        return names;
    }

    /** 已经拿到手的参与人表顺手落进缓存（proxyMembers / ensureRemoteUserId 各调一次）。 */
    private void cacheRemoteDisplayNames(long projectId, JSONArray rows) {
        Map<String, String> names = namesFrom(rows);
        if (names.isEmpty()) return; // 空表只在「真去取了一趟」时才值得缓存，见 refresh
        remoteNameCache.put(projectId,
                new RemoteNames(names, System.currentTimeMillis() + REMOTE_NAME_TTL_MS));
    }

    private static Map<String, String> namesFrom(JSONArray rows) {
        if (rows == null) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (Object o : rows) {
            if (!(o instanceof JSONObject row)) continue;
            String username = row.getStr("username");
            String display = row.getStr("displayName");
            if (username == null || username.isBlank()) continue;
            if (display == null || display.isBlank()) continue;
            out.put(username, display);
        }
        return out;
    }

    /** {@code master..origin/master} 最多走这么多版：状态条只需要计数与前三个名字。 */
    static final int REMOTE_AHEAD_WALK_CAP = 200;

    /** 状态条放得下的名字个数；总人数另走 {@code remoteAheadAuthorCount}。 */
    static final int REMOTE_AHEAD_NAME_CAP = 3;

    /** 作者去重时「本人」那一格的键。不用名字当键，免得同名的同事被并进来。 */
    private static final String SELF_AUTHOR_KEY = "\u0000self";

    /**
     * 往状态里补 {@code remoteAheadCount} / {@code remoteAheadAuthors} /
     * {@code remoteAheadAuthorCount} / {@code remoteAheadBySelf}。
     *
     * <p>名字最多给 {@value #REMOTE_AHEAD_NAME_CAP} 个（状态条只放得下这么多），但
     * {@code remoteAheadAuthorCount} 是**去重后的作者总数**——「张三等 N 人」里的 N
     * 要是拿名单长度算，四个人以上就永远说成 3 人。两个数字的量纲都受
     * {@link #REMOTE_AHEAD_WALK_CAP} 这一趟 walk 的上限约束。
     *
     * <p>算不出来只记日志、不抛也不填字段——这是一个**常驻的状态指示**，为了一句
     * 更准的话把整个云端状态接口打成 500，比显示那句笼统的「同事交了新稿」糟得多。
     */
    private void describeRemoteAhead(long projectId, Long userId, Map<String, Object> m) {
        try {
            List<VersionEntry> ahead = repoService.commitsBetween(
                    projectId, repoService.mainBranch(), ORIGIN_MASTER, REMOTE_AHEAD_WALK_CAP);
            if (ahead.isEmpty()) return;
            // C23 (lane C nit): client portal materials are not anyone's 稿 — count them apart, out of the authors
            int materials = (int) ahead.stream().filter(e -> HistoryTypeClassifier.CLIENT_SUBMISSION.equals(e.kind())).count();
            ahead = ahead.stream().filter(e -> !HistoryTypeClassifier.CLIENT_SUBMISSION.equals(e.kind())).toList();
            m.put("remoteAheadMaterials", materials);
            m.put("remoteAheadCount", ahead.size());
            // 案件库确实领先了、这句话非说清是谁不可——只有这条路允许为一个名字联网一次
            Map<String, String> remoteNames = remoteDisplayNames(projectId, true);
            // 「我是谁」整趟循环只算一次（这一趟最多 200 版）
            VersionAuthorResolver.SelfIdentity me = authorResolver != null && userId != null
                    ? authorResolver.selfIdentity(projectId, userId) : null;
            // 去重键 → 显示名。本人历史上用过几个署名都只占 SELF_AUTHOR_KEY 这一格（dev-board#647：
            // 旧实现按 git 署名去重，同一个人的三个年代的旧署名被数成三个同事）；哨兵键与
            // 真名分开，恰好与我同名的同事也不会被并进「本人」那一格。
            LinkedHashMap<String, String> distinct = new LinkedHashMap<>();
            boolean allSelf = me != null;
            for (VersionEntry e : ahead) {
                boolean self = me != null && authorResolver.isSelf(e, me);
                if (!self) allSelf = false;
                String name = VersionAuthorResolver.preferredAuthorName(
                        e, remoteNames, self ? me.displayName() : null);
                if (name == null || name.isBlank()) continue;
                distinct.putIfAbsent(self ? SELF_AUTHOR_KEY : name, name);
            }
            List<String> authors = new ArrayList<>();
            for (String name : distinct.values()) {
                if (authors.size() >= REMOTE_AHEAD_NAME_CAP) break;
                authors.add(name);
            }
            m.put("remoteAheadAuthors", authors);
            m.put("remoteAheadAuthorCount", distinct.size());
            // 「全部都是我」才算本人——只要掺进一版同事的，界面就该说同事的名字。
            m.put("remoteAheadBySelf", allSelf);
        } catch (Exception e) {
            log.warn("统计远端新稿的作者失败（状态照常给）: project={}", projectId, e);
        }
    }

    /**
     * 联网检查一次云端状态：fetch 最新 origin/master → 回 cloudStatus（remoteAhead 会反映
     * fetch 后的结果）。云端不可达是正常场景（黄灯态本就允许离线）——绝不抛，只在结果里
     * 多带一个 offline:true，cloudStatus 原有字段照常给（沿用 fetch 之前已知的状态）。
     */
    public Map<String, Object> checkCloud(long projectId, Long userId) {
        return checkCloud(projectId, userId, false);
    }

    /**
     * C9（CEO 11-28）：律师亲手点「刷新状态」时 {@code freshRole}=true——角色不走 60 秒缓存，负责人刚改的角色立刻生效；
     * 自动核对（回到窗口、打开文件、两分钟一次）照旧「一分钟最多读一次成员名单」。
     */
    public Map<String, Object> checkCloud(long projectId, Long userId, boolean freshRole) {
        if (freshRole) remoteRoleCache.remove(projectId);
        var remoteOpt = remoteRepository.findByProjectId(projectId);
        if (remoteOpt.isEmpty()) {
            return Map.of("linked", false);
        }
        // C24（lane C 线程转储）：联网的几步（fetch、参与人表、大文件状态）都不持仓库锁——上行被大文件备份
        // 占满时连 TLS 握手都能卡上几分钟，持锁期间状态 / 保存 / 交稿全被拒成「正在整理版本」。只有两步
        // 本地操作持锁：开头判合并窗口，fetch 回来后再判一次并把 origin/master 挪到位。
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            // 合并窗口期间不动 origin/master（v2 终审 I3）：窗口判定靠「MERGE_HEAD 等于/是 origin/master 的
            // 祖先」反查，挪一次就把开着的冲突窗口孤儿化（三语境都对不上号，弹窗消失、裁决端点全拒）。
            // 状态照常给本地快照，多带 merging:true。
            if (repoService.repositoryMerging(projectId)) return mergingStatus(projectId, userId);
        } finally {
            lock.unlock();
        }
        CloudConnection conn = connectionOf(remoteOpt.get());
        String fetched;
        try {
            // 抓到专用引用上，不碰 origin/master：抓取期间开出的合并窗口也看不到它动
            fetched = repoService.fetchOriginForCheck(projectId, conn.getUsername(), conn.getDeviceToken());
            removedFromLibrary.remove(projectId); // readable again (e.g. re-added)
        } catch (Exception e) {
            Map<String, Object> m = lockedStatus(projectId, userId);
            if (isAccessRefused(e)) {
                // C10：案件库明确拒绝读取（git-upload-pack not permitted）= 已不在这份案卷的参与人里，
                // 不是网络抖动；负责人名字用最近一次取到的
                log.info("云端状态检查：案件库拒绝读取，本机账号已不在参与人里: project={}", projectId);
                RemoteRole last = remoteRoleCache.remove(projectId);
                m.put("removed", true);
                if (last != null && last.ownerName() != null) m.put("ownerName", last.ownerName());
                removedFromLibrary.put(projectId, last != null && last.ownerName() != null ? last.ownerName() : "");
                return m;
            }
            log.warn("云端状态检查 fetch 失败，仅回退为离线态: project={}", projectId, e);
            com.checkba.service.ServerMaintenance.check(conn.getServerUrl());
            m.put("offline", true);
            return m;
        }
        Map<String, Object> m;
        lock.lock();
        try {
            if (repoService.repositoryMerging(projectId)) return mergingStatus(projectId, userId);
            repoService.publishCheckedOrigin(projectId, fetched);
            m = new HashMap<>(cloudStatus(projectId, userId));
        } finally {
            lock.unlock();
        }
        describeMyRole(projectId, remoteOpt.get(), conn, m);
        if (objectSync != null) {
            try {
                List<String> blocked = objectSync.largeFilesBlockingSubmit(projectId,
                        conn.getServerUrl() + "/git/" + remoteOpt.get().getRemoteProjectId() + ".git",
                        conn.getUsername(), conn.getDeviceToken());
                if (!blocked.isEmpty()) {
                    // C12：版本里有大文件而文件云端备份没开——现在就告诉律师，别等交稿才弹一句
                    m.put("largeFilesNeedBackup", true);
                    m.put("largeFiles", blocked.stream().filter(p -> !p.isBlank())
                            .map(p -> p.contains("/") ? p.substring(p.lastIndexOf('/') + 1) : p).toList());
                }
            } catch (Exception e) {
                log.warn("检查大文件备份状态失败（状态照常给）: project={}", projectId, e);
            }
        }
        return m;
    }

    private Map<String, Object> mergingStatus(long projectId, Long userId) {
        Map<String, Object> m = new HashMap<>(cloudStatus(projectId, userId));
        m.put("merging", true);
        return m;
    }

    private Map<String, Object> lockedStatus(long projectId, Long userId) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try { return new HashMap<>(cloudStatus(projectId, userId)); }
        finally { lock.unlock(); }
    }

    /**
     * C8/C10：我在案件库里的角色（{@code myRole}：OWNER / ADMIN / PARTICIPANT / READ_ONLY）与负责人名字
     * （{@code ownerName}），联网核对时顺带取一次参与人表（{@value #REMOTE_ROLE_TTL_MS} 毫秒缓存）。
     * 只读成员据此在桌面端打开只读、不给交稿——服务端照旧拒绝写入，这里只是别让律师白改一场。
     * 取不到就不填字段，绝不因此把云端状态打成错误。
     */
    /** membersVersion (C48): a fingerprint of the member list (username + role), so the page re-reads members only on a change. */
    record RemoteRole(String myRole, String ownerName, long expiresAt, String membersVersion,
                      String ownerState, Long ownerRevision, boolean canClaim, boolean firmMatter,
                      Map<String, Object> invitation) {
        /** No owner, or not known yet whose it is: the library takes nobody's changes until that is settled. */
        boolean withoutOwner() { return ownerState != null && !Project.OWNER_ACTIVE.equals(ownerState); }

        /** Only for a project whose owner closed their account or asks this person to take over; older libraries never say (dev-board#2715). */
        void describeOwner(Map<String, Object> m) {
            if (invitation != null) {
                m.put("handoverInvitation", invitation);
                m.put("ownerState", Project.OWNER_ACTIVE); // only an owner can ask
            }
            if (ownerState == null) return;
            m.put("ownerState", ownerState);
            m.put("ownerRevision", ownerRevision);
            m.put("canClaim", canClaim);
            m.put("firmMatter", firmMatter);
        }
    }

    static final long REMOTE_ROLE_TTL_MS = 60_000L;

    private final Map<Long, RemoteRole> remoteRoleCache = new ConcurrentHashMap<>();

    private void describeMyRole(long projectId, ProjectRemote remote, CloudConnection conn, Map<String, Object> m) {
        try {
            RemoteRole role = remoteRoleCache.get(projectId);
            if (role == null || role.expiresAt() < System.currentTimeMillis()) {
                JSONObject resp = JSONUtil.parseObj(httpGet(
                        conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members",
                        conn.getDeviceToken()));
                if (resp.getInt("code", 1) != 0) return;
                JSONArray rows = resp.getJSONArray("data");
                cacheRemoteDisplayNames(projectId, rows);
                String mine = null, owner = null;
                // The library says so itself; the row is what one that doesn't yet still shows
                String said = resp.getStr("ownerState");
                boolean ownerGone = said != null && !Project.OWNER_ACTIVE.equals(said);
                java.util.TreeSet<String> who = new java.util.TreeSet<>();
                if (rows != null) {
                    for (Object o : rows) {
                        if (!(o instanceof JSONObject row)) continue;
                        String r = row.getStr("role");
                        who.add(row.getStr("username") + "\u0000" + r);
                        ownerGone |= row.getBool("owner", false) && row.getBool("deleted", false);
                        // C38: the library marks its owner with owner=true and role ADMIN; to this lawyer that is OWNER
                        if (conn.getUsername() != null && conn.getUsername().equals(row.getStr("username")))
                            mine = row.getBool("owner", false) ? "OWNER" : r;
                        // C6: the library marks its case owner with owner=true (role is ADMIN); older libraries never did
                        if ((row.getBool("owner", false) || "OWNER".equals(r)) && owner == null) owner = row.getStr("displayName");
                    }
                }
                JSONObject project = ownerGone ? JSONUtil.parseObj(httpGet(
                        conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId(), conn.getDeviceToken())) : new JSONObject();
                role = new RemoteRole(mine, owner, System.currentTimeMillis() + REMOTE_ROLE_TTL_MS,
                        Integer.toHexString(String.join("\n", who).hashCode()),
                        project.getStr("ownerState"), project.getLong("ownerRevision"), project.getBool("canClaim", false),
                        project.getBool("firmMatter", false),
                        resp.getJSONObject("handoverInvitation") == null ? null : new java.util.LinkedHashMap<>(resp.getJSONObject("handoverInvitation")));
                remoteRoleCache.put(projectId, role);
            }
            if (role.myRole() != null) m.put("myRole", role.myRole());
            if (role.ownerName() != null) m.put("ownerName", role.ownerName());
            if (role.membersVersion() != null) m.put("membersVersion", role.membersVersion());
            role.describeOwner(m);
        } catch (Exception e) {
            log.warn("读取我在案件库里的角色失败（状态照常给）: project={}", projectId, e);
        }
    }

    /** Every message in the cause chain, so a refusal can be traced to the exact git/HTTP answer. */
    static String refusalReason(Throwable e) {
        StringBuilder out = new StringBuilder();
        for (Throwable t = e; t != null && out.length() < 2000; t = t.getCause()) {
            if (out.length() > 0) out.append(" <- ");
            out.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
        }
        return out.toString();
    }

    /** 案件库明确拒绝（不是连不上）：git 的 not permitted / 401 / 403。 */
    static boolean isAccessRefused(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = String.valueOf(t.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (msg.contains("not permitted") || msg.contains("not authorized") || msg.contains("403 forbidden")
                    || msg.contains("401 unauthorized")) return true;
        }
        return false;
    }

    /** 单参版本（userId 未知时的纯 ref 检查）。 */
    public Map<String, Object> checkCloud(long projectId) {
        return checkCloud(projectId, null);
    }

    // ==================== 成员桌面代理（spec 第六节） ====================

    /** 未关联云端时两个代理端点共用的守卫：引导律师先共享。 */
    private ProjectRemote requireRemoteBinding(long projectId) {
        return remoteRepository.findByProjectId(projectId)
                .orElseThrow(() -> VersionException.userFacing(LangText.of("请先把这份案卷放进团队案件库", "Please add this case file to the Team Case Library first")));
    }

    /**
     * 把 hutool 的 JSON 结构翻译成纯 Java 结构，供两个成员代理端点的返回值用。
     *
     * <p>hutool 把 JSON null 解析成 {@link cn.hutool.json.JSONNull} 单例，而 Jackson
     * 没有它的序列化器——原样当控制器返回值的话，只要上游某个字段是 null，整条响应
     * 就会 500（{@code No serializer found for class cn.hutool.json.JSONNull}）。
     * 而 {@code avatarUrl} 为 null 正是没绑官网/没传头像的默认状态，即绝大多数账号。
     */
    private static Object toPlain(Object v) {
        if (JSONUtil.isNull(v)) {
            return null;
        }
        if (v instanceof JSONObject o) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : o.keySet()) {
                m.put(k, toPlain(o.get(k)));
            }
            return m;
        }
        if (v instanceof JSONArray a) {
            List<Object> out = new ArrayList<>(a.size());
            for (Object item : a) {
                out.add(toPlain(item));
            }
            return out;
        }
        return v;
    }

    /** 透传服务端 {@code GET /api/projects/{rid}/members}——{id, userId, role, joinedAt, username, displayName, avatarUrl} 原样带回。 */
    public List<Map<String, Object>> proxyMembers(long projectId) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        JSONObject resp = JSONUtil.parseObj(httpGet(
                conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members",
                conn.getDeviceToken()));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "读取案件参与人失败：" + resp.getStr("message", "请重试"),
                    "Failed to load case members: " + resp.getStr("message", "please try again")));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        JSONArray data = resp.getJSONArray("data");
        cacheRemoteDisplayNames(projectId, data);
        if (data != null) {
            for (Object o : data) {
                @SuppressWarnings("unchecked")
                Map<String, Object> plain = (Map<String, Object>) toPlain(o);
                if (plain != null) {
                    out.add(plain);
                }
            }
        }
        return out;
    }

    /**
     * 透传服务端查人端点（dev-board#444）：回 {@code {found, displayName, avatarUrl,
     * maskedContact, alreadyMember, currentRole, message}}。
     *
     * <p>{@code found:false} 是**正常结果**（服务端 code 仍是 0），原样带回给界面显示，
     * 不在这里翻译成异常——那会让「这个号还没人用过」弹成一个像故障的提示。
     */
    public Map<String, Object> proxyMemberLookup(long projectId, String identifier) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        String url = conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId()
                + "/members/lookup?identifier="
                + java.net.URLEncoder.encode(identifier == null ? "" : identifier,
                        java.nio.charset.StandardCharsets.UTF_8);
        JSONObject resp = JSONUtil.parseObj(httpGet(url, conn.getDeviceToken()));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "没能找到这位同事：" + resp.getStr("message", "请重试"),
                    "Couldn't look up that colleague: " + resp.getStr("message", "please try again")));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) toPlain(resp.getJSONObject("data"));
        return data == null ? Map.of("found", false) : data;
    }

    /**
     * 透传案件库的协作事件（spec 2026-09-14 §2.3），外层补两个「我是谁」的字段：
     * {@code selfUserId} 是**案件库那一侧**的 userId（本机 userId 与事件表毫无关系），
     * {@code selfTokenId} 是本机这枚设备令牌——界面据此把事件行说成「你」「你（某台电脑）」
     * 还是同事的名字。本列上线前建的连接为空——{@link #ensureRemoteUserId} 在这里
     * 自动补一次（不必断开重连）；实在对不上才留 null，界面一律按「他人」渲染。
     */
    public Map<String, Object> proxyCollabEvents(long projectId, int limit, Long before) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        ensureRemoteUserId(conn, remote);
        String url = conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId()
                + "/collab-events?limit=" + limit + (before == null ? "" : "&before=" + before);
        JSONObject resp = JSONUtil.parseObj(httpGet(url, conn.getDeviceToken()));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "读取协作记录失败：" + resp.getStr("message", "请重试"),
                    "Failed to load collaboration records: " + resp.getStr("message", "please try again")));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) toPlain(resp.getJSONObject("data"));
        Object events = data == null ? null : data.get("events");
        Map<String, Object> out = new HashMap<>();
        out.put("events", events instanceof List<?> list ? list : List.of());
        out.put("selfUserId", conn.getRemoteUserId());
        out.put("selfTokenId", conn.getTokenId());
        return out;
    }

    /**
     * 存量连接的 {@code remoteUserId} 自动回填（spec 2026-09-14 §2.3 收尾）。
     *
     * <p>这一列是本设计才加的，本列之前建的连接全是空——而事件表记的是**案件库那一侧**的
     * userId，空了就没法把「我自己干的那几行」认出来，律师会在提交历史里看到自己被当成同事。
     * 让他去断开重连太荒唐（重连要重桥、重发设备令牌），所以这里自动补：
     * 两侧 members 现在都带 {@code accountId}（官网账户 id，spec §2.6），拿本机连着的
     * 那个账户去案件库参与人列表里对一下就知道我是谁。
     *
     * <p>只挂在**协作事件代理**这一条路上，不挂 {@code cloudStatus}/{@code checkCloud}：
     * 那两个 120 秒轮询一次，为一件一次性的补写每两分钟多打一趟成员请求不值当。
     * 回填成功后 {@code remoteUserId} 非空，这个方法此后直接返回。
     *
     * <p>整段吞异常：认不出「我是谁」只是让事件行一律按他人渲染（本列上线前的既有行为），
     * 不值得为它把整个「提交历史」标签页打不开。
     */
    private void ensureRemoteUserId(CloudConnection conn, ProjectRemote remote) {
        if (conn.getRemoteUserId() != null || accountService == null) return;
        try {
            String myAccountId = accountService.currentAccountIdOrNull();
            if (myAccountId == null || myAccountId.isBlank()) return;
            JSONObject resp = JSONUtil.parseObj(httpGet(
                    conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members",
                    conn.getDeviceToken()));
            if (resp.getInt("code", 1) != 0) return;
            JSONArray rows = resp.getJSONArray("data");
            cacheRemoteDisplayNames(remote.getProjectId(), rows);
            if (rows == null) return;
            for (Object o : rows) {
                if (!(o instanceof JSONObject row)) continue;
                if (!myAccountId.equals(row.getStr("accountId"))) continue;
                Long userId = row.getLong("userId", null);
                if (userId == null) continue;
                conn.setRemoteUserId(userId);
                connectionRepository.save(conn);
                log.info("已回填案件库侧的 userId: connection={} remoteUserId={}", conn.getId(), userId);
                return;
            }
            log.info("案件库参与人里没有与本机账户对得上的行，事件行仍按他人渲染: connection={}", conn.getId());
        } catch (Exception e) {
            log.warn("回填案件库侧 userId 失败（已吞）: connection={}", conn.getId(), e);
        }
    }

    /**
     * 上报「我取回了最新稿」。这件事只有客户端知道——服务端那一侧就是一次普通的
     * upload-pack，和日常轮询分不开。失败只记日志：少一行旁白而已，绝不能让一次
     * 已经落地的取回报错。
     */
    private void reportPulled(long projectId, CloudConnection conn) {
        try {
            ProjectRemote remote = remoteRepository.findByProjectId(projectId).orElse(null);
            if (remote == null || conn == null) return;
            Map<String, Object> body = new HashMap<>();
            body.put("kind", "PULLED");
            body.put("toSha", repoService.resolveRef(projectId, repoService.mainBranch()));
            withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpPost(conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId()
                    + "/collab-events", JSONUtil.toJsonStr(body), conn.getDeviceToken()));
        } catch (Exception e) {
            log.warn("上报取回记录失败（已吞）: project={}", projectId, e);
        }
    }

    /** 透传服务端加成员端点，role 缺省 PARTICIPANT（由调用方决定，这里只透传）。 */
    public void proxyMembers(long projectId, String username, String role) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        String body = JSONUtil.toJsonStr(Map.of("username", username, "role", role));
        JSONObject resp = JSONUtil.parseObj(withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpPost(
                conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members",
                body, conn.getDeviceToken())));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "没能把人加进来：" + resp.getStr("message", "请重试"),
                    "Couldn't add that member: " + resp.getStr("message", "please try again")));
        }
    }

    /**
     * C9：改案件库上一位参与人的角色。权限矩阵在案件库判；本机清掉角色缓存，下一次状态读到新角色。
     */
    public void proxyMemberRole(long projectId, long remoteUserId, String role) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        String body = JSONUtil.toJsonStr(Map.of("role", role == null ? "" : role));
        JSONObject resp = JSONUtil.parseObj(withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpPut(
                conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members/" + remoteUserId + "/role",
                body, conn.getDeviceToken())));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "没能修改角色：" + resp.getStr("message", "请重试"),
                    "Couldn't change the role: " + resp.getStr("message", "please try again")));
        }
        remoteRoleCache.remove(projectId);
        // C39: re-read at once. Left empty, the local status had no myRole until the next online check, and the
        // owner's role picker in 协作 → 案件参与人 disappeared until 「刷新状态」.
        describeMyRole(projectId, remote, conn, new HashMap<>());
    }

    /**
     * Take over a project without an owner (dev-board#2715). Whoever asks becomes the one whose permission the
     * library checks, so this computer adopts it at once; other members reconnect explicitly, as after any change of it.
     *
     * @return the project's state on the library, as a fresh check shows it
     */
    public Map<String, Object> proxyClaimOwnership(long projectId, Long expectedOwnerRevision, boolean confirmed, Long userId) {
        return askAboutOwner(projectId, "/claim-ownership", expectedOwnerRevision, confirmed, true, userId);
    }

    /** Answer the owner who asked this person to take the project over. Agreeing changes whose permission counts, as above. */
    public Map<String, Object> proxyHandoverAnswer(long projectId, long inviteId, boolean accept, Long expectedOwnerRevision, boolean confirmed, Long userId) {
        return askAboutOwner(projectId, "/handover-invitations/" + inviteId + (accept ? "/accept" : "/decline"), expectedOwnerRevision, confirmed, accept, userId);
    }

    private Map<String, Object> askAboutOwner(long projectId, String path, Long expectedOwnerRevision, boolean confirmed, boolean becomesOwner, Long userId) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        Map<String, Object> body = new HashMap<>();
        body.put("expectedOwnerRevision", expectedOwnerRevision);
        body.put("confirmed", confirmed);
        RawResponse answer = httpRaw("POST", conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + path,
                JSONUtil.toJsonStr(body).getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/json", conn.getDeviceToken());
        remoteRoleCache.remove(projectId);
        JSONObject resp;
        try {
            resp = JSONUtil.parseObj(new String(answer.body(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (RuntimeException notJson) {
            resp = new JSONObject();
        }
        if (answer.status() != 200 || resp.getInt("code", 1) != 0) {
            throw VersionException.ownership(resp.getStr("message", becomesOwner
                            ? LangText.of("没能接手这个项目，请重试", "Couldn't take over the project. Please try again.")
                            : LangText.of("没能送达你的答复，请重试", "Couldn't send your answer. Please try again.")),
                    resp.getStr("errorKind"));
        }
        if (becomesOwner) {
            ReentrantLock lock = sessionService.repoLock(projectId);
            lock.lock();
            try {
                repoService.bindCloudEpoch(projectId, conn.getServerUrl() + "/git/" + remote.getRemoteProjectId() + ".git",
                        conn.getUsername(), conn.getDeviceToken());
            } catch (RuntimeException e) {
                // The project is theirs already; the next sync asks them to reconnect
                log.warn("接手后写门禁未换过来: project={}, err={}", projectId, LogSafe.why(e));
            } finally {
                lock.unlock();
            }
        }
        Map<String, Object> status = lockedStatus(projectId, userId);
        describeMyRole(projectId, remote, conn, status);
        return status;
    }

    /**
     * 移出案件库上的一位参与人（dev-board#1050）：同事，或凭访问码进来的客户——案件库那一侧
     * 移出 CLIENT 时会连带作废他名下的访问码（{@code ProjectMemberService.removeMember}）。
     * {@code remoteUserId} 是**案件库那一侧**的 userId（参与人列表里的 userId），与本机
     * user.id 是两个 id 空间。权限规则（不能移自己、参与者只能移只读与客户）都在案件库判。
     */
    /**
     * @return 案件库是否回报「这是通用码客户，通用码已一并作废」（dev-board#2967）；老案件库不回这个字段，按 false。
     */
    public boolean proxyRemoveMember(long projectId, long remoteUserId) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        JSONObject resp = JSONUtil.parseObj(withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpDelete(
                conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/members/" + remoteUserId,
                conn.getDeviceToken())));
        if (resp.getInt("code", 1) != 0) {
            throw VersionException.userFacing(LangText.of(
                    "没能移出：" + resp.getStr("message", "请重试"),
                    "Couldn't remove: " + resp.getStr("message", "please try again")));
        }
        JSONObject data = resp.getJSONObject("data");
        return data != null && data.getBool("sharedCodeRevoked", false);
    }

    /**
     * 经案件库签发客户访问码（dev-board#1050）。本机 local-mode 的案卷放进案件库之后，客户
     * 登录的是案件库托管的客户门户（{@code {server}/client/}），码与客户用户必须落在案件库上——
     * 本机 H2 里签的码客户那边根本不存在。
     *
     * @return {@code {accessCode, expiresAt, clientUserId, clientUrl}}；clientUserId 是案件库
     *         那一侧的客户用户 id，撤销时交给 {@link #proxyRemoveMember}。
     */
    public Map<String, Object> proxyInviteClient(long projectId, String clientName) {
        return proxyInviteClient(projectId, clientName, false);
    }

    public Map<String, Object> proxyInviteClient(long projectId, String clientName, boolean shareHistory) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        Map<String, Object> reqBody = new HashMap<>();
        if (clientName != null && !clientName.isBlank()) reqBody.put("clientName", clientName.trim());
        reqBody.put("shareHistory", shareHistory);
        JSONObject resp = JSONUtil.parseObj(withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpPost(
                conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/invite/client",
                JSONUtil.toJsonStr(reqBody), conn.getDeviceToken())));
        JSONObject data = resp.getJSONObject("data");
        if (resp.getInt("code", 1) != 0 || data == null || data.getStr("accessCode") == null) {
            throw VersionException.userFacing(LangText.of(
                    "没能生成访问码：" + resp.getStr("message", "请重试"),
                    "Couldn't generate an access code: " + resp.getStr("message", "please try again")));
        }
        Map<String, Object> out = new HashMap<>();
        out.put("accessCode", data.getStr("accessCode"));
        out.put("expiresAt", JSONUtil.isNull(data.get("expiresAt")) ? null : data.getStr("expiresAt"));
        out.put("clientUserId", data.getLong("clientUserId", null));
        // 老案件库不认 shareHistory、不回显：回 null，桌面端据此提示「按只看入群之后处理」
        out.put("shareHistory", data.containsKey("shareHistory") ? data.getBool("shareHistory", false) : null);
        out.put("clientUrl", clientPortalUrl(conn.getServerUrl()));
        return out;
    }

    /** 案件库托管的客户门户地址（nginx {@code location ^~ /client/}）。 */
    static String clientPortalUrl(String serverUrl) {
        String base = serverUrl == null ? "" : serverUrl.replaceAll("/+$", "");
        return base + "/client/";
    }

    /** 这份案卷是否放进过案件库（DD 代理的路由判据）。 */
    public boolean hasRemoteBinding(long projectId) {
        return remoteRepository.findByProjectId(projectId).isPresent();
    }

    /** 这份案卷现在放在哪一台案件库：只有地址，不带账号、密钥；没放进案件库或地址认不出时为 null。 */
    public String libraryAddress(long projectId) {
        return remoteRepository.findByProjectId(projectId).flatMap(r -> connectionRepository.findById(r.getConnectionId()))
                .map(c -> plainAddress(c.getServerUrl())).orElse(null);
    }

    /** 同一台案件库的几种写法（大小写、默认端口、末尾斜杠）归成一种，并去掉地址里的账号、密钥和参数。 */
    static String plainAddress(String serverUrl) {
        if (serverUrl == null) return null;
        try {
            java.net.URL url = new java.net.URI(serverUrl.trim()).toURL();
            if (url.getHost().isEmpty()) return null;
            if (!url.getProtocol().equalsIgnoreCase("http") && !url.getProtocol().equalsIgnoreCase("https")) return null;   // 与 serverIdentifier 同一口径
            String port = url.getPort() < 0 || url.getPort() == url.getDefaultPort() ? "" : ":" + url.getPort();
            String path = url.getPath();
            while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            return url.getProtocol().toLowerCase(java.util.Locale.ROOT) + "://" + url.getHost().toLowerCase(java.util.Locale.ROOT) + port + path;
        } catch (java.net.URISyntaxException | java.net.MalformedURLException | IllegalArgumentException e) { return null; }
    }

    /** 原样转发的响应：状态码、类型、Content-Disposition 与字节都不动。 */
    public record RawResponse(int status, String contentType, String contentDisposition, byte[] body) {}

    private static final java.util.regex.Pattern DD_PROJECT_PATH =
            java.util.regex.Pattern.compile("^/projects/(\\d+)(/.*)?$");

    /**
     * 尽调清单（DdRequest/DdItem）以案件库为准（dev-board#1050）：清单只是库表行、不进 git，
     * 放进案件库的案卷若继续写本机库，客户在门户里永远看不到律师建的清单。本机
     * {@code /api/dd/*} 在这种案卷上整体转发到 {@code {server}/api/dd/*}（见 DdCloudProxyFilter），
     * 这里只做路径改写与原样转发——请求体按原字节转（multipart 的 boundary 一并保留），
     * 响应也原样带回。
     *
     * <p>{@code pathSuffix} 是 {@code /api/dd} 之后的部分。唯一带本机 id 的形态是
     * {@code /projects/{localId}}，改写成案件库的 remoteProjectId；清单/清单项 id 本来就是
     * 案件库那一侧的（列表就是从案件库拿的）。
     */
    public RawResponse proxyDd(long projectId, String method, String pathSuffix, String query,
                               byte[] body, String contentType) {
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        String path = pathSuffix == null ? "" : pathSuffix;
        java.util.regex.Matcher m = DD_PROJECT_PATH.matcher(path);
        if (m.matches()) {
            if (Long.parseLong(m.group(1)) != projectId) {
                throw new IllegalArgumentException("projectId 与路径不一致");
            }
            path = "/projects/" + remote.getRemoteProjectId() + (m.group(2) == null ? "" : m.group(2));
        }
        if (!m.matches()) {
            // Bind resource ids to this project even when the device token can access other cases.
            String remaining = query == null ? "" : java.util.Arrays.stream(query.split("&"))
                    .filter(part -> !part.isBlank() && !"projectId".equals(java.net.URLDecoder.decode(
                            part.split("=", 2)[0], java.nio.charset.StandardCharsets.UTF_8)))
                    .collect(java.util.stream.Collectors.joining("&"));
            query = "projectId=" + remote.getRemoteProjectId() + (remaining.isBlank() ? "" : "&" + remaining);
        }
        String url = conn.getServerUrl() + "/api/dd" + path
                + (query == null || query.isBlank() ? "" : "?" + query);
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
            return httpRaw(method,url,body,contentType,conn.getDeviceToken());
        return withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpRaw(method,url,body,contentType,conn.getDeviceToken()));
    }

    private static final java.util.regex.Pattern CLIENT_AGENT_SUFFIX =
            java.util.regex.Pattern.compile("^(|/status|/limit|/escalations|/escalations/[1-9][0-9]{0,18}/(resolve|read)|/notices/(default|balance|spend-[1-9][0-9]{0,17})/read)$");

    /**
     * 客户问答助手（dev-board#1896）：律师在桌面端搭建、发布到案件库，客户在门户里用。本机只做转发：
     * {@code {server}/api/projects/{remoteProjectId}/client-agent{suffix}}，suffix 只认固定的几种形态。
     * 非 200 原样带回（403/400 是给律师看的业务原因）。
     */
    public RawResponse proxyClientAgent(long projectId, String method, String suffix, byte[] body) {
        String path = suffix == null ? "" : suffix;
        if (!CLIENT_AGENT_SUFFIX.matcher(path).matches()) throw new IllegalArgumentException("client agent path");
        ProjectRemote remote = requireRemoteBinding(projectId);
        CloudConnection conn = connectionOf(remote);
        String url = conn.getServerUrl() + "/api/projects/" + remote.getRemoteProjectId() + "/client-agent" + path;
        String type = body == null ? null : "application/json";
        if ("GET".equalsIgnoreCase(method)) return httpRaw(method, url, null, null, conn.getDeviceToken());
        return withCloudEpoch(boundCloudEpoch(projectId,conn,remote),()->httpRaw(method,url,body,type,conn.getDeviceToken()));
    }

    /** 这个案件库连接上、本人能处理的所有客户问答待办（消息中心用，dev-board#1896）。 */
    public RawResponse clientAgentEscalationsMine(CloudConnection conn) {
        return httpRaw("GET", conn.getServerUrl() + "/api/client-agent/escalations/mine", null, null, conn.getDeviceToken());
    }

    /** 客户问答助手的费用提醒（dev-board#3010）；旧案件库没有这个接口，回 404。 */
    public RawResponse clientAgentNoticesMine(CloudConnection conn) {
        return httpRaw("GET", conn.getServerUrl() + "/api/client-agent/notices/mine", null, null, conn.getDeviceToken());
    }

    /** 结束工作 → 后台自动上传（spec 决策 3）。绝不能让上传异常反向影响已经结束的工作段。 */
    @EventListener
    @Async("taskExecutor")
    public void onMainlineMerged(WorkSessionService.MainlineMergedEvent event) {
        try {
            com.checkba.service.AppLanguageScope.run(event.language(), () -> uploadToCloud(event.projectId(), true));
        } catch (Exception e) {
            log.warn("自动上传异常（已吞）: project={}", event.projectId(), e);
        }
    }

    // ==================== 从云端更新（Task 9） ====================
    //
    // 方向钉死：这里的合并永远是「origin/master 并入本地 master」——ours=本地=我这边的，
    // theirs=云端=云端的。Resolution.MAIN=用我这边的、DRAFT=用云端的、BOTH=两份都留
    // （副本来自云端侧，applyResolution 的 draftName 传 cloudSideLabel()）。与 Task 7
    // 结束工作撞车的方向相反（那边 MAIN=同事的）——前端标签按语境映射，不在本类处理。
    //
    // 语义护栏：快进路径清单用 applyToDatabase 全量同步（目标状态即真相，与 revertTo/
    // 切线同口径）；真合并路径用 unionApply + capture 同一提交（两条已分叉线的合并，
    // 与 adoptDraft 同口径，地雷 #21 的「干净路径与冲突路径必须以同一种方式提交」照抄）。

    /**
     * 从云端更新：dock 当前线 → fetch → 能快进就快进，不能快进就真合并。
     * 前置守卫都是 userFacing——律师看得懂「先收尾工作」「先回到主线」，看不懂 Git 状态。
     */
    public UpdateResult updateFromCloud(long projectId, Long userId, String userName) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            var remoteOpt = remoteRepository.findByProjectId(projectId);
            if (remoteOpt.isEmpty()) return new UpdateResult(UpdateStatus.NOT_LINKED, List.of(), null);
            requireCleanForCloudOps(projectId);
            return integrateFromCloud(projectId, connectionOf(remoteOpt.get()), userId, userName);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 更新/上传共用的整合内核：dock → fetch → 快进或真合并。调用方负责前置守卫与取锁
     * （repoLock 可重入，uploadToCloud 的自动整合分支在已持锁状态下直接调用这里）。
     *
     * userId 可能为 null（uploadToCloud 的自动整合没有真实用户上下文，见其类注释）——
     * dockCurrentLine 在守卫已确保「无活跃工作/不在稿上」时不会真的用到它（见其实现的
     * 两条分支），真合并提交的作者邮箱走 {@link #authorEmail}，null 时退化为账号名。
     */
    private UpdateResult integrateFromCloud(long projectId, CloudConnection conn,
                                            Long userId, String userName) {
        sessionService.dockCurrentLine(projectId, userId, userName);
        String remoteSha;
        try {
            remoteSha = repoService.fetchFromOrigin(projectId, conn.getUsername(), conn.getDeviceToken());
            ProjectRemote binding = remoteRepository.findByProjectId(projectId).orElseThrow();
            downloadObjects(projectId, conn, binding.getRemoteProjectId(), ORIGIN_MASTER);
        } catch (VersionException e) {
            com.checkba.service.ServerMaintenance.check(conn.getServerUrl());
            return new UpdateResult(UpdateStatus.OFFLINE, List.of(), null);
        }
        if (remoteSha == null
                || repoService.isAncestor(projectId, remoteSha, repoService.mainBranch())) {
            return new UpdateResult(UpdateStatus.UP_TO_DATE, List.of(), null);
        }
        String tipBefore = repoService.resolveRef(projectId, repoService.mainBranch());
        if (repoService.isAncestor(projectId, repoService.mainBranch(), ORIGIN_MASTER)) {
            // 快进：目标状态即真相 → applyToDatabase 全量同步（切线/退回同口径）
            receive(projectId, "HEAD", List.of(ORIGIN_MASTER), () -> {
                repoService.fastForwardMainline(projectId, ORIGIN_MASTER);
                var manifest = manifestService.readAtRef(projectId, "HEAD");
                if (manifest != null) manifestService.applyToDatabase(projectId, manifest);
                manifestService.indexTrackedFilesMissingFromTree(projectId, "HEAD"); // C33
                return null;
            });
            reportPulled(projectId, conn);
            return new UpdateResult(UpdateStatus.UPDATED, affectedSince(projectId, tipBefore), null, true,
                    keepBothNotes(projectId, tipBefore));
        }
        // 真合并：两条已分叉的线
        MergeOutcome outcome = receive(projectId, "HEAD", List.of(ORIGIN_MASTER), () -> repoService.mergeNoCommit(projectId, ORIGIN_MASTER,
                cloudMergeTitle(), userName, authorEmail(projectId, userId, userName)));
        if (outcome.mergeSha() != null) {
            // ALREADY_UP_TO_DATE：上面两次 isAncestor 判断之间仓库状态变化的边界情况，
            // 没有待提交的合并（mergeNoCommit 的契约，见其 Javadoc）。
            return new UpdateResult(UpdateStatus.UP_TO_DATE, List.of(), null);
        }
        if (!outcome.success()) {
            List<String> conflicts = WorkSessionService.userVisibleConflicts(outcome.conflictingPaths());
            if (conflicts.isEmpty()) {
                // 只有内部的文件树清单冲突（两边都改了 .awd/tree.json 的文本，真实文件
                // 互不相干）。律师不认识这个文件、也无从选择，清单并集本来就要按并集
                // 规则重写它——自己裁决掉，别弹窗打扰他（同 WorkSessionService.adoptDraft
                // 的同款自愈，理由见地雷 #21）。
                // 自裁的清单冲突不是律师做的选择，不记裁决尾注。
                return completeCloudMerge(projectId, tipBefore, remoteSha, conn, userId, userName, Map.of());
            }
            return new UpdateResult(UpdateStatus.CONFLICT, List.of(), cloudConflictPayload(projectId, userId));
        }
        return completeCloudMerge(projectId, tipBefore, remoteSha, conn, userId, userName, Map.of());
    }

    /** 冲突裁决：逐文件三选一，choices 必须覆盖全部待选文件，随后与干净路径走同一条收尾。 */
    public UpdateResult resolveCloudMerge(long projectId,
                                          Map<String, WorkSessionService.Resolution> resolutions,
                                          Long userId, String userName) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            if (!repoService.repositoryMerging(projectId)) {
                throw VersionException.userFacing(LangText.of("现在没有等你做选择的文件", "There are no files waiting on your choice right now"));
            }
            String cloudTip = repoService.mergeHeadRef(projectId);
            requireCloudMergeWindow(projectId, cloudTip);
            List<String> rawConflicts = repoService.conflictingPaths(projectId);
            if (rawConflicts.isEmpty()) {
                throw new VersionException("冲突记录已丢失，无法安全完成更新: project=" + projectId);
            }
            String mainTip = repoService.resolveRef(projectId, "HEAD");
            List<String> conflicts = WorkSessionService.userVisibleConflicts(rawConflicts);
            Map<String, WorkSessionService.Resolution> choices =
                    resolutions == null ? Map.of() : resolutions;
            for (String path : conflicts) {
                if (choices.get(path) == null) throw VersionException.userFacing(LangText.of("还有文件没选留哪一份", "There are still files where you haven't picked which version to keep"));
            }
            requireMergedHasPendingRecord(projectId, choices, conflicts);
            // C40: the 「两份都留」 copy is named for whose text it holds, and the version title says so
            String side = cloudSideName(projectId, cloudTip);
            String me = userName == null || userName.isBlank() ? LangText.of("取回的人", "the lawyer who pulled") : userName;
            List<String> kept = new ArrayList<>();
            receive(projectId, "HEAD", List.of(mainTip, cloudTip), () -> {
                for (String path : conflicts) {
                    String copy = sessionService.applyResolution(projectId, path, choices.get(path),
                            mainTip, cloudTip, side);
                    if (copy != null) kept.add(keptBothSentence(path, copy, me, side));
                }
                return null;
            });
            String title = kept.isEmpty() ? cloudMergeTitle()
                    : LangText.of("取回最新稿 · 两份都留：", "Pull Latest · Kept both: ") + String.join(LangText.of("；", "; "), kept);
            var remote = remoteRepository.findByProjectId(projectId).orElseThrow();
            return completeCloudMerge(projectId, mainTip, cloudTip,
                    connectionOf(remote), userId, userName,
                    WorkSessionService.resolutionNames(choices, conflicts), title);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 无损中止一次云端更新的合并窗口：两边都不动，等律师改天再更新。
     * 守卫同 {@link #resolveCloudMerge}：不能无条件 abortMerge——误调会把进行中的
     * 别的合并窗口（例如稿采纳/结束工作冲突）静默销毁，还告诉律师「分毫未动」。
     */
    public String abortCloudMerge(long projectId) {
        ReentrantLock lock = sessionService.repoLock(projectId);
        lock.lock();
        try {
            if (!repoService.repositoryMerging(projectId)) {
                throw VersionException.userFacing(LangText.of("现在没有等你做选择的文件", "There are no files waiting on your choice right now"));
            }
            requireCloudMergeWindow(projectId, repoService.mergeHeadRef(projectId));
            receive(projectId, "HEAD", List.of(), () -> {
                repoService.abortMerge(projectId);
                return null;
            });
            // 待决记录与合并窗口同寿（同 WorkSessionService.abortAdopt）
            if (pendingMergeStore != null) pendingMergeStore.clear(projectId);
            return LangText.of("这次没有取回，你的内容分毫未动", "Nothing was pulled — your content is untouched");
        } finally {
            lock.unlock();
        }
    }

    /**
     * 干净合并或裁决后的云端合并统一收尾：清单并集（并集语义同采纳，地雷 #21——干净路径
     * 与冲突裁决路径必须以同一种方式提交，清单与内容进同一个双亲提交；带三方基线，见
     * {@link ProjectTreeManifestService#unionApply(long, TreeManifest, TreeManifest)}——
     * 基线是合并前本地 tip 与云端 tip 的合并基线，只有云端那一侧相对基线真的做过复活
     * 动作才会复活本方亲手软删的文件）→ 提交 → 自动重推。
     * 重推失败（网络问题）不回滚——合并已经落地，只是回传没成，转入待上传，绝不丢改动；
     * 落没落地随 {@link UpdateResult#landedOnCloud()} 回给调用方（上传路径据此不报成功交稿）。
     */
    private UpdateResult completeCloudMerge(long projectId, String tipBefore, String cloudTip,
                                            CloudConnection conn, Long userId, String userName,
                                            Map<String, String> resolutions) {
        return completeCloudMerge(projectId, tipBefore, cloudTip, conn, userId, userName, resolutions, cloudMergeTitle());
    }

    private UpdateResult completeCloudMerge(long projectId, String tipBefore, String cloudTip,
                                            CloudConnection conn, Long userId, String userName,
                                            Map<String, String> resolutions, String title) {
        var cloudManifest = manifestService.readAtRef(projectId, cloudTip);
        String baseSha = repoService.mergeBase(projectId, tipBefore, cloudTip);
        TreeManifest base = baseSha == null ? null : manifestService.readAtRef(projectId, baseSha);
        receive(projectId, "HEAD", List.of(cloudTip), () -> {
            if (cloudManifest != null) manifestService.unionApply(projectId, cloudManifest, base);
            // C33：云端那一侧漏登的文件补成行，这一笔合并提交的清单也就带上了它们
            manifestService.indexTrackedFilesMissingFromTree(projectId, cloudTip);
            manifestService.writeToWorkTree(projectId, manifestService.capture(projectId));
            repoService.commitMergeResolution(projectId, title, resolutions,
                    pendingMergeStore == null ? List.of() : pendingMergeStore.all(projectId),
                    ProjectRepoService.MERGE_CONTEXT_CLOUD,
                    userName, authorEmail(projectId, userId, userName));
            return null;
        });
        // 提交成功之后才清：提交失败时记录还在，律师重试一次照样能收尾。
        if (pendingMergeStore != null) pendingMergeStore.clear(projectId);
        boolean landed = false;
        try {
            ProjectRemote binding = remoteRepository.findByProjectId(projectId).orElseThrow();
            uploadObjects(projectId, conn, binding.getRemoteProjectId());
            // 重推被拒是返回值不是异常（裁决窗口期间远端又被同事推进了一版）：不接住的话
            // 会绿灯假同步——pendingUpload=false + lastSyncSha=本地 sha，界面显示「已与云端
            // 同步」而云端根本没有这份裁决结果（v2 终审 I1）。
            ProjectRepoService.PushOutcome out = repoService.pushMainlineToOrigin(
                    projectId, conn.getUsername(), conn.getDeviceToken());
            landed = out.pushed();
            remoteRepository.findByProjectId(projectId).ifPresent(remote -> {
                if (out.pushed()) {
                    remote.setPendingUpload(false);
                    remote.setLastSyncSha(repoService.resolveRef(projectId, repoService.mainBranch()));
                } else {
                    log.warn("云端更新合并已落地，重推被拒，转入待上传: project={}, {}",
                            projectId, out.message());
                    remote.setPendingUpload(true);
                }
                remoteRepository.save(remote);
            });
        } catch (Exception e) {
            log.warn("云端更新合并已落地，重推失败，转入待上传: project={}", projectId, e);
            remoteRepository.findByProjectId(projectId).ifPresent(remote -> {
                remote.setPendingUpload(true);
                remoteRepository.save(remote);
            });
        }
        reportPulled(projectId, conn);
        return new UpdateResult(UpdateStatus.UPDATED, affectedSince(projectId, tipBefore), null, landed,
                keepBothNotes(projectId, tipBefore));
    }

    /** 受影响文件 id：口径同 revertTo，动作前后的 HEAD 差异反向传给 diffNameStatus。 */
    private List<Long> affectedSince(long projectId, String tipBefore) {
        try {
            var changes = repoService.diffNameStatus(projectId, "HEAD", tipBefore);
            return sessionService.resolveAffectedFileIds(projectId, changes);
        } catch (Exception e) {
            log.warn("云端更新计算受影响文件失败: project={}", projectId, e);
            return List.of();
        }
    }

    /**
     * 云端合并窗口判定（v2 终审 I3）：窗口语境以**开窗时刻**的 MERGE_HEAD 为准——窗口期间
     * 远端被同事推进、origin/master 前移，不该把开着的窗口孤儿化，所以判定从「MERGE_HEAD
     * 等于 origin/master」放宽为「相等或是 origin/master 的祖先」。判定顺序与 /status 的
     * 三语境链一致：先排除结束工作撞车（活动段 tip 精确相等优先），再做云端侧的祖先判定；
     * 稿采纳窗口的 MERGE_HEAD（稿 tip 带着从未推送的提交）天然不在 origin 历史里，落不进
     * 祖先判定。守卫失败即「正在处理的是另一件事」——不能无条件放行，误放会把别的语境的
     * 合并窗口当云端更新收尾/销毁。
     */
    private void requireCloudMergeWindow(long projectId, String mergeHead) {
        if (mergeHead == null) {
            throw VersionException.userFacing(LangText.of("正在处理的是另一件事，请先把它处理完", "Something else is already in progress — please finish that first"));
        }
        var active = sessionService.activeSession(projectId);
        if (active.isPresent() && mergeHead.equals(
                repoService.resolveRef(projectId, active.get().getBranchName()))) {
            throw VersionException.userFacing(LangText.of("正在处理的是另一件事，请先把它处理完", "Something else is already in progress — please finish that first"));
        }
        String originSha = repoService.originMasterSha(projectId);
        boolean cloudWindow = mergeHead.equals(originSha)
                || (originSha != null && repoService.isAncestor(projectId, mergeHead, ORIGIN_MASTER));
        if (!cloudWindow) {
            throw VersionException.userFacing(LangText.of("正在处理的是另一件事，请先把它处理完", "Something else is already in progress — please finish that first"));
        }
    }

    /** updateFromCloud 的前置守卫：没有进行中的合并/工作/稿，理由同采纳前置（避免几件事缠在一起）。 */
    private void requireCleanForCloudOps(long projectId) {
        if (repoService.repositoryMerging(projectId)) {
            throw VersionException.userFacing(LangText.of("请先把等你做选择的文件处理完", "Please finish choosing your files first"));
        }
        // C27：一段只动了清单、没有任何律师改动的工作（软件自己留下的）不挡取回
        if (sessionService.activeSession(projectId).isPresent() && !sessionService.discardIfManifestOnly(projectId, null)) {
            throw VersionException.userFacing(LangText.of("请先结束或丢弃手头这段工作，再取回最新稿", "Please finish or discard your current work session before pulling the latest draft"));
        }
        if (sessionService.onDraftBranch(projectId)) {
            throw VersionException.userFacing(LangText.of("请先回到主稿工作，再取回最新稿", "Please return to the main copy before pulling the latest draft"));
        }
    }

    /** 冲突窗口 payload，形状同 VersionController.cloudConflictStatus——两处独立反查，不共享代码是故意的（一个在写入时机知道，一个在 /status 轮询时反查）。 */
    private Map<String, Object> cloudConflictPayload(long projectId, Long userId) {
        Map<String, Object> m = new HashMap<>();
        m.put("conflictingPaths", WorkSessionService.userVisibleConflicts(
                repoService.conflictingPaths(projectId)));
        m.put("mainlineTip", repoService.resolveRef(projectId, "HEAD"));
        m.put("cloudTip", repoService.mergeHeadRef(projectId));
        // 三方合并那三个字段（spec 2026-09-14 §4.3）由分析服务统一拼——**不许在这里
        // 复制一份**：/status 的 cloudConflictStatus 与这里给的是同一个冲突窗口，
        // 两份独立实现走散之后前端会按同一套代码渲染出两种形状。
        m.putAll(mergeExtras(projectId, userId));
        return m;
    }

    /**
     * {@code MERGED} 的护栏，口径与 {@code WorkSessionService.requireMergedHasPendingRecord}
     * 逐字相同（那边是采纳/结束工作两个语境，这里是云端取回）：没有待决记录就说明
     * 工作区里躺着的还是带冲突标记的半成品，认下去等于把它提交进主线并推给同事。
     */
    private void requireMergedHasPendingRecord(long projectId,
                                               Map<String, WorkSessionService.Resolution> choices,
                                               List<String> conflicts) {
        for (String path : conflicts) {
            if (choices.get(path) != WorkSessionService.Resolution.MERGED) continue;
            if (pendingMergeStore == null || pendingMergeStore.get(projectId, path).isEmpty()) {
                throw VersionException.userFacing(LangText.of(
                        "这份文件还没有合并好的结果，请重新处理一遍",
                        "This file has no merged result yet — please work through it again"));
            }
        }
    }

    /**
     * 冲突窗口里那三个三方合并字段。分析服务缺席（手工 new 出本服务的单测）时回空表——
     * 冲突窗口退回 v2 的老形状，前端的 {@code documentMerges} 为空即全部整份三选一。
     */
    private Map<String, Object> mergeExtras(long projectId, Long userId) {
        if (mergeAnalysisService == null) return Map.of();
        try {
            return mergeAnalysisService.conflictExtras(projectId, userId,
                    remoteDisplayNames(projectId, false));
        } catch (Exception e) {
            log.warn("拼装三方合并字段失败，这次冲突窗口按整份三选一给: project={}", projectId, e);
            return Map.of();
        }
    }

    private CloudConnection connectionOf(ProjectRemote remote) {
        return connectionRepository.findById(remote.getConnectionId())
                .orElseThrow(() -> new VersionException("云端连接不存在: " + remote.getConnectionId()));
    }

    /**
     * 合并提交的作者邮箱，规则集中在 {@link VersionAuthorResolver}（spec 2026-09-14 §2.1）。
     * userId 为 null（uploadToCloud 的自动整合无用户上下文）时由 resolver 退化为账号名——
     * 不过这条路径上项目必然已经绑定案件库，拿到的是账户级的 collab 邮箱。
     */
    private String authorEmail(long projectId, Long userId, String userName) {
        return authorResolver != null
                ? authorResolver.email(projectId, userId, userName)
                : VersionAuthorResolver.localEmail(userName);
    }

    private Map<String,String> boundCloudEpoch(long projectId,CloudConnection conn,ProjectRemote remote) {
        if(!officialCloudOrigin(conn.getServerUrl()))return Map.of();
        return repoService.cloudWriteHeaders(projectId,conn.getServerUrl()+"/git/"+remote.getRemoteProjectId()+".git",conn.getUsername(),conn.getDeviceToken());
    }

    private <T> T explicitCloudOperation(CloudConnection conn,java.util.function.Supplier<T> action) {
        return withCloudEpoch(accountCloudEpoch(conn.getServerUrl(),conn.getDeviceToken()),action);
    }

    <T> T withCloudEpoch(Map<String,String> epoch,java.util.function.Supplier<T> action) {
        Map<String,String> prior=CloudGitEpochClient.explicitEpoch.get();
        CloudGitEpochClient.explicitEpoch.set(epoch);
        try{return action.get();}
        finally{if(prior==null)CloudGitEpochClient.explicitEpoch.remove();else CloudGitEpochClient.explicitEpoch.set(prior);}
    }

    private boolean officialCloudOrigin(String server) {
        java.net.URI origin=java.net.URI.create(server);
        return "https".equalsIgnoreCase(origin.getScheme()) && origin.getUserInfo()==null
                && (origin.getPort()==-1 || origin.getPort()==443) && origin.getHost()!=null
                && com.checkba.brand.BrandConfig.get().caseLibraryHosts().contains(origin.getHost().toLowerCase(java.util.Locale.ROOT));
    }

    /** Explicit connection starts one permission snapshot; only a real 404 enables old servers. */
    protected Map<String,String> accountCloudEpoch(String server,String token) {
        if(!officialCloudOrigin(server))return Map.of();
        java.net.URI origin=java.net.URI.create(server);
        String endpoint="https://"+origin.getHost()+"/api/mobile/billing/cloud-state";
        try(HttpResponse response=HttpRequest.get(endpoint).header("X-Session-Id",token)
                .setFollowRedirects(false).setConnectionTimeout(5000).setReadTimeout(15000).execute()) {
            if(response.getStatus()==404)return Map.of();
            return epochFromCloudState(response.getStatus(),response.body());
        } catch(java.io.IOException e) {
            throw VersionException.userFacing(com.checkba.service.mobile.CloudBillingText.get("stateUnavailable"));
        }
    }

    /**
     * 只有会话失效（HTTP 401/403 或业务码 4010）才算「要重新连接」。案件库出错时回 HTTP 200 +
     * {code,message}（GlobalExceptionHandler），以前一律报「重新连接」，律师重连多少次都没用；
     * 现在原样带出服务端的话，读不出时退回「云端计费状态暂不可用」。
     */
    static Map<String,String> epochFromCloudState(int status,String body) throws java.io.IOException {
        String reconnect=com.checkba.service.mobile.CloudBillingText.get("cloudReconnectRequired");
        if(status==401||status==403)throw VersionException.cloudReconnectRequired(reconnect);
        String unavailable=com.checkba.service.mobile.CloudBillingText.get("stateUnavailable");
        if(status!=200)throw VersionException.userFacing(unavailable);
        com.fasterxml.jackson.databind.JsonNode state=new com.fasterxml.jackson.databind.ObjectMapper().readTree(body==null?"":body);
        if(state==null)throw VersionException.userFacing(unavailable);
        var code=state.path("code");
        if(code.isIntegralNumber() && code.intValue()!=0) {
            if(code.intValue()==com.checkba.config.GlobalExceptionHandler.CODE_UNAUTHENTICATED)throw VersionException.cloudReconnectRequired(reconnect);
            String message=state.path("message").asText("").strip();
            throw VersionException.userFacing(message.isEmpty()?unavailable:message);
        }
        var epoch=state.path("cloudAccess").path("epoch");
        if(!epoch.isIntegralNumber() || !epoch.canConvertToLong() || epoch.longValue()<0)
            throw VersionException.userFacing(unavailable);
        return Map.of("X-Cloud-Epoch",epoch.asText());
    }

    /** 无需认证头的调用，委托三参版本。 */
    protected String httpPost(String url, String jsonBody) {
        return httpPost(url, jsonBody, null);
    }

    /** 单测覆写此 seam 打桩（PluginMarketService.httpGet 同款约定）。sessionToken 非空时带 X-Session-Id 头。 */
    protected String httpPost(String url, String jsonBody, String sessionToken) {
        HttpRequest req = HttpRequest.post(url)
                .header("Content-Type", "application/json")
                .body(jsonBody)
                .setConnectionTimeout(5000)
                .setReadTimeout(15000);
        if (sessionToken != null) {
            req.header("X-Session-Id", sessionToken);
        }
        Map<String,String> frozen=CloudGitEpochClient.explicitEpoch.get();
        if(frozen!=null)frozen.forEach(req::header);
        try (HttpResponse resp = req.execute()) {
            if (resp.getStatus() != 200) {
                throw new IllegalStateException("云端请求失败 (HTTP " + resp.getStatus() + ")");
            }
            return resp.body();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("云端不可达: " + e.getMessage(), e);
        }
    }

    /** 单测覆写此 seam 打桩，形状同 httpPost 的三参版本。sessionToken 非空时带 X-Session-Id 头。 */
    protected String httpGet(String url, String sessionToken) {
        HttpRequest req = HttpRequest.get(url)
                .setConnectionTimeout(5000)
                .setReadTimeout(15000);
        if (sessionToken != null) {
            req.header("X-Session-Id", sessionToken);
        }
        try (HttpResponse resp = req.execute()) {
            if (resp.getStatus() != 200) {
                throw new IllegalStateException("云端请求失败 (HTTP " + resp.getStatus() + ")");
            }
            return resp.body();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("云端不可达: " + e.getMessage(), e);
        }
    }

    /**
     * 原样转发的 seam（DD 代理用）：任意方法、原字节请求体、原 Content-Type；非 200 也不抛——
     * 案件库回的 403（客户越权）要原样带回给调用方，而不是翻译成「云端请求失败」。
     * 只有连不上才抛 IllegalStateException。
     */
    protected RawResponse httpRaw(String method, String url, byte[] body, String contentType, String sessionToken) {
        HttpRequest req = HttpRequest.of(url)
                .method(cn.hutool.http.Method.valueOf(method.toUpperCase(java.util.Locale.ROOT)))
                .setConnectionTimeout(5000)
                .setReadTimeout(120000);
        if (sessionToken != null) {
            req.header("X-Session-Id", sessionToken);
        }
        if (body != null && body.length > 0) {
            if (contentType != null) req.header("Content-Type", contentType);
            req.body(body);
        }
        Map<String,String> frozen=CloudGitEpochClient.explicitEpoch.get();
        if(frozen!=null)frozen.forEach(req::header);
        try (HttpResponse resp = req.execute()) {
            return new RawResponse(resp.getStatus(), resp.header("Content-Type"),
                    resp.header("Content-Disposition"), resp.bodyBytes());
        } catch (Exception e) {
            throw new IllegalStateException("云端不可达: " + e.getMessage(), e);
        }
    }

    /** C9 role change. Test seam like httpPost/httpDelete; sends X-Session-Id when sessionToken is set. */
    protected String httpPut(String url, String jsonBody, String sessionToken) {
        HttpRequest req = HttpRequest.put(url)
                .header("Content-Type", "application/json")
                .body(jsonBody)
                .setConnectionTimeout(5000)
                .setReadTimeout(15000);
        if (sessionToken != null) {
            req.header("X-Session-Id", sessionToken);
        }
        Map<String,String> frozen=CloudGitEpochClient.explicitEpoch.get();
        if(frozen!=null)frozen.forEach(req::header);
        try (HttpResponse resp = req.execute()) {
            if (resp.getStatus() != 200) {
                throw new IllegalStateException("云端请求失败 (HTTP " + resp.getStatus() + ")");
            }
            return resp.body();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("云端不可达: " + e.getMessage(), e);
        }
    }

    /** 单测覆写此 seam 打桩，形状同 httpPost 的三参版本。sessionToken 非空时带 X-Session-Id 头。 */
    protected String httpDelete(String url, String sessionToken) {
        HttpRequest req = HttpRequest.delete(url)
                .setConnectionTimeout(5000)
                .setReadTimeout(15000);
        if (sessionToken != null) {
            req.header("X-Session-Id", sessionToken);
        }
        Map<String,String> frozen=CloudGitEpochClient.explicitEpoch.get();
        if(frozen!=null)frozen.forEach(req::header);
        try (HttpResponse resp = req.execute()) {
            if (resp.getStatus() != 200) {
                throw new IllegalStateException("云端请求失败 (HTTP " + resp.getStatus() + ")");
            }
            return resp.body();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("云端不可达: " + e.getMessage(), e);
        }
    }
}
