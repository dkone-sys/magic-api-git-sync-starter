package com.magicapi.gitsync;

import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.PullCommand;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.ResetCommand.ResetType;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.NoHeadException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.merge.MergeStrategy;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.ssssssss.magicapi.core.config.MagicAPIProperties;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.context.RequestContext;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;
import org.ssssssss.magicapi.core.servlet.MagicHttpServletRequest;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.git.MagicGitProperties;
import org.ssssssss.magicapi.utils.JsonUtils;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Git 仓库操作与凭证解析助手
 * <p>
 * 封装本地克隆目录定位、origin 地址校准、拉取、提交推送、工作区状态检测、
 * 提交区间变更脚本收集等仓库操作；
 * 凭证解析统一委托 {@link CredentialService}（数据库凭证表：个人用户 → 默认用户 admin；关闭数据库凭证时回退全局账号）。
 */
public class GitRepoHelper {

    private static final Logger log = LoggerFactory.getLogger(GitRepoHelper.class);

    /** 编辑器登录态 token 请求头（magic-api 编辑器所有请求统一携带） */
    private static final String TOKEN_HEADER = "Magic-Token";

    /** 解析本地变更文件头部信息的最大读取字节数（2MB） */
    private static final long MAX_LOCAL_CHANGE_BYTES = 2L * 1024 * 1024;

    private final MagicGitProperties gitProperties;

    private final MagicAPIProperties magicAPIProperties;

    private final MagicGitSyncProperties syncProperties;

    private final CredentialService credentialService;

    private final AuthorizationInterceptor authorizationInterceptor;

    public GitRepoHelper(MagicGitProperties gitProperties,
                         MagicAPIProperties magicAPIProperties,
                         MagicGitSyncProperties syncProperties,
                         CredentialService credentialService,
                         AuthorizationInterceptor authorizationInterceptor) {
        this.gitProperties = gitProperties;
        this.magicAPIProperties = magicAPIProperties;
        this.syncProperties = syncProperties;
        this.credentialService = credentialService;
        this.authorizationInterceptor = authorizationInterceptor;
    }

    /**
     * 定位本地克隆目录。
     * <p>
     * git 存储模式下 magic-api-plugin-git 固定克隆到 /data/magic-api/
     * （Windows 即盘符根目录 data\magic-api），resource.location 不生效；
     * 为兼容不同配置，优先取配置的 location，不存在时回退到 git 插件默认目录。
     */
    public File resolveRepoDir() {
        String location = magicAPIProperties.getResource().getLocation();
        if (location != null && !location.trim().isEmpty()) {
            File configured = new File(location.trim());
            if (new File(configured, ".git").exists()) {
                return configured;
            }
        }
        // git 插件默认克隆目录：/{data}/magic-api
        for (File fsRoot : File.listRoots()) {
            File gitDefault = new File(fsRoot, "data/magic-api");
            if (new File(gitDefault, ".git").exists()) {
                return gitDefault;
            }
        }
        return null;
    }

    /**
     * 确保本地仓库存在：已克隆则直接返回，未克隆则按官方默认目录克隆
     */
    public File ensureRepo() throws Exception {
        File dir = resolveRepoDir();
        if (dir != null) {
            return dir;
        }
        // 与官方 GitRepo 一致：克隆到 resource.location（默认 /data/magic-api，Windows 下解析为当前盘符根目录）
        String location = magicAPIProperties.getResource().getLocation();
        File target = new File(location == null || location.trim().isEmpty() ? "/data/magic-api" : location.trim());
        log.info("MagicAPI Git 本地仓库不存在，开始克隆 {} 到 {}", gitProperties.getUrl(), target.getAbsolutePath());
        try (Git git = Git.cloneRepository()
                .setURI(gitProperties.getUrl())
                .setDirectory(target)
                .setBranch(gitProperties.getBranch())
                .setCredentialsProvider(globalCredential())
                .call()) {
            return target;
        }
    }

