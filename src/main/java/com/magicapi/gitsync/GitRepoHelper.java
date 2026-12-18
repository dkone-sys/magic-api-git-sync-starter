package com.magicapi.gitsync;

import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullCommand;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.NoHeadException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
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
     * 执行一次 git pull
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
            ObjectId before = git.getRepository().resolve("HEAD");
            PullCommand pull = git.pull()
                    .setRemote("origin")
                    .setRemoteBranchName(gitProperties.getBranch());
            pull.setCredentialsProvider(credentialProvider(editorUsername));
            PullResult result = pull.call();
            if (!result.isSuccessful()) {
                log.warn("MagicAPI Git 拉取未成功");
                return false;
            }
            ObjectId after = git.getRepository().resolve("HEAD");
            return before == null || !before.equals(after);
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
        String gitUsername = credential.getGitUsername();
        MagicGitSyncProperties.AuthorInject authorInject = syncProperties.getAuthorInject();
        boolean inject = authorInject != null && authorInject.isEnabled();
        String authorName;
        if (inject) {
            authorName = isBlank(editorUsername) ? nonEmpty(authorInject.getDefaultAuthor(), "unknown") : editorUsername.trim();
        } else {
            authorName = isBlank(gitUsername) ? "magic-api" : gitUsername;
        }
        String finalMessage = resolveCommitMessage(rawMessage);
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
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
            // 推送前先拉取合并远程变更，避免非快进推送被拒绝
            PullCommand pull = git.pull().setRemote("origin").setRemoteBranchName(gitProperties.getBranch());
            pull.setCredentialsProvider(credentialProvider(editorUsername));
            boolean pulled;
            try {
                pulled = pull.call().isSuccessful();
            } catch (Exception e) {
                throw new IllegalStateException("已生成本地提交 " + shortId(newCommit)
                        + "，但拉取远程最新代码失败（本地可能仍有未提交修改与其他人的提交冲突），请处理后再推送：" + e.getMessage(), e);
            }
            if (!pulled) {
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
     * 读取本地工作区未提交的变更文件列表（提交弹窗展示本地修改的接口）。
     * 变更类型：ADD 新增 / MODIFY 修改 / DELETE 删除 / CONFLICT 冲突；
     * api、function、task 目录下的 .ms 文件会解析文件头得到接口/函数信息。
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
                if (a.isScript() != b.isScript()) {
                    return a.isScript() ? -1 : 1;
                }
                return a.getPath().compareTo(b.getPath());
            }
        });
        return list;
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
        String content = readLocalContent(repository, rootDir, path, type);
        ApiInfo api = content == null ? null : MagicGitSyncService.parseApiFile(content);
        if (api != null) {
            change.setEntityId(api.getId());
            change.setName(isBlank(api.getName()) ? baseFileName(path) : api.getName());
            change.setApiPath(api.getPath());
            change.setMethod(api.getMethod());
        } else {
            change.setName(baseFileName(path));
        }
        return change;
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

        /** 脚本文件头中的实体 id */
        private String entityId;

        /** 接口/函数名称（脚本解析得到；非脚本为文件名） */
        private String name;

        /** 接口路径（脚本解析得到） */
        private String apiPath;

        /** 请求方法（脚本解析得到） */
        private String method;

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
