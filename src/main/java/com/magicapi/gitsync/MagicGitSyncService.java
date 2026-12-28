package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.core.service.MagicResourceService;
import org.ssssssss.magicapi.utils.JsonUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * MagicAPI Git 同步服务（加载前校验 / 并发规避与自动 pull）
 * <p>
 * 一次同步流程：
 * <ol>
 *   <li>获取 pull 互斥锁（等待超时按 pull.lock-timeout，超时返回"正在同步中"）</li>
 *   <li>若本地工作区有未提交修改且远程有新提交，拒绝拉取并提示先处理本地修改</li>
 *   <li>执行 git pull，比较已加载提交基线 loadedCommit 与新的 HEAD</li>
 *   <li>preload-check 开启时，对未加载区间内的变更脚本执行加载前校验（语法、表/字段、入参校验、
 *       返回结构）；存在阻断级问题时拒绝重新加载，内存保持当前内容，且已拉取的提交保留在本地仓库，
 *       下次同步/强制加载时继续生效（不做 git reset 回滚）</li>
 *   <li>校验通过（或强制加载、或服务端未到校验条件）时刷新 magic-api 内存资源并更新基线</li>
 * </ol>
 * 同时提供基于 Git 提交历史的版本回退入口（{@link #rollback}），与拉取/提交共用同一把互斥锁。
 * 服务器侧可选定时自动 pull（auto-pull.enabled，默认关闭），与手动拉取共用同一把互斥锁。
 */
public class MagicGitSyncService implements InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(MagicGitSyncService.class);

    /** 同步结果状态 */
    public enum SyncStatus {
        /** 拉取到新提交并已重新加载接口 */
        UPDATED,
        /** 已是最新代码，无需更新 */
        NOT_CHANGED,
        /** 拉取到新提交但未通过加载前校验，未重新加载 */
        VALIDATION_FAILED,
        /** 其他同步正在进行，等待互斥锁超时 */
        LOCKED,
        /** 本地存在未提交修改且远程有新提交，拒绝拉取 */
        DIRTY_LOCAL,
        /** 本地提交与远端更新存在合并冲突（或检测到遗留未完成合并），需在冲突面板中解决 */
        CONFLICT,
        /** 此前推送失败滞留的本地提交（如冲突合并提交）已补推到远端 */
        PUSHED
    }

    /** 一次同步的结果 */
    public static final class SyncResult {

        private final SyncStatus status;

        private final List<ScriptValidator.Issue> issues;

        /** CONFLICT 时的冲突数据（其它状态为 null） */
        private final GitMergeConflictException.MergeConflict conflict;

        public SyncResult(SyncStatus status, List<ScriptValidator.Issue> issues) {
            this(status, issues, null);
        }

        public SyncResult(SyncStatus status, List<ScriptValidator.Issue> issues,
                          GitMergeConflictException.MergeConflict conflict) {
            this.status = status;
            this.issues = issues == null ? new ArrayList<ScriptValidator.Issue>() : issues;
            this.conflict = conflict;
        }

        public SyncStatus getStatus() {
            return status;
        }

        /** 校验项（VALIDATION_FAILED 时为阻断+提示，UPDATED 时为提示项，其余为空） */
        public List<ScriptValidator.Issue> getIssues() {
            return issues;
        }

        /** CONFLICT 时的冲突数据（其它状态为 null） */
        public GitMergeConflictException.MergeConflict getConflict() {
            return conflict;
        }
    }

    private final GitRepoHelper helper;

    private final MagicResourceService magicResourceService;

    private final MagicGitSyncProperties syncProperties;

    private final ScriptValidator scriptValidator;

    private final GitHistoryService gitHistoryService;

    /** pull 互斥锁（手动拉取与自动拉取共用） */
    private final ReentrantLock pullLock = new ReentrantLock();

    /** 远程变更检测互斥锁与短缓存，避免多标签/多用户轮询频繁访问远端 */
    private final ReentrantLock remoteStatusLock = new ReentrantLock();

    private volatile long remoteStatusTime = 0L;

    private volatile GitRepoHelper.RemoteStatus cachedRemoteStatus;

    /** 内存中当前已加载代码对应的提交 id（null 表示尚未记录基线） */
    private volatile String loadedCommit;

    private ScheduledExecutorService autoPullExecutor;

    public MagicGitSyncService(GitRepoHelper helper,
                               MagicResourceService magicResourceService,
                               MagicGitSyncProperties syncProperties,
                               ScriptValidator scriptValidator,
                               GitHistoryService gitHistoryService) {
        this.helper = helper;
        this.magicResourceService = magicResourceService;
        this.syncProperties = syncProperties;
        this.scriptValidator = scriptValidator;
        this.gitHistoryService = gitHistoryService;
    }

    /**
     * 兼容旧调用：拉取并重载（不区分操作人，不强制加载）
     *
     * @return true 表示拉取到了新代码并已重新加载
     */
    public boolean sync() throws Exception {
        return sync(null, false).getStatus() == SyncStatus.UPDATED;
    }

    /**
     * 兼容旧调用：按编辑器登录用户名拉取并重载（不强制加载）
     *
     * @return true 表示拉取到了新代码并已重新加载
     */
    public boolean sync(String editorUsername) throws Exception {
        return sync(editorUsername, false).getStatus() == SyncStatus.UPDATED;
    }

    /**
     * 执行一次同步：互斥锁 → 脏工作区检测 → git pull → 加载前校验 → 重新加载接口
     *
     * @param editorUsername 编辑器登录用户名（凭证匹配与日志归属，可为 null）
     * @param force          是否强制加载（跳过加载前校验，受 preload-check.force-load-enabled 约束）
     * @return 同步结果（含校验问题列表）
     */
    public SyncResult sync(String editorUsername, boolean force) throws Exception {
        long timeoutMillis = lockTimeoutMillis();
        boolean locked;
        try {
            locked = pullLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SyncResult(SyncStatus.LOCKED, null);
        }
        if (!locked) {
            log.warn("MagicAPI Git 拉取等待互斥锁超时，跳过本次同步, 操作者: {}, 超时: {}ms",
                    editorUsername, timeoutMillis);
            return new SyncResult(SyncStatus.LOCKED, null);
        }
        try {
            String before = helper.headCommit();
            if (loadedCommit == null) {
                loadedCommit = before;
            }
            // 旧版本冲突遗留的未完成合并（仓库处于 MERGING 状态）：中止后返回结构化冲突数据，由冲突面板解决
            GitMergeConflictException.MergeConflict legacy = helper.recoverUnfinishedMerge(editorUsername);
            if (legacy != null) {
                log.warn("MagicAPI Git 检测到未完成的合并冲突，等待冲突面板解决, 操作者: {}", editorUsername);
                return new SyncResult(SyncStatus.CONFLICT, null, legacy);
            }
            if (helper.hasLocalChanges() && helper.hasRemoteChanges(editorUsername)) {
                log.warn("MagicAPI Git 本地存在未提交修改且远程有新提交，拒绝拉取, 操作者: {}", editorUsername);
                return new SyncResult(SyncStatus.DIRTY_LOCAL, null);
            }
            boolean changed;
            try {
                changed = helper.pull(editorUsername);
            } catch (GitMergeConflictException e) {
                // 本地提交与远端更新冲突：已安全中止合并（不残留 MERGING 状态），返回冲突数据由面板解决
                log.warn("MagicAPI Git 拉取存在合并冲突，等待冲突面板解决, 操作者: {}, 冲突文件数: {}",
                        editorUsername, e.getConflict() == null ? 0 : e.getConflict().getFiles().size());
                return new SyncResult(SyncStatus.CONFLICT, null, e.getConflict());
            }
            String after = helper.headCommit();
            if (after == null) {
                return new SyncResult(SyncStatus.NOT_CHANGED, null);
            }
            boolean headMoved = loadedCommit != null && !loadedCommit.equals(after);
            if (!changed && !headMoved) {
                // 此前推送失败滞留的本地提交（如冲突合并后的合并提交）：拉取时自动补推，形成闭环
                try {
                    if (helper.pushPendingCommits(editorUsername)) {
                        return new SyncResult(SyncStatus.PUSHED, null);
                    }
                } catch (Exception e) {
                    log.warn("MagicAPI Git 补推本地滞留提交失败, 操作者: {}, 原因: {}", editorUsername, e.getMessage());
                }
                return new SyncResult(SyncStatus.NOT_CHANGED, null);
            }
            MagicGitSyncProperties.PreloadCheck preloadCheck = syncProperties.getPreloadCheck();
            boolean checkEnabled = preloadCheck != null && preloadCheck.isEnabled();
            boolean forceLoadEnabled = preloadCheck == null || preloadCheck.isForceLoadEnabled();
            boolean effectiveForce = force && forceLoadEnabled;
            List<ScriptValidator.Issue> issues = new ArrayList<>();
            if (checkEnabled && !effectiveForce && loadedCommit != null) {
                issues = validateRange(loadedCommit, after);
                if (ScriptValidator.hasErrors(issues)) {
                    log.warn("MagicAPI Git 拉取后校验未通过，拒绝加载, 操作者: {}, 区间: {}..{}, 问题: {}",
                            editorUsername, loadedCommit, after, summarizeIssues(issues));
                    return new SyncResult(SyncStatus.VALIDATION_FAILED, issues);
                }
            }
            magicResourceService.refresh();
            loadedCommit = after;
            log.info("MagicAPI Git 拉取成功并已重新加载接口, 操作者: {}, 提交: {}, 强制加载: {}",
                    editorUsername, after, effectiveForce);
            return new SyncResult(SyncStatus.UPDATED, issues);
        } finally {
            // 无论拉取结果如何，旧状态缓存都已过期，下次检测重新 fetch
            invalidateRemoteStatusCache();
            pullLock.unlock();
        }
    }

    /**
     * 提交本地全部变更并推送（编辑器"提交"按钮调用），
     * 提交人与推送凭证均按编辑器登录用户名匹配个人凭证
     *
     * @param editorUsername magic-api 编辑器登录用户名，可为 null
     * @param message        提交说明
     * @return 结果描述
     */
    public String commit(String editorUsername, String message) throws Exception {
        return doCommit(editorUsername, message, null);
    }

    /**
     * 读取本地工作区未提交的变更文件列表（提交弹窗展示本地修改的接口，供勾选部分提交）
     */
    public List<GitRepoHelper.LocalChange> localChanges() {
        return helper.localChanges();
    }

    /**
     * 读取本地某变更文件相对 HEAD 的内容（提交弹窗点击文件查看修改内容）
     */
    public GitRepoHelper.LocalDiff localDiff(String path) {
        return helper.localDiff(path);
    }

    /**
     * 选择性提交：只提交并推送勾选的文件，未勾选的本地修改保留在工作区。
     * 与拉取/回退共用同步互斥锁，避免并发修改 Git 工作区。
     */
    public String commitSelected(String editorUsername, String message, List<String> files) throws Exception {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("请至少选择一个要提交的文件");
        }
        return doCommit(editorUsername, message, files);
    }

    /** 提交本地变更并推送：files 为 null 时全量提交，否则仅提交勾选文件；与拉取/回退共用互斥锁 */
    private String doCommit(String editorUsername, String message, List<String> files) throws Exception {
        long timeoutMillis = lockTimeoutMillis();
        boolean locked;
        try {
            locked = pullLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        if (!locked) {
            log.warn("MagicAPI Git 提交等待互斥锁超时, 操作者: {}, 超时: {}ms", editorUsername, timeoutMillis);
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        try {
            String result = helper.commitAndPush(editorUsername, message, files);
            if (files != null) {
                log.info("MagicAPI Git 选择性提交完成, 操作者: {}, 勾选文件数: {}, 结果: {}",
                        editorUsername, files.size(), result);
            } else {
                log.info("MagicAPI Git 全量提交完成, 操作者: {}, 结果: {}", editorUsername, result);
            }
            return result;
        } finally {
            invalidateRemoteStatusCache();
            pullLock.unlock();
        }
    }

    /**
     * 解决 Git 合并冲突并推送：重新拉取、合并（套用前端冲突面板的解决方案）、
     * 生成合并提交并推送，成功后刷新内存接口并更新已加载基线。
     * 与拉取/提交/回退共用同步互斥锁。
     *
     * @param editorUsername 编辑器登录用户名（凭证匹配与提交 author 归属），可为 null
     * @param message        合并提交说明（为空时使用默认“保存更新”）
     * @param resolutions    每个冲突文件的解决结果（内容或删除）
     * @return 结果描述
     */
    public String resolveMergeConflict(String editorUsername, String message,
                                       List<GitMergeConflictException.MergeResolution> resolutions) throws Exception {
        long timeoutMillis = lockTimeoutMillis();
        boolean locked;
        try {
            locked = pullLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        if (!locked) {
            log.warn("MagicAPI Git 解决冲突等待互斥锁超时, 操作者: {}, 超时: {}ms", editorUsername, timeoutMillis);
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        try {
            String result = helper.resolveMergeConflict(editorUsername, message, resolutions);
            magicResourceService.refresh();
            loadedCommit = helper.headCommit();
            log.info("MagicAPI Git 已解决合并冲突并重新加载接口, 操作者: {}, 结果: {}", editorUsername, result);
            return result;
        } finally {
            // 部分失败时（如合并提交已生成但推送失败）本地 HEAD 可能已前进，刷新内存避免与仓库不一致
            try {
                String head = helper.headCommit();
                if (head != null && !head.equals(loadedCommit)) {
                    magicResourceService.refresh();
                    loadedCommit = head;
                }
            } catch (Exception e) {
                log.debug("解决冲突后同步内存基线失败: {}", e.getMessage());
            }
            invalidateRemoteStatusCache();
            pullLock.unlock();
        }
    }

    /**
     * 把指定接口脚本文件回退到某次提交时的版本（代码回退功能）。
     * 与拉取/提交共用同步互斥锁，回退成功后立即刷新内存接口并更新已加载基线。
     *
     * @param editorUsername 编辑器登录用户名（凭证匹配与提交归属），可为 null
     * @param commitId       目标提交 id
     * @param file           仓库相对脚本文件路径（api/function/task 下的 .ms）
     * @param message        可选的补充说明
     * @return 回退结果（新回退提交、目标提交等）
     */
    public GitHistoryService.RollbackResult rollback(String editorUsername, String commitId,
                                                     String file, String message) throws Exception {
        long timeoutMillis = lockTimeoutMillis();
        boolean locked;
        try {
            locked = pullLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        if (!locked) {
            log.warn("MagicAPI Git 回退等待互斥锁超时, 操作者: {}, 超时: {}ms", editorUsername, timeoutMillis);
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        try {
            GitHistoryService.RollbackResult result = gitHistoryService.rollbackFile(editorUsername, commitId, file, message);
            magicResourceService.refresh();
            loadedCommit = helper.headCommit();
            log.info("MagicAPI Git 回退成功并已重新加载接口, 操作者: {}, 文件: {}, 回退到: {}, 新提交: {}",
                    editorUsername, result.getFile(), result.getRolledBackToShortId(), result.getShortId());
            return result;
        } finally {
            invalidateRemoteStatusCache();
            pullLock.unlock();
        }
    }

    /**
     * 全量回退：把整个仓库工作区恢复到某次提交时的完整快照
     * （该提交之后新增的文件被删除、之后删除的文件被恢复，其余文件恢复为该提交版本），
     * 生成一条新的回退提交并推送（不改写历史）。
     * 要求本地工作区干净（无未提交修改），否则拒绝执行。
     * 与拉取/提交共用同步互斥锁，回退成功后立即刷新内存接口并更新已加载基线。
     *
     * @param editorUsername 编辑器登录用户名（凭证匹配与提交 author 归属），可为 null
     * @param commitId       目标提交 id
     * @param message        可选的提交备注（为空时使用默认“回退到提交 <短ID>”）
     * @return 回退结果（新回退提交、目标提交、变更文件列表等）
     */
    public GitHistoryService.RollbackResult rollbackAll(String editorUsername, String commitId,
                                                        String message) throws Exception {
        long timeoutMillis = lockTimeoutMillis();
        boolean locked;
        try {
            locked = pullLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        if (!locked) {
            log.warn("MagicAPI Git 全量回退等待互斥锁超时, 操作者: {}, 超时: {}ms", editorUsername, timeoutMillis);
            throw new IllegalStateException("正在同步中，请稍候重试");
        }
        try {
            GitHistoryService.RollbackResult result = gitHistoryService.rollbackAll(editorUsername, commitId, message);
            magicResourceService.refresh();
            loadedCommit = helper.headCommit();
            log.info("MagicAPI Git 全量回退成功并已重新加载接口, 操作者: {}, 回退到: {}, 新提交: {}, 变更文件数: {}",
                    editorUsername, result.getRolledBackToShortId(), result.getShortId(),
                    result.getFiles() == null ? 0 : result.getFiles().size());
            return result;
        } finally {
            invalidateRemoteStatusCache();
            pullLock.unlock();
        }
    }

    /**
     * 检测远程分支是否有本地尚未包含的新提交（编辑器拉取按钮变蓝提示）。
     * 带短缓存与互斥：同步进行中或并发轮询时返回最近一次结果，不阻塞不报错。
     */
    public GitRepoHelper.RemoteStatus remoteStatus(String editorUsername) {
        MagicGitSyncProperties.StatusCheck cfg = syncProperties.getStatusCheck();
        if (cfg == null || !cfg.isEnabled()) {
            return new GitRepoHelper.RemoteStatus();
        }
        if (pullLock.isLocked()) {
            return cachedRemoteStatus != null ? cachedRemoteStatus : new GitRepoHelper.RemoteStatus();
        }
        long cacheMillis = cfg.getFetchCache() == null ? 0L : Math.max(0L, cfg.getFetchCache().toMillis());
        if (cacheMillis > 0 && cachedRemoteStatus != null
                && System.currentTimeMillis() - remoteStatusTime < cacheMillis) {
            return cachedRemoteStatus;
        }
        if (!remoteStatusLock.tryLock()) {
            return cachedRemoteStatus != null ? cachedRemoteStatus : new GitRepoHelper.RemoteStatus();
        }
        try {
            if (cacheMillis > 0 && cachedRemoteStatus != null
                    && System.currentTimeMillis() - remoteStatusTime < cacheMillis) {
                return cachedRemoteStatus;
            }
            GitRepoHelper.RemoteStatus status = helper.checkRemoteStatus(editorUsername);
            cachedRemoteStatus = status;
            remoteStatusTime = System.currentTimeMillis();
            return status;
        } finally {
            remoteStatusLock.unlock();
        }
    }

    /** 使远程变更检测缓存失效（拉取/提交/手动刷新后重新 fetch） */
    public void invalidateRemoteStatusCache() {
        cachedRemoteStatus = null;
        remoteStatusTime = 0L;
    }

    /**
     * 校验 fromCommit..toCommit 区间内变更的接口脚本
     */
    private List<ScriptValidator.Issue> validateRange(String fromCommit, String toCommit) {
        List<ScriptValidator.Issue> issues = new ArrayList<>();
        List<GitRepoHelper.ScriptFile> files = helper.collectChangedScriptFiles(fromCommit, toCommit);
        for (GitRepoHelper.ScriptFile file : files) {
            ApiInfo api = parseApiFile(file.getContent());
            if (api == null) {
                issues.add(ScriptValidator.Issue.error(file.getPath(),
                        "接口定义文件无法解析，文件格式可能已损坏", file.getPath()));
                continue;
            }
            List<ScriptValidator.Issue> fileIssues = scriptValidator.validateApi(api, file.getPath());
            if (fileIssues != null) {
                issues.addAll(fileIssues);
            }
        }
        return issues;
    }

    /**
     * 解析 git 仓库中的 .ms 接口定义文件（JSON 元数据头 + 全等号分隔线 + 脚本正文），解析失败返回 null
     */
    public static ApiInfo parseApiFile(String content) {
        if (content == null || content.trim().isEmpty()) {
            return null;
        }
        String normalized = content.replace("\r\n", "\n");
        String header = normalized;
        String script = "";
        int lineStart = 0;
        int length = normalized.length();
        while (lineStart <= length) {
            int lineEnd = normalized.indexOf('\n', lineStart);
            String line = lineEnd < 0 ? normalized.substring(lineStart) : normalized.substring(lineStart, lineEnd);
            if (isSeparatorLine(line)) {
                header = normalized.substring(0, lineStart).trim();
                int scriptStart = lineEnd < 0 ? length : lineEnd + 1;
                script = normalized.substring(scriptStart);
                break;
            }
            if (lineEnd < 0) {
                break;
            }
            lineStart = lineEnd + 1;
        }
        try {
            ApiInfo api = JsonUtils.readValue(header, ApiInfo.class);
            if (api == null) {
                return null;
            }
            // ApiInfo 构造器默认 method=GET：头部 JSON 未携带 method（函数/任务等非接口脚本）时还原为 null，
            // 避免提交列表、校验提示把函数等误显示为 GET 接口
            try {
                Map<?, ?> raw = JsonUtils.readValue(header, Map.class);
                if (raw != null && !raw.containsKey("method")) {
                    api.setMethod(null);
                }
            } catch (Exception ignore) {
                // 原始字段解析失败时保留 ApiInfo 默认值
            }
            if (api.getId() == null && api.getName() == null
                    && api.getPath() == null && api.getMethod() == null) {
                // 元数据头无任何接口字段，视为非 .ms 定义文件
                return null;
            }
            api.setScript(script);
            return api;
        } catch (Exception e) {
            return null;
        }
    }

    /** 是否为 .ms 文件的分隔线（由若干 '=' 组成的一行） */
    private static boolean isSeparatorLine(String line) {
        String trimmed = line == null ? "" : line.trim();
        if (trimmed.length() < 8) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (trimmed.charAt(i) != '=') {
                return false;
            }
        }
        return true;
    }

    private String summarizeIssues(List<ScriptValidator.Issue> issues) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (ScriptValidator.Issue issue : issues) {
            if (!issue.errorLevel()) {
                continue;
            }
            if (count > 0) {
                sb.append("; ");
            }
            String path = issue.getInterfacePath();
            if (path == null || path.isEmpty()) {
                path = issue.getFile() == null ? "未知接口" : issue.getFile();
            }
            sb.append(path).append(": ").append(issue.getMessage());
            count++;
            if (count >= 5) {
                sb.append(" 等");
                break;
            }
        }
        return sb.toString();
    }

    private long lockTimeoutMillis() {
        MagicGitSyncProperties.Pull pull = syncProperties.getPull();
        if (pull == null || pull.getLockTimeout() == null) {
            return 30000L;
        }
        return Math.max(0L, pull.getLockTimeout().toMillis());
    }

    // ===================== 服务器侧自动 pull（默认关闭） =====================

    @Override
    public void afterPropertiesSet() {
        MagicGitSyncProperties.AutoPull autoPull = syncProperties.getAutoPull();
        if (autoPull == null || !autoPull.isEnabled()) {
            return;
        }
        long intervalMillis = autoPull.getInterval() == null ? 300000L : autoPull.getInterval().toMillis();
        if (intervalMillis < 1000L) {
            intervalMillis = 1000L;
        }
        final long interval = intervalMillis;
        autoPullExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "magic-api-git-auto-pull");
            thread.setDaemon(true);
            return thread;
        });
        autoPullExecutor.scheduleWithFixedDelay(() -> {
            try {
                SyncResult result = sync(null, false);
                if (result.getStatus() == SyncStatus.UPDATED || result.getStatus() == SyncStatus.VALIDATION_FAILED
                        || result.getStatus() == SyncStatus.DIRTY_LOCAL || result.getStatus() == SyncStatus.CONFLICT
                        || result.getStatus() == SyncStatus.PUSHED) {
                    log.info("MagicAPI Git 自动拉取结果: {}", result.getStatus());
                }
            } catch (Throwable t) {
                log.warn("MagicAPI Git 自动拉取失败: {}", t.getMessage());
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
        log.info("MagicAPI Git 自动拉取已开启，间隔: {}ms", interval);
    }

    @Override
    public void destroy() {
        if (autoPullExecutor != null) {
            autoPullExecutor.shutdownNow();
            autoPullExecutor = null;
        }
    }
}