    /**
     * 执行一次 git pull。
     * <p>
     * 冲突安全：本地提交与远端更新存在冲突时，先读取三方内容构建冲突数据并安全中止合并
     * （不留 MERGING 状态，本地提交与原有未提交修改均保留），再抛出 {@link GitMergeConflictException}；
     * 若检测到旧版本遗留的未完成合并，也会恢复为结构化冲突数据抛出，让编辑器冲突面板接管解决。
     *
     * @param editorUsername 编辑器登录用户名，用于匹配个人凭证，可为 null
     * @return true 表示拉取到了新提交
     */
    public boolean pull(String editorUsername) throws Exception {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return false;
        }
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            GitMergeConflictException.MergeConflict legacy = recoverUnfinishedMerge(git, rootDir, editorUsername);
            if (legacy != null) {
                throw new GitMergeConflictException("检测到未完成的合并冲突，请在冲突处理面板中解决", legacy);
            }
            return pullSafely(git, rootDir, editorUsername);
        }
    }

    /**
     * 在已打开的 Git 仓库上执行拉取（供历史回退等已自行打开仓库的流程复用）：
     * 冲突时安全中止合并并抛出 {@link GitMergeConflictException}
     */
    public boolean pullOnOpenGit(Git git, String editorUsername) throws Exception {
        File rootDir = git.getRepository().getWorkTree();
        return pullSafely(git, rootDir, editorUsername);
    }

    /**
     * 检测并恢复旧版本遗留的未完成合并状态（MERGING / MERGING_RESOLVED）：
     * 存在冲突路径时读取 index 三方内容构建冲突数据，安全中止合并回到本地提交并返回冲突数据；
     * 冲突已全部暂存但未提交时直接生成合并提交并推送，返回 null 继续正常流程；
     * 不存在未完成合并时返回 null。
     */
    public GitMergeConflictException.MergeConflict recoverUnfinishedMerge(String editorUsername) throws Exception {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return null;
        }
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            return recoverUnfinishedMerge(git, rootDir, editorUsername);
        }
    }

    private GitMergeConflictException.MergeConflict recoverUnfinishedMerge(Git git, File rootDir, String editorUsername) throws Exception {
        Repository repository = git.getRepository();
        if (!isUnfinishedMerge(repository)) {
            return null;
        }
        Status status = git.status().call();
        // 遗留冲突尚未解决：采集 index 三方内容作为冲突数据，中止合并回到本地提交
        if (status.getConflicting() != null && !status.getConflicting().isEmpty()) {
            GitMergeConflictException.MergeConflict conflict = buildConflictFromUnmergedIndex(git, rootDir);
            abortMerge(git, rootDir, null);
            conflict.setMessage("检测到未完成的合并冲突，请在冲突处理面板中解决");
            conflict.setRecovered(true);
            log.warn("MagicAPI Git 检测到未完成的合并冲突并已安全中止合并, 冲突文件数: {}",
                    conflict.getFiles().size());
            return conflict;
        }
        // 冲突已全部暂存但尚未提交：直接完成合并提交并推送
        RevCommit mergeCommit = commitMerge(git, standardMergeMessage(),
                resolveAuthorName(editorUsername, credentialService.resolve(editorUsername)));
        try {
            git.push().setCredentialsProvider(credentialProvider(editorUsername)).call();
            log.info("MagicAPI Git 已自动完成遗留的合并提交并推送, 操作者: {}, 提交: {}",
                    editorUsername, shortId(mergeCommit));
        } catch (Exception e) {
            throw new IllegalStateException("已自动完成遗留的合并提交 " + shortId(mergeCommit)
                    + "，但推送远程失败，请稍后重试或手动推送：" + e.getMessage(), e);
        }
        return null;
    }

    /** 仓库是否处于未完成的合并状态（MERGING / MERGING_RESOLVED，或存在 MERGE_HEAD） */
    private boolean isUnfinishedMerge(Repository repository) {
        RepositoryState state = repository.getRepositoryState();
        if (state == RepositoryState.MERGING || state == RepositoryState.MERGING_RESOLVED) {
            return true;
        }
        return new File(repository.getDirectory(), "MERGE_HEAD").isFile();
    }

    /**
     * 拉取远程分支并合并本地提交（冲突安全）：
     * 冲突时采集三方内容、安全中止合并后抛出 GitMergeConflictException，不残留 MERGING 状态
     */
    private boolean pullSafely(Git git, File rootDir, String editorUsername) throws Exception {
        Repository repository = git.getRepository();
        ObjectId before = repository.resolve("HEAD");
        WorkspaceSnapshot snapshot = captureWorkspaceSnapshot(git, rootDir);
        PullResult result;
        try {
            PullCommand pull = git.pull()
                    .setRemote("origin")
                    .setRemoteBranchName(gitProperties.getBranch());
            pull.setCredentialsProvider(credentialProvider(editorUsername));
            result = pull.call();
        } catch (Exception e) {
            if (isUnfinishedMerge(repository)) {
                abortMerge(git, rootDir, snapshot);
            }
            throw e;
        }
        if (result != null && result.isSuccessful()) {
            ObjectId after = repository.resolve("HEAD");
            return before == null || !before.equals(after);
        }
        MergeResult mergeResult = result == null ? null : result.getMergeResult();
        if (mergeResult != null && mergeResult.getMergeStatus() == MergeResult.MergeStatus.CONFLICTING) {
            GitMergeConflictException.MergeConflict conflict = buildMergeConflict(git, rootDir, mergeResult);
            conflict.setMessage("本地提交与远端更新存在冲突，请在冲突处理面板中解决后提交");
            abortMerge(git, rootDir, snapshot);
            throw new GitMergeConflictException(conflict.getMessage(), conflict);
        }
        if (isUnfinishedMerge(repository)) {
            abortMerge(git, rootDir, snapshot);
        }
        log.warn("MagicAPI Git 拉取未成功: {}", mergeResult == null ? "未知原因" : mergeResult.getMergeStatus());
        return false;
    }

    /** 工作区未提交修改快照：合并中止后用于还原用户原有的本地修改 */
    private static final class WorkspaceSnapshot {

        /** path -> 文件内容（合并前已修改/已暂存新增/未跟踪的文件） */
        final Map<String, byte[]> files = new LinkedHashMap<>();

        /** 合并前已从工作区删除的路径（还原时保持删除） */
        final List<String> deleted = new ArrayList<>();
    }

    /** 采集当前工作区未提交修改快照（用于冲突中止后还原） */
    private WorkspaceSnapshot captureWorkspaceSnapshot(Git git, File rootDir) {
        WorkspaceSnapshot snapshot = new WorkspaceSnapshot();
        try {
            Status status = git.status().call();
            Set<String> existing = new LinkedHashSet<>();
            addAll(existing, status.getModified());
            addAll(existing, status.getChanged());
            addAll(existing, status.getAdded());
            addAll(existing, status.getUntracked());
            for (String path : existing) {
                File file = new File(rootDir, path);
                if (file.isFile()) {
                    try {
                        snapshot.files.put(path, Files.readAllBytes(file.toPath()));
                    } catch (Exception e) {
                        log.debug("采集工作区文件快照失败 {}: {}", path, e.getMessage());
                    }
                }
            }
            Set<String> missing = new LinkedHashSet<>();
            addAll(missing, status.getMissing());
            addAll(missing, status.getRemoved());
            missing.removeAll(snapshot.files.keySet());
            snapshot.deleted.addAll(missing);
        } catch (Exception e) {
            log.debug("采集工作区快照失败: {}", e.getMessage());
        }
        return snapshot;
    }

    /**
     * 安全中止合并：工作区与暂存区恢复到本地 HEAD（本地提交），再还原合并前采集的未提交修改快照，
     * 并清理 MERGE_HEAD 等合并状态文件，保证不残留 MERGING 状态。
     */
    private void abortMerge(Git git, File rootDir, WorkspaceSnapshot snapshot) {
        try {
            git.reset().setMode(ResetType.HARD).setRef("HEAD").call();
        } catch (Exception e) {
            log.warn("MagicAPI Git 中止合并恢复工作区失败: {}", e.getMessage());
        }
        if (snapshot != null) {
            for (Map.Entry<String, byte[]> entry : snapshot.files.entrySet()) {
                try {
                    File file = new File(rootDir, entry.getKey());
                    if (file.getParentFile() != null && !file.getParentFile().exists()) {
                        file.getParentFile().mkdirs();
                    }
                    Files.write(file.toPath(), entry.getValue());
                } catch (Exception e) {
                    log.debug("还原工作区文件快照失败 {}: {}", entry.getKey(), e.getMessage());
                }
            }
            for (String path : snapshot.deleted) {
                try {
                    File file = new File(rootDir, path);
                    if (file.isFile()) {
                        Files.delete(file.toPath());
                    }
                } catch (Exception e) {
                    log.debug("还原工作区删除状态失败 {}: {}", path, e.getMessage());
                }
            }
        }
        // reset --hard 已清理合并状态，此处显式删除保底（兼容部分 JGit 版本）
        File gitDir = git.getRepository().getDirectory();
        deleteQuietly(new File(gitDir, "MERGE_HEAD"));
        deleteQuietly(new File(gitDir, "MERGE_MSG"));
        deleteQuietly(new File(gitDir, "MERGE_MODE"));
    }

    private void deleteQuietly(File file) {
        if (file != null && file.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    /** 根据 JGit 合并冲突结果构建三方冲突数据（base=合并基线，local=HEAD，remote=origin/分支） */
    private GitMergeConflictException.MergeConflict buildMergeConflict(Git git, File rootDir, MergeResult mergeResult) throws Exception {
        Repository repository = git.getRepository();
        GitMergeConflictException.MergeConflict conflict = new GitMergeConflictException.MergeConflict();
        conflict.setRemoteBranch(gitProperties.getBranch());
        ObjectId localId = repository.resolve("HEAD");
        ObjectId remoteId = repository.resolve("refs/remotes/origin/" + gitProperties.getBranch());
        ObjectId baseId = mergeResult.getBase();
        conflict.setLocalCommit(localId == null ? null : localId.name());
        conflict.setRemoteCommit(remoteId == null ? null : remoteId.name());
        Map<String, int[][]> conflicts = mergeResult.getConflicts();
        Set<String> paths = conflicts == null
                ? new LinkedHashSet<String>() : new LinkedHashSet<String>(conflicts.keySet());
        for (String path : paths) {
            GitMergeConflictException.MergeConflictFile file = buildConflictFile(repository, path, baseId, localId, remoteId, false);
            if (file != null) {
                conflict.getFiles().add(file);
            }
        }
        // 本地提交与远端更新都修改、但改动不重叠而被自动合并（无文本冲突）的文件也加入面板要求确认，
        // 避免多个文件同时冲突时面板只列出文本冲突文件，自动合并的文件未经确认就随合并提交一起提交
        for (String path : detectAutoMergedPaths(git, repository, baseId, localId, remoteId, paths)) {
            GitMergeConflictException.MergeConflictFile file = buildConflictFile(repository, path, baseId, localId, remoteId, true);
            if (file != null) {
                conflict.getFiles().add(file);
            }
        }
        return conflict;
    }

    /**
     * 构建单个冲突文件的三方数据（base=合并基线，local=本地 HEAD，remote=远端分支）。
     * autoMerged=true 时若任一侧实际存在的版本内容无法读取（超过大小限制/读取失败）则返回 null，
     * 保持原有自动合并行为，避免将不可读内容误当作删除或空内容展示。
     */
    private GitMergeConflictException.MergeConflictFile buildConflictFile(Repository repository, String path,
                                                                         ObjectId baseId, ObjectId localId, ObjectId remoteId,
                                                                         boolean autoMerged) {
        String base = readTextAtCommit(repository, baseId, path);
        String local = readTextAtCommit(repository, localId, path);
        String remote = readTextAtCommit(repository, remoteId, path);
        if (autoMerged && (isUnreadableAtCommit(repository, baseId, path, base)
                || isUnreadableAtCommit(repository, localId, path, local)
                || isUnreadableAtCommit(repository, remoteId, path, remote))) {
            return null;
        }
        GitMergeConflictException.MergeConflictFile file = new GitMergeConflictException.MergeConflictFile();
        file.setPath(path);
        file.setAutoMerged(autoMerged);
        file.setBaseDeleted(base == null);
        file.setBaseContent(base);
        file.setLocalDeleted(local == null);
        file.setLocalContent(local);
        file.setRemoteDeleted(remote == null);
        file.setRemoteContent(remote);
        fillConflictScriptInfo(file, local != null ? local : (remote != null ? remote : base));
        return file;
    }

    /** 文本为 null 但该提交中实际存在该路径的文件（内容超限或读取失败）时返回 true */
    private boolean isUnreadableAtCommit(Repository repository, ObjectId commitId, String path, String text) {
        return text == null && blobIdAtCommit(repository, commitId, path) != null;
    }

    /** 读取指定提交中某路径的 blob id；文件不存在或读取失败返回 null */
    private ObjectId blobIdAtCommit(Repository repository, ObjectId commitId, String path) {
        if (commitId == null || path == null) {
            return null;
        }
        RevWalk walk = null;
        TreeWalk treeWalk = null;
        try {
            walk = new RevWalk(repository);
            RevCommit commit = walk.parseCommit(commitId);
            treeWalk = TreeWalk.forPath(repository, path, commit.getTree());
            return treeWalk == null ? null : treeWalk.getObjectId(0);
        } catch (Exception e) {
            log.debug("读取提交 {} 路径 {} 失败: {}", commitId.name(), path, e.getMessage());
            return null;
        } finally {
            if (treeWalk != null) {
                treeWalk.close();
            }
            if (walk != null) {
                walk.close();
            }
        }
    }

    /**
     * 检测本地提交与远端更新都修改、但改动不重叠而可被自动合并（非文本冲突）的文件路径：
     * 取 base→local 与 base→remote 变更路径交集，排除文本冲突路径、重命名/复制路径、两侧同为删除
     * 或两侧做了完全相同修改的路径。
     */
    private List<String> detectAutoMergedPaths(Git git, Repository repository, ObjectId baseId,
                                               ObjectId localId, ObjectId remoteId, Set<String> excludePaths) {
        List<String> result = new ArrayList<>();
        if (baseId == null || localId == null || remoteId == null) {
            return result;
        }
        try {
            Set<String> renamed = new LinkedHashSet<>();
            Set<String> localChanged = diffChangedPaths(git, repository, baseId, localId, renamed);
            Set<String> remoteChanged = diffChangedPaths(git, repository, baseId, remoteId, renamed);
            Set<String> both = new LinkedHashSet<>(localChanged);
            both.retainAll(remoteChanged);
            both.removeAll(renamed);
            if (excludePaths != null) {
                both.removeAll(excludePaths);
            }
            for (String path : both) {
                ObjectId localBlob = blobIdAtCommit(repository, localId, path);
                ObjectId remoteBlob = blobIdAtCommit(repository, remoteId, path);
                if (localBlob == null && remoteBlob == null) {
                    // 两侧都删除同一文件：合并结果无差异，无需确认
                    continue;
                }
                if (localBlob != null && localBlob.equals(remoteBlob)) {
                    // 两侧做了完全相同的修改：合并结果无差异，无需确认
                    continue;
                }
                result.add(path);
            }
            Collections.sort(result);
        } catch (Exception e) {
            log.warn("MagicAPI Git 检测自动合并的双边修改文件失败: {}", e.getMessage());
        }
        return result;
    }

    /** 计算 from→to 之间变更的路径集合；重命名/复制涉及的旧路径与新路径记入 renamedOut 并跳过 */
    private Set<String> diffChangedPaths(Git git, Repository repository, ObjectId fromId, ObjectId toId,
                                         Set<String> renamedOut) throws Exception {
        Set<String> changed = new LinkedHashSet<>();
        AbstractTreeIterator oldTree = prepareTreeParser(repository, fromId.name());
        AbstractTreeIterator newTree = prepareTreeParser(repository, toId.name());
        List<DiffEntry> entries = git.diff().setOldTree(oldTree).setNewTree(newTree).call();
        if (entries == null) {
            return changed;
        }
        for (DiffEntry entry : entries) {
            if (entry == null) {
                continue;
            }
            DiffEntry.ChangeType type = entry.getChangeType();
            if (type == DiffEntry.ChangeType.RENAME || type == DiffEntry.ChangeType.COPY) {
                if (!isBlank(entry.getOldPath())) {
                    renamedOut.add(entry.getOldPath());
                }
                if (!isBlank(entry.getNewPath())) {
                    renamedOut.add(entry.getNewPath());
                }
                continue;
            }
            String path = isBlank(entry.getNewPath()) ? entry.getOldPath() : entry.getNewPath();
            if (!isBlank(path)) {
                changed.add(path);
            }
        }
        return changed;
    }

    /** 从遗留的未合并 index 条目（stage 1/2/3）构建冲突数据 */
    private GitMergeConflictException.MergeConflict buildConflictFromUnmergedIndex(Git git, File rootDir) throws Exception {
        Repository repository = git.getRepository();
        GitMergeConflictException.MergeConflict conflict = new GitMergeConflictException.MergeConflict();
        conflict.setRemoteBranch(gitProperties.getBranch());
        ObjectId localId = repository.resolve("HEAD");
        conflict.setLocalCommit(localId == null ? null : localId.name());
        conflict.setRemoteCommit(readMergeHead(repository));
        Map<String, GitMergeConflictException.MergeConflictFile> map = new LinkedHashMap<>();
        DirCache cache = repository.lockDirCache();
        try {
            for (int i = 0; i < cache.getEntryCount(); i++) {
                DirCacheEntry entry = cache.getEntry(i);
                if (entry == null || entry.getStage() == DirCacheEntry.STAGE_0) {
                    continue;
                }
                String path = entry.getPathString();
                GitMergeConflictException.MergeConflictFile file = map.get(path);
                if (file == null) {
                    file = new GitMergeConflictException.MergeConflictFile();
                    file.setPath(path);
                    file.setBaseDeleted(true);
                    file.setLocalDeleted(true);
                    file.setRemoteDeleted(true);
                    map.put(path, file);
                }
                String text = readBlobText(repository, entry.getObjectId());
                if (entry.getStage() == DirCacheEntry.STAGE_1) {
                    file.setBaseDeleted(false);
                    file.setBaseContent(text);
                } else if (entry.getStage() == DirCacheEntry.STAGE_2) {
                    file.setLocalDeleted(false);
                    file.setLocalContent(text);
                } else if (entry.getStage() == DirCacheEntry.STAGE_3) {
                    file.setRemoteDeleted(false);
                    file.setRemoteContent(text);
                }
            }
        } finally {
            cache.unlock();
        }
        for (GitMergeConflictException.MergeConflictFile file : map.values()) {
            String sample = !file.isLocalDeleted() ? file.getLocalContent()
                    : (!file.isRemoteDeleted() ? file.getRemoteContent() : file.getBaseContent());
            fillConflictScriptInfo(file, sample);
            conflict.getFiles().add(file);
        }
        return conflict;
    }

    /** 读取 .git/MERGE_HEAD 记录的远端提交 id（不存在返回 null） */
    private String readMergeHead(Repository repository) {
        try {
            File file = new File(repository.getDirectory(), "MERGE_HEAD");
            if (!file.isFile()) {
                return null;
            }
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line != null && !line.trim().isEmpty()) {
                    return line.trim();
                }
            }
        } catch (Exception e) {
            log.debug("读取 MERGE_HEAD 失败: {}", e.getMessage());
        }
        return null;
    }

    /** 填充冲突文件的接口元数据（脚本解析头部；非脚本仅使用文件名） */
    private void fillConflictScriptInfo(GitMergeConflictException.MergeConflictFile file, String content) {
        boolean script = isScriptPath(file.getPath());
        file.setScript(script);
        ApiInfo api = script && content != null ? MagicGitSyncService.parseApiFile(content) : null;
        if (api != null) {
            file.setEntityId(api.getId());
            file.setName(isBlank(api.getName()) ? baseFileName(file.getPath()) : api.getName());
            file.setMethod(api.getMethod());
            file.setApiPath(api.getPath());
        } else {
            file.setName(baseFileName(file.getPath()));
        }
    }

    /** 读取指定提交中某路径的文本；文件不存在、提交为空或超限时返回 null */
    private String readTextAtCommit(Repository repository, ObjectId commitId, String path) {
        if (commitId == null || path == null) {
            return null;
        }
        RevWalk walk = null;
        TreeWalk treeWalk = null;
        try {
            walk = new RevWalk(repository);
            RevCommit commit = walk.parseCommit(commitId);
            treeWalk = TreeWalk.forPath(repository, path, commit.getTree());
            if (treeWalk == null) {
                return null;
            }
            return readBlobText(repository, treeWalk.getObjectId(0));
        } catch (Exception e) {
            log.debug("读取提交 {} 文件 {} 失败: {}", commitId.name(), path, e.getMessage());
            return null;
        } finally {
            if (treeWalk != null) {
                treeWalk.close();
            }
            if (walk != null) {
                walk.close();
            }
        }
    }

    /** 读取 blob 文本；超限（2MB）或读取失败返回 null */
    private String readBlobText(Repository repository, ObjectId blobId) {
        if (blobId == null) {
            return null;
        }
        try {
            ObjectLoader loader = repository.open(blobId);
            if (loader.getSize() > MAX_LOCAL_CHANGE_BYTES) {
                return null;
            }
            return new String(loader.getBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("读取 Git 对象 {} 失败: {}", blobId.name(), e.getMessage());
            return null;
        }
    }

    /** 当前仓库 HEAD 提交 id（无 HEAD 时返回 null） */
    public String headCommit() {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return null;
        }
        try (Git git = Git.open(rootDir)) {
            ObjectId head = git.getRepository().resolve("HEAD");
            return head == null ? null : head.getName();
        } catch (Exception e) {
            log.debug("读取 Git HEAD 失败: {}", e.getMessage());
            return null;
        }
    }

    /** 本地工作区是否存在未提交的修改（用于 pull 前脏工作区检测） */
    public boolean hasLocalChanges() {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return false;
        }
        try (Git git = Git.open(rootDir)) {
            return !git.status().call().isClean();
        } catch (Exception e) {
            log.warn("MagicAPI Git 检查本地工作区状态失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 远程分支是否有本地尚未包含的新提交（先 fetch 再比较 HEAD 与 origin/branch）。
     * fetch 失败时返回 false，交由后续 pull 流程处理。
     */
    public boolean hasRemoteChanges(String editorUsername) {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return false;
        }
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            git.fetch()
                    .setRemote("origin")
                    .setCredentialsProvider(credentialProvider(editorUsername))
                    .call();
            ObjectId local = git.getRepository().resolve("HEAD");
            ObjectId remote = git.getRepository().resolve("refs/remotes/origin/" + gitProperties.getBranch());
            if (remote == null) {
                return false;
            }
            if (local == null) {
                return true;
            }
            if (local.equals(remote)) {
                return false;
            }
            try (RevWalk walk = new RevWalk(git.getRepository())) {
                RevCommit localCommit = walk.parseCommit(local);
                RevCommit remoteCommit = walk.parseCommit(remote);
                // 远端提交已包含在本地历史中(本地领先)时不算有远程新变更
                return !walk.isMergedInto(remoteCommit, localCommit);
            }
        } catch (Exception e) {
            log.warn("MagicAPI Git fetch 检测远程变更失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 检测远程分支相对本地分支的提交差异（供编辑器拉取按钮蓝色提示使用）。
     * 先 fetch origin，再统计本地落后(behind)/领先(ahead)提交数与变更文件数；
     * fetch 失败时不抛异常，将原因写入 error 字段，避免前端轮询反复报错。
     */
    public RemoteStatus checkRemoteStatus(String editorUsername) {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return RemoteStatus.error("本地 Git 仓库不存在");
        }
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            Repository repository = git.getRepository();
            boolean localChanges = false;
            try {
                localChanges = !git.status().call().isClean();
            } catch (Exception e) {
                log.debug("读取本地工作区状态失败: {}", e.getMessage());
            }
            git.fetch()
                    .setRemote("origin")
                    .setCredentialsProvider(credentialProvider(editorUsername))
                    .call();
            ObjectId local = repository.resolve("HEAD");
            ObjectId remote = repository.resolve("refs/remotes/origin/" + gitProperties.getBranch());
            RemoteStatus status = new RemoteStatus();
            status.setLocalChanges(localChanges);
            if (remote == null) {
                status.setError("未找到远程分支 origin/" + gitProperties.getBranch());
                return status;
            }
            if (local != null && local.equals(remote)) {
                return status;
            }
            try (RevWalk walk = new RevWalk(repository)) {
                RevCommit remoteCommit = walk.parseCommit(remote);
                if (local == null) {
                    status.setBehind(countReachable(walk, remoteCommit, null));
                } else {
                    RevCommit localCommit = walk.parseCommit(local);
                    status.setBehind(countReachable(walk, remoteCommit, localCommit));
                    status.setAhead(countReachable(walk, localCommit, remoteCommit));
                }
            }
            status.setHasRemoteChanges(status.getBehind() > 0);
            if (status.isHasRemoteChanges() && local != null) {
                status.setChangedFiles(countChangedFiles(git, repository, local.getName(), remote.getName()));
            }
            return status;
        } catch (Exception e) {
            log.warn("MagicAPI Git 检测远程变更失败: {}", e.getMessage());
            return RemoteStatus.error(e.getMessage());
        }
    }

    /** 统计从 start 可达、排除 uninteresting 祖先后的提交数 */
    private int countReachable(RevWalk walk, RevCommit start, RevCommit uninteresting) throws Exception {
        walk.reset();
        walk.markStart(start);
        if (uninteresting != null) {
            walk.markUninteresting(uninteresting);
        }
        int count = 0;
        for (RevCommit ignored : walk) {
            count++;
        }
        return count;
    }

    /** 统计两个提交之间变更的文件数（失败时返回 0，不影响主流程） */
    private int countChangedFiles(Git git, Repository repository, String fromCommit, String toCommit) {
        try {
            AbstractTreeIterator oldTree = prepareTreeParser(repository, fromCommit);
            AbstractTreeIterator newTree = prepareTreeParser(repository, toCommit);
            List<DiffEntry> entries = git.diff().setOldTree(oldTree).setNewTree(newTree).call();
            return entries == null ? 0 : entries.size();
        } catch (Exception e) {
            log.debug("统计远程变更文件数失败: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 收集 fromCommit..toCommit 区间内变更的接口脚本文件（仅 api/ 目录下的 .ms 文件）
     */
    public List<ScriptFile> collectChangedScriptFiles(String fromCommit, String toCommit) {
        List<ScriptFile> files = new ArrayList<>();
        File rootDir = resolveRepoDir();
        if (rootDir == null || fromCommit == null || toCommit == null || fromCommit.equals(toCommit)) {
            return files;
        }
        try (Git git = Git.open(rootDir)) {
            Repository repository = git.getRepository();
            AbstractTreeIterator oldTree = prepareTreeParser(repository, fromCommit);
            AbstractTreeIterator newTree = prepareTreeParser(repository, toCommit);
            List<DiffEntry> entries = git.diff().setOldTree(oldTree).setNewTree(newTree).call();
            for (DiffEntry entry : entries) {
                if (entry.getChangeType() == DiffEntry.ChangeType.DELETE) {
                    continue;
                }
                String path = entry.getNewPath();
                if (path == null || !path.startsWith("api/") || !path.endsWith(".ms")) {
                    continue;
                }
                ObjectLoader loader = repository.open(entry.getNewId().toObjectId());
                byte[] bytes = loader.getBytes();
                files.add(new ScriptFile(path, new String(bytes, StandardCharsets.UTF_8)));
            }
        } catch (Exception e) {
            log.warn("MagicAPI Git 收集变更脚本失败: {}", e.getMessage());
        }
        return files;
    }

    private AbstractTreeIterator prepareTreeParser(Repository repository, String objectId) throws Exception {
        RevWalk walk = new RevWalk(repository);
        try {
            RevTree tree = walk.parseTree(ObjectId.fromString(objectId));
            CanonicalTreeParser parser = new CanonicalTreeParser();
            ObjectReader reader = repository.newObjectReader();
            try {
                parser.reset(reader, tree.getId());
            } finally {
                reader.close();
            }
            return parser;
        } finally {
            walk.close();
        }
    }

    /**
     * 提交本地全部变更并推送
     *
     * @param editorUsername 编辑器登录用户名，用于凭证匹配与提交 author 归属，可为 null
     * @param rawMessage     提交说明（原样写入 Git 提交信息；为空时使用默认说明“保存更新”）
     * @return 结果描述
     */
    public String commitAndPush(String editorUsername, String rawMessage) throws Exception {
        return commitAndPush(editorUsername, rawMessage, null);
    }

    /**
     * 提交本地变更并推送。selectedFiles 为 null 时提交全部变更；
     * 否则仅提交并推送指定仓库相对路径，其余本地修改保留在工作区。
     * <p>
     * 提交说明只记录传入的提交备注（为空时使用默认“保存更新”），不额外拼接接口路径、作者等信息；
     * 提交者身份只写入 Git author。
     *
     * @param selectedFiles 勾选的文件路径列表（null 表示全量提交）
     */
    public String commitAndPush(String editorUsername, String rawMessage, List<String> selectedFiles) throws Exception {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法提交");
        }
        CredentialService.ResolvedCredential credential = credentialService.resolve(editorUsername);
        String authorName = resolveAuthorName(editorUsername, credential);
        String finalMessage = resolveCommitMessage(rawMessage);
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            // 旧版本冲突遗留的未完成合并：返回结构化冲突数据交由编辑器冲突面板解决
            GitMergeConflictException.MergeConflict legacy = recoverUnfinishedMerge(git, rootDir, editorUsername);
            if (legacy != null) {
                throw new GitMergeConflictException("检测到未完成的合并冲突，请先解决冲突后再提交", legacy);
            }
            List<String> commitPaths = null;
            if (selectedFiles != null) {
                Status status = git.status().call();
                List<String> normalized = normalizeSelectedFiles(rootDir, status, selectedFiles);
                if (normalized.isEmpty()) {
                    throw new IllegalArgumentException("请至少选择一个本地有变更的文件");
                }
                for (String path : normalized) {
                    if (status.getConflicting().contains(path)) {
                        throw new IllegalStateException("文件存在合并冲突，请先解决冲突后再提交：" + path);
                    }
                    File workFile = new File(rootDir, path);
                    if (workFile.exists()) {
                        git.add().addFilepattern(path).call();
                    } else {
                        // 已删除文件：只暂存删除操作
                        git.add().setUpdate(true).addFilepattern(path).call();
                    }
                }
                Status staged = git.status().call();
                List<String> stagedPaths = new ArrayList<>();
                for (String path : normalized) {
                    if (staged.getAdded().contains(path) || staged.getChanged().contains(path)
                            || staged.getRemoved().contains(path)) {
                        stagedPaths.add(path);
                    }
                }
                if (stagedPaths.isEmpty()) {
                    return "所选文件没有需要提交的变更";
                }
                commitPaths = stagedPaths;
            } else {
                git.add().setUpdate(false).addFilepattern(".").call();
                git.add().setUpdate(true).addFilepattern(".").call();
                Status status = git.status().call();
                if (status.isClean()) {
                    return "没有需要提交的变更";
                }
            }
            CommitCommand commitCommand = git.commit()
                    .setMessage(finalMessage)
                    .setAuthor(new PersonIdent(authorName, authorName + "@magic-api"));
            if (commitPaths != null) {
                // 只提交勾选的文件，未勾选的本地修改保留在工作区
                // JGit 的 setOnly 为单路径累加方法，需逐个加入
                for (String path : commitPaths) {
                    commitCommand.setOnly(path);
                }
            }
            RevCommit newCommit = commitCommand.call();
            // 推送前先拉取合并远程变更，避免非快进推送被拒绝；
            // 与远端更新冲突时安全中止合并（保留本地提交与未提交修改），返回结构化冲突数据由冲突面板解决
            WorkspaceSnapshot snapshot = captureWorkspaceSnapshot(git, rootDir);
            PullResult pullResult;
            PullCommand pull = git.pull().setRemote("origin").setRemoteBranchName(gitProperties.getBranch());
            pull.setCredentialsProvider(credentialProvider(editorUsername));
            try {
                pullResult = pull.call();
            } catch (Exception e) {
                if (isUnfinishedMerge(git.getRepository())) {
                    abortMerge(git, rootDir, snapshot);
                }
                throw new IllegalStateException("已生成本地提交 " + shortId(newCommit)
                        + "，但拉取远程最新代码失败（本地可能仍有未提交修改与其他人的提交冲突），请处理后再推送：" + e.getMessage(), e);
            }
            if (pullResult == null || !pullResult.isSuccessful()) {
                MergeResult mergeResult = pullResult == null ? null : pullResult.getMergeResult();
                if (mergeResult != null && mergeResult.getMergeStatus() == MergeResult.MergeStatus.CONFLICTING) {
                    GitMergeConflictException.MergeConflict conflict = buildMergeConflict(git, rootDir, mergeResult);
                    conflict.setAfterLocalCommit(true);
                    conflict.setCommitMessage(finalMessage);
                    conflict.setMessage("已生成本地提交 " + shortId(newCommit)
                            + "，但与远端更新存在冲突，请在冲突处理面板中解决后推送");
                    abortMerge(git, rootDir, snapshot);
                    throw new GitMergeConflictException(conflict.getMessage(), conflict);
                }
                if (isUnfinishedMerge(git.getRepository())) {
                    abortMerge(git, rootDir, snapshot);
                }
                throw new IllegalStateException("已生成本地提交 " + shortId(newCommit)
                        + "，但提交后拉取远程失败，请手动处理冲突后再推送");
            }
            try {
                git.push().setCredentialsProvider(credentialProvider(editorUsername)).call();
            } catch (Exception e) {
                throw new IllegalStateException("已生成本地提交 " + shortId(newCommit)
                        + "，但推送远程失败，请稍后重试或手动推送：" + e.getMessage(), e);
            }
            log.info("MagicAPI Git 已提交并推送, 提交人: {}, 凭证来源: {}, 说明: {}",
                    authorName, credential.getSource(), finalMessage);
            if (commitPaths != null) {
                return "已提交并推送成功（提交人：" + authorName + "，本次提交 " + commitPaths.size()
                        + " 个文件，其余本地修改保持不变）";
            }
            return "已提交并推送成功（提交人：" + authorName + "）";
        } catch (NoHeadException e) {
            throw new IllegalStateException("仓库尚无任何提交，请先确认远程仓库内容", e);
        }
    }

    /**
     * 解决合并冲突并推送：重新拉取远端最新、再次合并（用给定解决方案覆盖全部冲突路径及双边修改被自动合并、
     * 待用户确认的文件）、生成提交并推送。
     * <ul>
     *   <li>若本地仅比远端多一个未推送提交（如“提交”按钮刚生成本地提交后发生冲突），
     *       按 IDEA 推送被拒后选择 Rebase 的做法，将该提交重放到远端最新提交之上（保留原提交作者与说明），
     *       远端只看到一条提交记录；本地还有更早的未推送提交时保留历史，按 Merge 方式生成标准双父合并提交；</li>
     *   <li>若远端在解决期间又有新提交导致冲突变化，安全中止合并并抛出携带最新冲突数据的
     *       {@link GitMergeConflictException}，由编辑器刷新冲突面板重新解决；</li>
     *   <li>若二次合并已无冲突（远端已包含相同修改），直接生成提交并推送；</li>
     *   <li>推送被拒时若远端又有新提交，自动重新合并重试（最多重试两次）。</li>
     * </ul>
     */
    public String resolveMergeConflict(String editorUsername, String rawMessage,
                                       List<GitMergeConflictException.MergeResolution> resolutions) throws Exception {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法解决冲突");
        }
        CredentialService.ResolvedCredential credential = credentialService.resolve(editorUsername);
        String authorName = resolveAuthorName(editorUsername, credential);
        String finalMessage = resolveCommitMessage(rawMessage);
        Map<String, GitMergeConflictException.MergeResolution> resolutionMap = normalizeResolutions(resolutions);
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            Repository repository = git.getRepository();
            // 旧版本遗留的合并状态：先中止回到本地提交，再按标准流程重新合并并套用解决方案
            if (isUnfinishedMerge(repository)) {
                abortMerge(git, rootDir, null);
            }
            boolean resolutionsApplied = false;
            for (int attempt = 0; attempt < 3; attempt++) {
                git.fetch()
                        .setRemote("origin")
                        .setCredentialsProvider(credentialProvider(editorUsername))
                        .call();
                ObjectId remoteId = repository.resolve("refs/remotes/origin/" + gitProperties.getBranch());
                if (remoteId == null) {
                    throw new IllegalStateException("未找到远程分支 origin/" + gitProperties.getBranch());
                }
                ObjectId headId = repository.resolve("HEAD");
                boolean needMerge = headId == null || !isAncestor(repository, remoteId, headId);
                if (needMerge) {
                    WorkspaceSnapshot snapshot = captureWorkspaceSnapshot(git, rootDir);
                    MergeResult mergeResult;
                    try {
                        mergeResult = git.merge()
                                .include(remoteId)
                                .setStrategy(MergeStrategy.RECURSIVE)
                                .setCommit(false)
                                .call();
                    } catch (Exception e) {
                        if (isUnfinishedMerge(repository)) {
                            abortMerge(git, rootDir, snapshot);
                        }
                        throw new IllegalStateException("合并远端更新失败（可能存在本地未提交修改与其他人的提交冲突），"
                                + "请先处理未提交修改后重试：" + e.getMessage(), e);
                    }
                    MergeResult.MergeStatus mergeStatus = mergeResult.getMergeStatus();
                    if (mergeStatus == MergeResult.MergeStatus.CONFLICTING) {
                        Map<String, int[][]> conflicts = mergeResult.getConflicts();
                        Set<String> conflictPaths = conflicts == null
                                ? new LinkedHashSet<String>() : new LinkedHashSet<String>(conflicts.keySet());
                        // 除文本冲突外，双边都修改但被自动合并（无文本冲突）的文件也必须由用户在面板确认后才能提交
                        Set<String> requiredPaths = new LinkedHashSet<>(conflictPaths);
                        List<String> autoMergedPaths = detectAutoMergedPaths(git, repository, mergeResult.getBase(),
                                headId, remoteId, conflictPaths);
                        requiredPaths.addAll(autoMergedPaths);
                        List<String> missing = resolutionsApplied
                                ? new ArrayList<String>(requiredPaths)
                                : missingResolutions(requiredPaths, resolutionMap);
                        if (!missing.isEmpty()) {
                            // 远端在解决期间又有新提交产生新冲突（或缺少自动合并文件的确认）：中止合并并回传最新数据
                            GitMergeConflictException.MergeConflict newConflict = buildMergeConflict(git, rootDir, mergeResult);
                            newConflict.setCommitMessage(finalMessage);
                            newConflict.setMessage(resolutionsApplied
                                    ? "远端又有新提交，冲突已更新，请按最新内容重新解决"
                                    : "冲突内容已变化，请按最新内容重新解决");
                            abortMerge(git, rootDir, snapshot);
                            throw new GitMergeConflictException(newConflict.getMessage(), newConflict);
                        }
                        applyResolutions(git, rootDir, requiredPaths, resolutionMap);
                        resolutionsApplied = true;
                        Status afterApply = git.status().call();
                        if (afterApply.getConflicting() != null && !afterApply.getConflicting().isEmpty()) {
                            List<String> unresolved = new ArrayList<>(afterApply.getConflicting());
                            abortMerge(git, rootDir, snapshot);
                            throw new IllegalArgumentException("以下文件冲突尚未解决：" + unresolved);
                        }
                        RevCommit mergeCommit = commitResolvedMerge(git, repository, headId, remoteId,
                                finalMessage, authorName);
                        log.info("MagicAPI Git 已解决合并冲突并生成提交, 操作者: {}, 提交: {}, 冲突文件数: {}, 自动合并确认文件数: {}",
                                editorUsername, shortId(mergeCommit), conflictPaths.size(), autoMergedPaths.size());
                    } else if (mergeStatus == MergeResult.MergeStatus.MERGED
                            || mergeStatus == MergeResult.MergeStatus.MERGED_NOT_COMMITTED) {
                        // 二次合并已无冲突：直接生成提交
                        RevCommit mergeCommit = commitResolvedMerge(git, repository, headId, remoteId,
                                finalMessage, authorName);
                        log.info("MagicAPI Git 合并远端更新已无冲突并生成提交, 操作者: {}, 提交: {}",
                                editorUsername, shortId(mergeCommit));
                    } else if (mergeStatus == MergeResult.MergeStatus.ALREADY_UP_TO_DATE
                            || mergeStatus == MergeResult.MergeStatus.FAST_FORWARD
                            || mergeStatus == MergeResult.MergeStatus.FAST_FORWARD_SQUASHED) {
                        // 远端已包含在本地历史中或可直接快进，无需额外提交
                    } else {
                        if (isUnfinishedMerge(repository)) {
                            abortMerge(git, rootDir, snapshot);
                        }
                        throw new IllegalStateException("合并远端更新失败：" + mergeStatus);
                    }
                }
                try {
                    git.push().setCredentialsProvider(credentialProvider(editorUsername)).call();
                    return "已解决冲突并推送成功（提交人：" + authorName + "）";
                } catch (Exception pushError) {
                    // 推送被拒：若远端又有新提交则自动重新合并重试，否则抛出
                    boolean retry = attempt < 2 && remoteAdvanced(git, repository, editorUsername);
                    if (!retry) {
                        throw new IllegalStateException("冲突已解决并已生成本地合并提交，但推送远程失败，请稍后重试："
                                + pushError.getMessage(), pushError);
                    }
                    log.info("MagicAPI Git 推送被拒，远端已有新提交，自动重新合并重试, 操作者: {}", editorUsername);
                }
            }
            throw new IllegalStateException("推送远程多次失败，请稍后重试");
        }
    }

    /** 解析提交 author：开启归属注入时为编辑器登录用户（或默认作者），否则使用 Git 账号名 */
    private String resolveAuthorName(String editorUsername, CredentialService.ResolvedCredential credential) {
        MagicGitSyncProperties.AuthorInject authorInject = syncProperties.getAuthorInject();
        boolean inject = authorInject != null && authorInject.isEnabled();
        if (inject) {
            return isBlank(editorUsername) ? nonEmpty(authorInject.getDefaultAuthor(), "unknown") : editorUsername.trim();
        }
        String gitUsername = credential == null ? null : credential.getGitUsername();
        return isBlank(gitUsername) ? "magic-api" : gitUsername;
    }

    /** 规范化前端提交的冲突解决结果（路径去空白/统一正斜杠并校验路径安全） */
    private Map<String, GitMergeConflictException.MergeResolution> normalizeResolutions(
            List<GitMergeConflictException.MergeResolution> resolutions) {
        Map<String, GitMergeConflictException.MergeResolution> map = new LinkedHashMap<>();
        if (resolutions == null) {
            return map;
        }
        for (GitMergeConflictException.MergeResolution resolution : resolutions) {
            if (resolution == null || resolution.getPath() == null) {
                continue;
            }
            String path = resolution.getPath().trim().replace('\\', '/');
            while (path.startsWith("./")) {
                path = path.substring(2);
            }
            while (path.startsWith("/")) {
                path = path.substring(1);
            }
            if (path.isEmpty()) {
                continue;
            }
            if (path.indexOf('\0') >= 0 || path.equals("..") || path.startsWith("../")
                    || path.contains("/../") || path.endsWith("/..")) {
                throw new IllegalArgumentException("非法的文件路径：" + resolution.getPath());
            }
            resolution.setPath(path);
            map.put(path, resolution);
        }
        return map;
    }

    /** 返回待处理路径（文本冲突 + 自动合并待确认）中尚未提供解决方案的路径列表 */
    private List<String> missingResolutions(Set<String> requiredPaths,
                                            Map<String, GitMergeConflictException.MergeResolution> resolutionMap) {
        List<String> missing = new ArrayList<>();
        for (String path : requiredPaths) {
            if (!resolutionMap.containsKey(path)) {
                missing.add(path);
            }
        }
        return missing;
    }

    /** 把解决方案应用到工作区并暂存（内容写入 + git add；删除用 git rm）；paths 含文本冲突路径与自动合并待确认路径 */
    private void applyResolutions(Git git, File rootDir, Set<String> paths,
                                  Map<String, GitMergeConflictException.MergeResolution> resolutionMap) throws Exception {
        String rootCanonical = rootDir.getCanonicalPath();
        String rootPrefix = rootCanonical.endsWith(File.separator) ? rootCanonical : rootCanonical + File.separator;
        for (String path : paths) {
            GitMergeConflictException.MergeResolution resolution = resolutionMap.get(path);
            if (resolution == null) {
                continue;
            }
            File workFile = new File(rootDir, path);
            if (!workFile.getCanonicalPath().startsWith(rootPrefix)) {
                throw new IllegalArgumentException("文件路径超出仓库范围：" + path);
            }
            if (resolution.isDeleted()) {
                if (workFile.exists()) {
                    git.rm().addFilepattern(path).call();
                } else {
                    // 工作区文件已不存在：仅从暂存区移除冲突条目
                    git.rm().setCached(true).addFilepattern(path).call();
                }
            } else {
                if (workFile.getParentFile() != null && !workFile.getParentFile().exists()) {
                    workFile.getParentFile().mkdirs();
                }
                Files.write(workFile.toPath(), resolution.getContent().getBytes(StandardCharsets.UTF_8));
                git.add().addFilepattern(path).call();
            }
        }
    }

    /** 生成合并提交（合并进行中 commit 会生成双父 merge commit） */
    private RevCommit commitMerge(Git git, String message, String authorName) throws Exception {
        return git.commit()
                .setMessage(message)
                .setAuthor(new PersonIdent(authorName, authorName + "@magic-api"))
                .call();
    }

    /** IDEA/Git 标准的合并提交说明：Merge remote-tracking branch 'origin/分支名' */
    private String standardMergeMessage() {
        return "Merge remote-tracking branch 'origin/" + nonEmpty(gitProperties.getBranch(), "master") + "'";
    }

    /**
     * 生成冲突解决后的提交（仿照 IDEA 推送被拒时的两种更新方式）：
     * <ul>
     *   <li>Rebase：本地仅比远端多一个未推送提交时（如“提交”按钮刚生成本地提交后发生冲突），
     *       把该提交重放到远端最新提交之上，保留原提交作者、作者时间与提交说明，
     *       生成基于远端的单父提交，远端只新增一条提交记录；</li>
     *   <li>Merge：本地还有更早的未推送提交时保留原提交历史，生成标准双父合并提交。</li>
     * </ul>
     */
    private RevCommit commitResolvedMerge(Git git, Repository repository, ObjectId headId, ObjectId remoteId,
                                          String message, String authorName) throws Exception {
        if (canRebaseOntoSingleCommit(repository, headId, remoteId)) {
            return rebaseOntoRemote(git, repository, headId, remoteId, message, authorName);
        }
        return commitMerge(git, standardMergeMessage(), authorName);
    }

    /** HEAD 是否仅比远端多一个未推送提交（可整体重放到远端之上）：HEAD 只有一个父提交且该父提交已包含在远端历史中 */
    private boolean canRebaseOntoSingleCommit(Repository repository, ObjectId headId, ObjectId remoteId) {
        if (headId == null || remoteId == null) {
            return false;
        }
        try {
            ObjectId currentHead = repository.resolve("HEAD");
            if (currentHead == null || !headId.equals(currentHead)) {
                return false;
            }
            RevWalk walk = new RevWalk(repository);
            try {
                RevCommit head = walk.parseCommit(headId);
                if (head.getParentCount() != 1) {
                    return false;
                }
                RevCommit remote = walk.parseCommit(remoteId);
                return walk.isMergedInto(walk.parseCommit(head.getParent(0)), remote);
            } finally {
                walk.close();
            }
        } catch (Exception e) {
            log.debug("判断本地提交是否可重放到远端之上失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 将本地唯一未推送提交重放到远端提交之上（等价于 IDEA 推送被拒后选择 Rebase / git pull --rebase）：
     * 当前暂存区与工作区已是合并并套用解决方案后的结果；清理合并状态文件并把本地分支指向远端提交后，
     * 以原提交的作者、作者时间与提交说明提交暂存区，得到以远端提交为父、内容为合并结果的单父提交。
     */
    private RevCommit rebaseOntoRemote(Git git, Repository repository, ObjectId headId, ObjectId remoteId,
                                       String fallbackMessage, String authorName) throws Exception {
        String branch = repository.getFullBranch();
        RevCommit head;
        RevWalk walk = new RevWalk(repository);
        try {
            head = walk.parseCommit(headId);
        } finally {
            walk.close();
        }
        if (branch == null || !branch.startsWith(Constants.R_HEADS)) {
            // 非本地分支（游离 HEAD）无法重指分支，退回双父合并提交
            return commitMerge(git, standardMergeMessage(), authorName);
        }
        String message = head.getFullMessage();
        if (message == null || message.trim().isEmpty()) {
            message = fallbackMessage;
        }
        File gitDir = repository.getDirectory();
        deleteQuietly(new File(gitDir, "MERGE_HEAD"));
        deleteQuietly(new File(gitDir, "MERGE_MSG"));
        deleteQuietly(new File(gitDir, "MERGE_MODE"));
        RefUpdate refUpdate = repository.updateRef(branch);
        refUpdate.setNewObjectId(remoteId);
        refUpdate.setForceUpdate(true);
        RefUpdate.Result result = refUpdate.update();
        if (result != RefUpdate.Result.FAST_FORWARD && result != RefUpdate.Result.FORCED
                && result != RefUpdate.Result.NO_CHANGE && result != RefUpdate.Result.NEW) {
            throw new IllegalStateException("重放本地提交失败：无法将本地分支指向远端提交（" + result + "）");
        }
        return git.commit()
                .setMessage(message)
                .setAuthor(head.getAuthorIdent())
                .call();
    }

    /** ancestor 是否已包含在 descendant 的历史中 */
    private boolean isAncestor(Repository repository, ObjectId ancestor, ObjectId descendant) {
        if (ancestor == null || descendant == null) {
            return false;
        }
        if (ancestor.equals(descendant)) {
            return true;
        }
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit ancestorCommit = walk.parseCommit(ancestor);
            RevCommit descendantCommit = walk.parseCommit(descendant);
            return walk.isMergedInto(ancestorCommit, descendantCommit);
        } catch (Exception e) {
            log.debug("判断提交祖先关系失败: {}", e.getMessage());
            return false;
        }
    }

    /** 推送被拒后重新 fetch，判断远端是否有本地尚未包含的新提交 */
    private boolean remoteAdvanced(Git git, Repository repository, String editorUsername) {
        try {
            git.fetch().setRemote("origin").setCredentialsProvider(credentialProvider(editorUsername)).call();
            ObjectId remoteId = repository.resolve("refs/remotes/origin/" + gitProperties.getBranch());
            ObjectId headId = repository.resolve("HEAD");
            return remoteId != null && !isAncestor(repository, remoteId, headId);
        } catch (Exception e) {
            log.debug("推送被拒后检测远端变更失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 补推本地滞留的未推送提交（如冲突合并提交推送时因网络/认证失败遗留）：
     * fetch 后若本地严格领先远端（远端是 HEAD 的祖先）且无未完成合并，则直接 push；
     * 本地落后或与远端分叉时不处理，交由拉取/冲突流程。
     *
     * @return true 表示本次成功推送了滞留提交；false 表示没有可补推的提交
     */
    public boolean pushPendingCommits(String editorUsername) throws Exception {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            return false;
        }
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            Repository repository = git.getRepository();
            if (isUnfinishedMerge(repository)) {
                return false;
            }
            git.fetch().setRemote("origin").setCredentialsProvider(credentialProvider(editorUsername)).call();
            ObjectId remoteId = repository.resolve("refs/remotes/origin/" + gitProperties.getBranch());
            ObjectId headId = repository.resolve("HEAD");
            if (remoteId == null || headId == null || remoteId.equals(headId)) {
                return false;
            }
            if (!isAncestor(repository, remoteId, headId)) {
                // 本地落后或与远端分叉：不自动处理，交由拉取合并/冲突面板流程
                return false;
            }
            git.push().setCredentialsProvider(credentialProvider(editorUsername)).call();
            String name = headId.name();
            log.info("MagicAPI Git 已补推本地滞留提交, 操作者: {}, 提交: {}",
                    editorUsername, name.length() > 7 ? name.substring(0, 7) : name);
            return true;
        }
    }

    /**
     * 读取本地工作区未提交的变更文件列表（提交弹窗展示本地修改）。
     * 变更类型：ADD 新增 / MODIFY 修改 / DELETE 删除 / CONFLICT 冲突；
     * 实体类型：api 接口 / function 函数 / task 任务 / group 分组（group.json）/ other 其他；
     * api、function、task 目录下的 .ms 文件解析文件头得到接口/函数信息，group.json 解析为分组信息。
     */
    public List<LocalChange> localChanges() {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法读取本地修改");
        }
        List<LocalChange> list = new ArrayList<>();
        try (Git git = Git.open(rootDir)) {
            Status status = git.status().call();
            Map<String, String> changed = collectChangedMap(status);
            Repository repository = git.getRepository();
            for (Map.Entry<String, String> entry : changed.entrySet()) {
                list.add(buildLocalChange(repository, rootDir, entry.getKey(), entry.getValue()));
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("读取本地修改失败：" + e.getMessage(), e);
        }
        Collections.sort(list, new Comparator<LocalChange>() {
            @Override
            public int compare(LocalChange a, LocalChange b) {
                int typeCompare = entityTypeOrder(a.getEntityType()) - entityTypeOrder(b.getEntityType());
                if (typeCompare != 0) {
                    return typeCompare;
                }
                return a.getPath().compareTo(b.getPath());
            }
        });
        return list;
    }

    /** 提交列表排序：接口 → 函数 → 任务 → 分组 → 其他 */
    private int entityTypeOrder(String entityType) {
        if ("api".equals(entityType)) {
            return 0;
        }
        if ("function".equals(entityType)) {
            return 1;
        }
        if ("task".equals(entityType)) {
            return 2;
        }
        if ("group".equals(entityType)) {
            return 3;
        }
        return 4;
    }

    private Map<String, String> collectChangedMap(Status status) {
        Map<String, String> changed = new LinkedHashMap<>();
        putIfAbsent(changed, status.getConflicting(), "CONFLICT");
        putIfAbsent(changed, status.getUntracked(), "ADD");
        putIfAbsent(changed, status.getAdded(), "ADD");
        putIfAbsent(changed, status.getMissing(), "DELETE");
        putIfAbsent(changed, status.getRemoved(), "DELETE");
        putIfAbsent(changed, status.getModified(), "MODIFY");
        putIfAbsent(changed, status.getChanged(), "MODIFY");
        return changed;
    }

    /**
     * 读取本地工作区某变更文件相对 HEAD 的内容（提交弹窗点击文件查看修改内容）。
     * oldContent 为 HEAD 中的内容（新增文件为空字符串），
     * newContent 为工作区内容（删除文件为空字符串）；超过 2MB 时 tooLarge=true 不返回内容。
     */
    public LocalDiff localDiff(String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            throw new IllegalArgumentException("文件路径不能为空");
        }
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法读取修改内容");
        }
        String path = rawPath.trim().replace('\\', '/');
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.isEmpty()) {
            throw new IllegalArgumentException("文件路径不能为空");
        }
        if (path.indexOf('\0') >= 0 || path.equals("..") || path.startsWith("../")
                || path.contains("/../") || path.endsWith("/..")) {
            throw new IllegalArgumentException("非法的文件路径：" + rawPath);
        }
        try (Git git = Git.open(rootDir)) {
            Status status = git.status().call();
            Map<String, String> changed = collectChangedMap(status);
            String type = changed.get(path);
            if (type == null) {
                throw new IllegalArgumentException("该文件当前没有未提交的本地修改：" + rawPath);
            }
            String rootCanonical = rootDir.getCanonicalPath();
            String rootPrefix = rootCanonical.endsWith(File.separator) ? rootCanonical : rootCanonical + File.separator;
            File workFile = new File(rootDir, path);
            if (!workFile.getCanonicalPath().startsWith(rootPrefix)) {
                throw new IllegalArgumentException("文件路径超出仓库范围：" + rawPath);
            }
            boolean[] headTooLarge = new boolean[1];
            String oldContent = readHeadText(git.getRepository(), path, headTooLarge);
            String newContent = "";
            boolean tooLarge = headTooLarge[0];
            if (workFile.isFile()) {
                if (workFile.length() > MAX_LOCAL_CHANGE_BYTES) {
                    tooLarge = true;
                } else {
                    try {
                        newContent = new String(Files.readAllBytes(workFile.toPath()), StandardCharsets.UTF_8);
                    } catch (Exception e) {
                        throw new IllegalStateException("读取本地文件失败：" + e.getMessage(), e);
                    }
                }
            }
            LocalDiff diff = new LocalDiff();
            diff.setPath(path);
            diff.setChangeType(type);
            diff.setChangeLabel(changeLabel(type));
            diff.setOldContent(tooLarge ? "" : oldContent);
            diff.setNewContent(tooLarge ? "" : newContent);
            diff.setTooLarge(tooLarge);
            return diff;
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("读取修改内容失败：" + e.getMessage(), e);
        }
    }

    /** 读取 HEAD 中指定路径的文本；文件不存在/无 HEAD 返回空字符串，超限时置 tooLarge[0] */
    private String readHeadText(Repository repository, String path, boolean[] tooLarge) {
        RevWalk walk = null;
        TreeWalk treeWalk = null;
        try {
            ObjectId head = repository.resolve("HEAD");
            if (head == null) {
                return "";
            }
            walk = new RevWalk(repository);
            treeWalk = TreeWalk.forPath(repository, path, walk.parseCommit(head).getTree());
            if (treeWalk == null) {
                return "";
            }
            ObjectId blobId = treeWalk.getObjectId(0);
            if (blobId == null) {
                return "";
            }
            ObjectLoader loader = repository.open(blobId);
            if (loader.getSize() > MAX_LOCAL_CHANGE_BYTES) {
                if (tooLarge != null) {
                    tooLarge[0] = true;
                }
                return "";
            }
            return new String(loader.getBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("读取 HEAD 文件内容失败 {}: {}", path, e.getMessage());
            return "";
        } finally {
            if (treeWalk != null) {
                treeWalk.close();
            }
            if (walk != null) {
                walk.close();
            }
        }
    }

    private void putIfAbsent(Map<String, String> changed, Set<String> paths, String type) {
        if (paths == null) {
            return;
        }
        for (String path : paths) {
            if (path != null && !changed.containsKey(path)) {
                changed.put(path, type);
            }
        }
    }

    private LocalChange buildLocalChange(Repository repository, File rootDir, String path, String type) {
        LocalChange change = new LocalChange();
        change.setPath(path);
        change.setChangeType(type);
        change.setChangeLabel(changeLabel(type));
        boolean script = isScriptPath(path);
        change.setScript(script);
        String entityType = entityTypeOf(path);
        change.setEntityType(entityType);
        change.setEntityTypeLabel(entityTypeLabel(entityType));
        String content = readLocalContent(repository, rootDir, path, type);
        if (script) {
            ApiInfo api = content == null ? null : MagicGitSyncService.parseApiFile(content);
            if (api != null) {
                change.setEntityId(api.getId());
                change.setName(isBlank(api.getName()) ? baseFileName(path) : api.getName());
                change.setApiPath(api.getPath());
                change.setMethod(api.getMethod());
                change.setUpdateBy(ownerOf(api.getUpdateBy(), api.getCreateBy()));
            } else {
                change.setName(baseFileName(path));
            }
        } else if ("group".equals(entityType)) {
            // 分组文件 group.json 为纯 JSON 分组定义：只取分组名与归属人，不当作接口解析（避免显示假的 GET 方法）
            Map<?, ?> group = parseGroupContent(content);
            if (group != null) {
                change.setEntityId(groupText(group.get("id")));
                String groupName = groupText(group.get("name"));
                change.setName(isBlank(groupName) ? parentFolderName(path) : groupName);
                change.setUpdateBy(ownerOf(groupText(group.get("updateBy")), groupText(group.get("createBy"))));
            } else {
                change.setName(parentFolderName(path));
            }
        } else {
            change.setName(baseFileName(path));
        }
        return change;
    }

    /** 实体类型：api 接口 / function 函数 / task 任务 / group 分组（group.json）/ other 其他 */
    private String entityTypeOf(String path) {
        if (path == null) {
            return "other";
        }
        String lower = path.toLowerCase();
        if (lower.endsWith(".ms")) {
            if (lower.startsWith("api/")) {
                return "api";
            }
            if (lower.startsWith("function/")) {
                return "function";
            }
            if (lower.startsWith("task/")) {
                return "task";
            }
        }
        if (isGroupFile(path)) {
            return "group";
        }
        return "other";
    }

    private String entityTypeLabel(String entityType) {
        if ("api".equals(entityType)) {
            return "接口";
        }
        if ("function".equals(entityType)) {
            return "函数";
        }
        if ("task".equals(entityType)) {
            return "任务";
        }
        if ("group".equals(entityType)) {
            return "分组";
        }
        return "其他";
    }

    /** 是否为分组定义文件（magic-api 各分组目录下的 group.json） */
    private boolean isGroupFile(String path) {
        return path != null && "group.json".equalsIgnoreCase(baseFileName(path));
    }

    /** 解析 group.json 分组文件内容为 JSON 对象，解析失败返回 null */
    private Map<?, ?> parseGroupContent(String content) {
        if (content == null || content.trim().isEmpty()) {
            return null;
        }
        try {
            Object value = JsonUtils.readValue(content, Map.class);
            return value instanceof Map ? (Map<?, ?>) value : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String groupText(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 归属人：优先最后修改者 updateBy，为空时回退创建者 createBy（分组文件保存时只写入 createBy） */
    private String ownerOf(String updateBy, String createBy) {
        if (!isBlank(updateBy)) {
            return updateBy;
        }
        return isBlank(createBy) ? null : createBy;
    }

    /** 上级目录名（如 api/dk0/group.json → dk0），分组名缺失时兜底 */
    private String parentFolderName(String path) {
        if (path == null) {
            return "";
        }
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        if (slash <= 0) {
            return normalized;
        }
        String parent = normalized.substring(0, slash);
        int prev = parent.lastIndexOf('/');
        return prev >= 0 ? parent.substring(prev + 1) : parent;
    }

    private String readLocalContent(Repository repository, File rootDir, String path, String type) {
        File file = new File(rootDir, path);
        if (file.isFile()) {
            if (file.length() > MAX_LOCAL_CHANGE_BYTES) {
                return null;
            }
            try {
                return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.debug("读取本地变更文件失败 {}: {}", path, e.getMessage());
                return null;
            }
        }
        if (!"DELETE".equals(type)) {
            return null;
        }
        // 已删除文件从 HEAD 读取旧内容，用于解析原接口信息
        String headText = readHeadText(repository, path, null);
        return headText.isEmpty() ? null : headText;
    }

    private boolean isScriptPath(String path) {
        if (path == null || !path.toLowerCase().endsWith(".ms")) {
            return false;
        }
        String lower = path.toLowerCase();
        return lower.startsWith("api/") || lower.startsWith("function/") || lower.startsWith("task/");
    }

    private String baseFileName(String path) {
        String name = path == null ? "" : path;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.toLowerCase().endsWith(".ms")) {
            name = name.substring(0, name.length() - 3);
        }
        return name;
    }

    private String changeLabel(String type) {
        if ("ADD".equals(type)) {
            return "新增";
        }
        if ("DELETE".equals(type)) {
            return "删除";
        }
        if ("CONFLICT".equals(type)) {
            return "冲突";
        }
        return "修改";
    }

    /**
     * 校验并规范化前端勾选的文件路径：只接受当前 Status 中确实存在变更的仓库相对路径，
     * 拒绝包含 ".."、NUL 或越出仓库目录的路径。
     */
    private List<String> normalizeSelectedFiles(File rootDir, Status status, List<String> selectedFiles) {
        Set<String> changed = new LinkedHashSet<>();
        addAll(changed, status.getConflicting());
        addAll(changed, status.getUntracked());
        addAll(changed, status.getAdded());
        addAll(changed, status.getMissing());
        addAll(changed, status.getRemoved());
        addAll(changed, status.getModified());
        addAll(changed, status.getChanged());
        Set<String> result = new LinkedHashSet<>();
        String rootCanonical;
        try {
            rootCanonical = rootDir.getCanonicalPath();
        } catch (Exception e) {
            throw new IllegalStateException("无法解析本地仓库目录：" + e.getMessage(), e);
        }
        String rootPrefix = rootCanonical.endsWith(File.separator) ? rootCanonical : rootCanonical + File.separator;
        for (String raw : selectedFiles) {
            if (raw == null) {
                continue;
            }
            String path = raw.trim().replace('\\', '/');
            while (path.startsWith("./")) {
                path = path.substring(2);
            }
            while (path.startsWith("/")) {
                path = path.substring(1);
            }
            if (path.isEmpty()) {
                continue;
            }
            if (path.indexOf('\0') >= 0 || path.equals("..") || path.startsWith("../")
                    || path.contains("/../") || path.endsWith("/..")) {
                throw new IllegalArgumentException("非法的文件路径：" + raw);
            }
            if (!changed.contains(path)) {
                continue;
            }
            try {
                File file = new File(rootDir, path);
                String canonical = file.getCanonicalPath();
                if (!canonical.startsWith(rootPrefix)) {
                    throw new IllegalArgumentException("文件路径超出仓库范围：" + raw);
                }
                if (file.isDirectory()) {
                    continue;
                }
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("无法校验文件路径：" + raw);
            }
            result.add(path);
        }
        return new ArrayList<>(result);
    }

    private void addAll(Set<String> target, Set<String> source) {
        if (source != null) {
            target.addAll(source);
        }
    }

    private String shortId(RevCommit commit) {
        String name = commit == null ? "" : commit.getName();
        return name.length() > 7 ? name.substring(0, 7) : name;
    }

    /**
     * 解析提交说明：只记录传入的提交备注，为空时使用默认说明“保存更新”
     */
    private String resolveCommitMessage(String rawMessage) {
        String raw = rawMessage == null ? "" : rawMessage.trim();
        return raw.isEmpty() ? "保存更新" : raw;
    }

    /**
     * 解析当前请求对应的编辑器登录用户名（通过 Magic-Token 请求头），解析不到返回 null
     */
    public String currentEditorUsername() {
        try {
            MagicHttpServletRequest request = RequestContext.getHttpServletRequest();
            if (request == null) {
                return null;
            }
            String token = request.getHeader(TOKEN_HEADER);
            if (token == null || token.isEmpty()) {
                return null;
            }
            MagicUser user = authorizationInterceptor.getUserByToken(token);
            return user == null ? null : user.getUsername();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 按编辑器登录用户名构建拉取/推送凭证：
     * 数据库凭证启用时优先使用个人账号，未命中/禁用/无效时使用默认用户（admin）的数据库凭证；
     * 数据库凭证关闭时回退全局账号（magic-api.resource.git）
     */
    public CredentialsProvider credentialProvider(String editorUsername) {
        CredentialService.ResolvedCredential credential = credentialService.resolve(editorUsername);
        return new UsernamePasswordCredentialsProvider(credential.getGitUsername(), credential.getGitPassword());
    }

    /**
     * 默认凭证（克隆仓库 / 启动拉取等无编辑器用户的场景）：
     * 数据库凭证启用时使用默认用户（admin）在凭证表中的 Git 配置；
     * 数据库凭证关闭时回退 magic-api.resource.git 全局账号
     */
    public CredentialsProvider globalCredential() {
        return credentialProvider(null);
    }

    /**
     * 若配置了 remote-url 且与当前 origin 不一致，自动改写远程地址，
     * 使开发者无需手工修改本地克隆仓库
     */
    public void applyRemoteUrl(Git git) throws Exception {
        String remoteUrl = syncProperties.getRemoteUrl();
        if (remoteUrl == null || remoteUrl.trim().isEmpty()) {
            return;
        }
        remoteUrl = remoteUrl.trim();
        StoredConfig config = git.getRepository().getConfig();
        String current = config.getString("remote", "origin", "url");
        if (!remoteUrl.equals(current)) {
            config.setString("remote", "origin", "url", remoteUrl);
            config.save();
            log.info("MagicAPI Git 已将 origin 远程地址由 {} 切换为 {}", current, remoteUrl);
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private String nonEmpty(String value, String defaultValue) {
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }

    /** 本地工作区未提交的变更文件（提交弹窗勾选列表项） */
    public static final class LocalChange {

        /** 仓库相对路径（正斜杠） */
        private String path;

        /** 变更类型：ADD / MODIFY / DELETE / CONFLICT */
        private String changeType;

        /** 变更类型中文标签 */
        private String changeLabel;

        /** 是否为 api/function/task 下的 .ms 脚本文件 */
        private boolean script;

        /** 实体类型：api 接口 / function 函数 / task 任务 / group 分组 / other 其他 */
        private String entityType;

        /** 实体类型中文标签：接口 / 函数 / 任务 / 分组 / 其他 */
        private String entityTypeLabel;

        /** 脚本文件头中的实体 id */
        private String entityId;

        /** 接口/函数名称（脚本解析得到；非脚本为文件名） */
        private String name;

        /** 接口路径（脚本解析得到） */
        private String apiPath;

        /** 请求方法（脚本解析得到） */
        private String method;

        /** 归属人：优先文件头 updateBy（最后编辑者），为空时回退 createBy（创建者），提交弹窗据此默认勾选当前账号的文件 */
        private String updateBy;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getChangeType() {
            return changeType;
        }

        public void setChangeType(String changeType) {
            this.changeType = changeType;
        }

        public String getChangeLabel() {
            return changeLabel;
        }

        public void setChangeLabel(String changeLabel) {
            this.changeLabel = changeLabel;
        }

        public boolean isScript() {
            return script;
        }

        public void setScript(boolean script) {
            this.script = script;
        }

        public String getEntityType() {
            return entityType;
        }

        public void setEntityType(String entityType) {
            this.entityType = entityType;
        }

        public String getEntityTypeLabel() {
            return entityTypeLabel;
        }

        public void setEntityTypeLabel(String entityTypeLabel) {
            this.entityTypeLabel = entityTypeLabel;
        }

        public String getEntityId() {
            return entityId;
        }

        public void setEntityId(String entityId) {
            this.entityId = entityId;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getApiPath() {
            return apiPath;
        }

        public void setApiPath(String apiPath) {
            this.apiPath = apiPath;
        }

        public String getMethod() {
            return method;
        }

        public void setMethod(String method) {
            this.method = method;
        }

        public String getUpdateBy() {
            return updateBy;
        }

        public void setUpdateBy(String updateBy) {
            this.updateBy = updateBy;
        }
    }

    /** 本地变更文件的内容差异（提交弹窗点击文件查看修改内容） */
    public static final class LocalDiff {

        /** 仓库相对路径（正斜杠） */
        private String path;

        /** 变更类型：ADD / MODIFY / DELETE / CONFLICT */
        private String changeType;

        /** 变更类型中文标签 */
        private String changeLabel;

        /** HEAD 中的文件内容（新增文件为空字符串） */
        private String oldContent;

        /** 工作区文件内容（删除文件为空字符串） */
        private String newContent;

        /** 内容超过大小限制时为 true（此时不返回内容） */
        private boolean tooLarge;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getChangeType() {
            return changeType;
        }

        public void setChangeType(String changeType) {
            this.changeType = changeType;
        }

        public String getChangeLabel() {
            return changeLabel;
        }

        public void setChangeLabel(String changeLabel) {
            this.changeLabel = changeLabel;
        }

        public String getOldContent() {
            return oldContent;
        }

        public void setOldContent(String oldContent) {
            this.oldContent = oldContent;
        }

        public String getNewContent() {
            return newContent;
        }

        public void setNewContent(String newContent) {
            this.newContent = newContent;
        }

        public boolean isTooLarge() {
            return tooLarge;
        }

        public void setTooLarge(boolean tooLarge) {
            this.tooLarge = tooLarge;
        }
    }

    /** 远程分支差异检测结果 */
    public static final class RemoteStatus {

        /** 远程是否有本地尚未包含的新提交 */
        private boolean hasRemoteChanges;

        /** 本地落后远程的提交数 */
        private int behind;

        /** 本地领先远程的提交数 */
        private int ahead;

        /** 领先区间内变更的文件数 */
        private int changedFiles;

        /** 本地工作区是否有未提交修改 */
        private boolean localChanges;

        /** 检测失败原因（null 表示正常） */
        private String error;

        public static RemoteStatus error(String message) {
            RemoteStatus status = new RemoteStatus();
            status.error = message;
            return status;
        }

        public boolean isHasRemoteChanges() {
            return hasRemoteChanges;
        }

        public void setHasRemoteChanges(boolean hasRemoteChanges) {
            this.hasRemoteChanges = hasRemoteChanges;
        }

        public int getBehind() {
            return behind;
        }

        public void setBehind(int behind) {
            this.behind = behind;
        }

        public int getAhead() {
            return ahead;
        }

        public void setAhead(int ahead) {
            this.ahead = ahead;
        }

        public int getChangedFiles() {
            return changedFiles;
        }

        public void setChangedFiles(int changedFiles) {
            this.changedFiles = changedFiles;
        }

        public boolean isLocalChanges() {
            return localChanges;
        }

        public void setLocalChanges(boolean localChanges) {
            this.localChanges = localChanges;
        }

        public String getError() {
            return error;
        }

        public void setError(String error) {
            this.error = error;
        }
    }

    /** 变更的脚本文件 */
    public static final class ScriptFile {

        private final String path;

        private final String content;

        public ScriptFile(String path, String content) {
            this.path = path;
            this.content = content;
        }

        public String getPath() {
            return path;
        }

        public String getContent() {
            return content;
        }
    }
}
