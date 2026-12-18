package com.magicapi.gitsync;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LogCommand;
import org.eclipse.jgit.api.PullCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.ssssssss.magicapi.core.model.MagicEntity;
import org.ssssssss.magicapi.core.service.MagicResourceService;
import org.ssssssss.magicapi.git.MagicGitProperties;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 代码历史与回退服务（基于 Git 提交，不新增任何数据库表）
 * <p>
 * 设计取舍：每个版本的接口脚本已经完整保存在 Git 提交历史里（blob 内容寻址 + 增量压缩），
 * 再单独建表把每次修改的脚本全文存一份属于重复存储，且会与 Git 产生双写不一致、
 * 拖慢保存链路（保存时还要写库）并带来清理/归档压力。因此本功能完全基于提交历史实现：
 * <ul>
 *   <li>提交列表：{@link #listCommits}（支持按接口文件过滤、关键词筛选、分页）</li>
 *   <li>提交详情：{@link #commitDetail}（变更文件列表 + 指定文件在该提交前后的内容）</li>
 *   <li>版本回退：{@link #rollbackFile}（把指定脚本文件恢复为某次提交时的内容）、
 *       {@link #rollbackAll}（把整个仓库恢复到某次提交时的完整快照），
 *       均生成一条新的回退提交并推送，不改写历史</li>
 * </ul>
 * 单文件回退只针对 api/、function/、task/ 目录下的 .ms 脚本文件；全量回退作用于仓库全部文件。
 * 回退由 {@link MagicGitSyncService} 在同步互斥锁内调用，避免与拉取/提交并发冲突。
 */
public class GitHistoryService {

    private static final Logger log = LoggerFactory.getLogger(GitHistoryService.class);

    /** 单页最大提交数 */
    private static final int MAX_PAGE_SIZE = 100;

    /** 单个脚本文件读取上限（2MB），避免异常大文件拖垮编辑器 */
    private static final long MAX_FILE_BYTES = 2L * 1024 * 1024;

    /** 提交 id 格式：4~40 位十六进制（支持短 id，由仓库解析） */
    private static final Pattern COMMIT_ID_PATTERN = Pattern.compile("^[0-9a-fA-F]{4,40}$");

    /** 允许回退的脚本目录 */
    private static final String[] SCRIPT_FOLDERS = {"api", "function", "task"};

    private final GitRepoHelper repoHelper;

    private final MagicResourceService magicResourceService;

    private final MagicGitSyncProperties syncProperties;

    private final MagicGitProperties gitProperties;

    private final CredentialService credentialService;

    public GitHistoryService(GitRepoHelper repoHelper,
                             MagicResourceService magicResourceService,
                             MagicGitSyncProperties syncProperties,
                             MagicGitProperties gitProperties,
                             CredentialService credentialService) {
        this.repoHelper = repoHelper;
        this.magicResourceService = magicResourceService;
        this.syncProperties = syncProperties;
        this.gitProperties = gitProperties;
        this.credentialService = credentialService;
    }

    // ===================== 接口实体 -> 仓库相对文件路径 =====================

    /**
     * 根据编辑器接口（或函数）实体 id 解析其在 Git 仓库中的相对路径（如 api/分组/接口名.ms）。
     * 优先由分组路径 + 接口名推算并校验文件存在；推算不到时扫描脚本目录按文件头 id 匹配。
     *
     * @return 仓库相对路径（正斜杠）；解析不到返回 null
     */
    public String resolveScriptFilePath(String entityId) {
        if (isBlank(entityId)) {
            return null;
        }
        File rootDir = repoHelper.resolveRepoDir();
        if (rootDir == null) {
            return null;
        }
        if (magicResourceService != null) {
            try {
                MagicEntity entity = magicResourceService.file(entityId);
                if (entity != null && !isBlank(entity.getName())) {
                    String groupPath = magicResourceService.getGroupPath(entity.getGroupId());
                    for (String folder : SCRIPT_FOLDERS) {
                        String candidate = buildRepoPath(folder, groupPath, entity.getName());
                        if (isScriptFile(candidate) && new File(rootDir, candidate).isFile()) {
                            return candidate;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("MagicAPI Git 由接口实体解析文件路径失败: {}", e.getMessage());
            }
        }
        return scanByEntityId(rootDir, entityId);
    }

    private String buildRepoPath(String folder, String groupPath, String name) {
        String gp = groupPath == null ? "" : groupPath.trim().replace('\\', '/');
        while (gp.startsWith("/")) {
            gp = gp.substring(1);
        }
        while (gp.endsWith("/")) {
            gp = gp.substring(0, gp.length() - 1);
        }
        return folder + "/" + (gp.isEmpty() ? "" : gp + "/") + name.trim() + ".ms";
    }

    /** 扫描脚本目录，按文件头 JSON 中的 id 字段匹配目标文件 */
    private String scanByEntityId(File rootDir, String entityId) {
        for (String folder : SCRIPT_FOLDERS) {
            String found = scanFolder(new File(rootDir, folder), folder, entityId);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private String scanFolder(File dir, String relDir, String entityId) {
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return null;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                String found = scanFolder(file, relDir + "/" + file.getName(), entityId);
                if (found != null) {
                    return found;
                }
            } else if (file.getName().endsWith(".ms") && entityId.equals(readHeaderId(file))) {
                return relDir + "/" + file.getName();
            }
        }
        return null;
    }

    /** 读取 .ms 文件头部 JSON 中的 id 字段（只读前 80 行，遇到分隔线停止） */
    private String readHeaderId(File file) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            int lines = 0;
            while ((line = reader.readLine()) != null && lines < 80) {
                if (isSeparatorLine(line)) {
                    break;
                }
                sb.append(line).append('\n');
                lines++;
            }
            Matcher matcher = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"").matcher(sb);
            return matcher.find() ? matcher.group(1) : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                    // 忽略关闭异常
                }
            }
        }
    }

    private boolean isSeparatorLine(String line) {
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

    // ===================== 提交列表 =====================

    /**
     * 查询提交历史（当前分支 HEAD 起倒序）。
     *
     * @param rawFile 仓库相对脚本文件路径（可选，传入后只返回修改过该文件的提交）
     * @param keyword 关键词（可选，匹配提交说明/作者/提交 id，不区分大小写）
     * @param page    页码（从 1 开始）
     * @param size    每页条数（1~100）
     */
    public CommitPage listCommits(String rawFile, String keyword, int page, int size) {
        String file = normalizeScriptFile(rawFile, false);
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        CommitPage result = new CommitPage();
        result.setPage(safePage);
        result.setSize(safeSize);
        result.setFile(file);
        result.setBranch(gitProperties.getBranch());
        File rootDir = repoHelper.resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在");
        }
        try (Git git = Git.open(rootDir)) {
            Repository repository = git.getRepository();
            ObjectId head = repository.resolve("HEAD");
            result.setHead(head == null ? null : head.getName());
            List<CommitSummary> commits = new ArrayList<>();
            result.setCommits(commits);
            if (head == null) {
                return result;
            }
            LogCommand logCommand = git.log();
            if (file != null) {
                logCommand.addPath(file);
            }
            String kw = keyword == null ? "" : keyword.trim().toLowerCase();
            int skip = (safePage - 1) * safeSize;
            int matched = 0;
            int collected = 0;
            for (RevCommit commit : logCommand.call()) {
                if (!kw.isEmpty() && !matchesKeyword(commit, kw)) {
                    continue;
                }
                if (matched < skip) {
                    matched++;
                    continue;
                }
                if (collected >= safeSize) {
                    result.setHasMore(true);
                    break;
                }
                commits.add(toSummary(repository, commit, file));
                matched++;
                collected++;
            }
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("读取提交历史失败：" + e.getMessage(), e);
        }
    }

    private boolean matchesKeyword(RevCommit commit, String lowercaseKeyword) {
        StringBuilder sb = new StringBuilder();
        sb.append(commit.getName()).append(' ');
        sb.append(commit.getShortMessage()).append(' ');
        sb.append(commit.getFullMessage()).append(' ');
        PersonIdent author = commit.getAuthorIdent();
        if (author != null && author.getName() != null) {
            sb.append(author.getName());
        }
        return sb.toString().toLowerCase().contains(lowercaseKeyword);
    }

    private CommitSummary toSummary(Repository repository, RevCommit commit, String file) {
        CommitSummary summary = new CommitSummary();
        String id = commit.getName();
        summary.setId(id);
        summary.setShortId(id.length() > 7 ? id.substring(0, 7) : id);
        PersonIdent author = commit.getAuthorIdent();
        if (author != null) {
            summary.setAuthor(author.getName());
            summary.setEmail(author.getEmailAddress());
            summary.setTime(author.getWhen() == null ? commit.getCommitTime() * 1000L : author.getWhen().getTime());
        } else {
            summary.setAuthor("unknown");
            summary.setTime(commit.getCommitTime() * 1000L);
        }
        summary.setSubject(commit.getShortMessage());
        summary.setMessage(commit.getFullMessage());
        if (file != null) {
            summary.setFileExists(fileExistsInCommit(repository, commit, file));
        }
        return summary;
    }

    private boolean fileExistsInCommit(Repository repository, RevCommit commit, String file) {
        try (TreeWalk walk = TreeWalk.forPath(repository, file, commit.getTree())) {
            return walk != null;
        } catch (Exception e) {
            return false;
        }
    }

    // ===================== 提交详情 =====================

    /**
     * 查询某次提交的详情：元信息 + 变更文件列表；传入文件路径时额外返回该文件在
     * 该提交（新版本）、其父提交（旧版本）与当前工作区中的内容，用于前端展示差异。
     */
    public CommitDetail commitDetail(String commitId, String rawFile) {
        String file = normalizeScriptFile(rawFile, false);
        File rootDir = repoHelper.resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在");
        }
        try (Git git = Git.open(rootDir); RevWalk walk = new RevWalk(git.getRepository())) {
            Repository repository = git.getRepository();
            RevCommit commit = resolveCommit(repository, walk, commitId);
            CommitDetail detail = new CommitDetail();
            detail.setCommit(toSummary(repository, commit, file));
            detail.setFiles(listChangedFiles(git, repository, walk, commit));
            if (file != null) {
                detail.setFile(buildFileRevision(rootDir, repository, walk, commit, file));
            }
            return detail;
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("读取提交详情失败：" + e.getMessage(), e);
        }
    }

    private RevCommit resolveCommit(Repository repository, RevWalk walk, String commitId) throws Exception {
        if (commitId == null || !COMMIT_ID_PATTERN.matcher(commitId.trim()).matches()) {
            throw new IllegalArgumentException("提交 ID 格式不正确");
        }
        ObjectId objectId = repository.resolve(commitId.trim());
        if (objectId == null) {
            throw new IllegalArgumentException("未找到提交：" + commitId);
        }
        return walk.parseCommit(objectId);
    }

    private List<ChangedFile> listChangedFiles(Git git, Repository repository, RevWalk walk, RevCommit commit) throws Exception {
        List<ChangedFile> result = new ArrayList<>();
        List<DiffEntry> entries;
        if (commit.getParentCount() == 0) {
            // 首个提交：与空树比较，全部文件视为新增
            entries = git.diff()
                    .setOldTree(new EmptyTreeIterator())
                    .setNewTree(prepareTreeParser(repository, commit.getTree().getId()))
                    .call();
        } else {
            RevCommit parent = walk.parseCommit(commit.getParent(0));
            entries = git.diff()
                    .setOldTree(prepareTreeParser(repository, parent.getTree().getId()))
                    .setNewTree(prepareTreeParser(repository, commit.getTree().getId()))
                    .call();
        }
        for (DiffEntry entry : entries) {
            String path = entry.getChangeType() == DiffEntry.ChangeType.DELETE
                    ? entry.getOldPath() : entry.getNewPath();
            if (path == null || DiffEntry.DEV_NULL.equals(path)) {
                path = entry.getOldPath();
            }
            ChangedFile changed = new ChangedFile();
            changed.setPath(path);
            String oldPath = entry.getOldPath();
            if (oldPath != null && !DiffEntry.DEV_NULL.equals(oldPath) && !oldPath.equals(path)) {
                changed.setOldPath(oldPath);
            }
            changed.setChangeType(entry.getChangeType().name());
            changed.setRollbackable(entry.getChangeType() != DiffEntry.ChangeType.DELETE && isScriptFile(path));
            result.add(changed);
        }
        return result;
    }

    private AbstractTreeIterator prepareTreeParser(Repository repository, ObjectId treeOrCommitId) throws Exception {
        try (RevWalk walk = new RevWalk(repository)) {
            RevTree tree = walk.parseTree(treeOrCommitId);
            CanonicalTreeParser parser = new CanonicalTreeParser();
            ObjectReader reader = repository.newObjectReader();
            try {
                parser.reset(reader, tree.getId());
            } finally {
                reader.close();
            }
            return parser;
        }
    }

    private FileRevision buildFileRevision(File rootDir, Repository repository, RevWalk walk,
                                           RevCommit commit, String file) throws Exception {
        FileRevision revision = new FileRevision();
        revision.setPath(file);
        String content = readFileAtCommit(repository, commit, file);
        revision.setExistsAtCommit(content != null);
        revision.setContent(content);
        String previous = null;
        if (commit.getParentCount() > 0) {
            RevCommit parent = walk.parseCommit(commit.getParent(0));
            previous = readFileAtCommit(repository, parent, file);
        }
        revision.setPreviousContent(previous);
        revision.setExistsAtParent(previous != null);
        String current = null;
        File workFile = new File(rootDir, file);
        if (workFile.isFile() && workFile.length() <= MAX_FILE_BYTES) {
            current = new String(Files.readAllBytes(workFile.toPath()), StandardCharsets.UTF_8);
        }
        revision.setCurrentContent(current);
        revision.setExistsNow(current != null);
        if (!isScriptFile(file)) {
            revision.setRollbackable(false);
            revision.setRollbackHint("仅支持回退接口、函数、任务脚本文件（.ms）");
        } else if (content == null) {
            revision.setRollbackable(false);
            revision.setRollbackHint("该提交中不存在此文件（接口在此提交时已被删除或尚未创建），无法回退到此提交，请选择其他版本");
        } else if (content.equals(current)) {
            revision.setRollbackable(false);
            revision.setRollbackHint("当前代码与该提交版本一致，无需回退");
        } else {
            revision.setRollbackable(true);
        }
        return revision;
    }

    /** 读取某提交树中指定路径文件的内容，不存在返回 null */
    private String readFileAtCommit(Repository repository, RevCommit commit, String file) throws Exception {
        try (TreeWalk walk = TreeWalk.forPath(repository, file, commit.getTree())) {
            if (walk == null) {
                return null;
            }
            ObjectId blobId = walk.getObjectId(0);
            if (blobId == null) {
                return null;
            }
            ObjectLoader loader = repository.open(blobId);
            if (loader.getSize() > MAX_FILE_BYTES) {
                throw new IllegalStateException("文件内容过大（超过 2MB），无法读取：" + file);
            }
            return new String(loader.getBytes(), StandardCharsets.UTF_8);
        }
    }

    // ===================== 版本回退 =====================

    /**
     * 把指定脚本文件恢复为某次提交时的版本：先拉取远程最新，再覆盖工作区文件，
     * 生成一条新的回退提交并推送（不修改历史，可随时再次回退）。
     * <p>
     * 调用方（{@link MagicGitSyncService}）负责持有同步互斥锁并在成功后刷新 magic-api 资源。
     *
     * @param editorUsername 编辑器登录用户名（凭证与提交 author 归属），可为 null
     * @param commitId       目标提交 id（完整或可解析的短 id）
     * @param rawFile        仓库相对脚本文件路径
     * @param message        可选的提交备注（为空时使用默认“回退到提交 <短ID>”）
     */
    public RollbackResult rollbackFile(String editorUsername, String commitId, String rawFile, String message) throws Exception {
        String file = normalizeScriptFile(rawFile, true);
        File rootDir = repoHelper.resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法回退");
        }
        try (Git git = Git.open(rootDir)) {
            Repository repository = git.getRepository();
            repoHelper.applyRemoteUrl(git);
            RevCommit target;
            try (RevWalk walk = new RevWalk(repository)) {
                target = resolveCommit(repository, walk, commitId);
            }
            String targetContent = readFileAtCommit(repository, target, file);
            if (targetContent == null) {
                throw new IllegalStateException("该提交中不存在此文件（接口在此提交时已被删除或尚未创建），无法回退到此提交");
            }
            Status status = git.status().call();
            if (isDirtyPath(status, file)) {
                throw new IllegalStateException("该接口存在未提交的本地修改，请先提交或撤销修改后再回退");
            }
            // 先拉取远程最新，避免生成回退提交后无法推送
            try {
                PullCommand pull = git.pull().setRemote("origin").setRemoteBranchName(gitProperties.getBranch());
                pull.setCredentialsProvider(repoHelper.credentialProvider(editorUsername));
                if (!pull.call().isSuccessful()) {
                    throw new IllegalStateException("拉取远程最新代码失败（可能存在本地未提交修改或合并冲突），请先处理后再重试回退");
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("拉取远程最新代码失败：" + e.getMessage(), e);
            }
            File workFile = new File(rootDir, file);
            String current = workFile.isFile()
                    ? new String(Files.readAllBytes(workFile.toPath()), StandardCharsets.UTF_8) : null;
            if (targetContent.equals(current)) {
                throw new IllegalStateException("当前代码已与该提交版本一致，无需回退");
            }
            if (workFile.getParentFile() != null && !workFile.getParentFile().exists()) {
                workFile.getParentFile().mkdirs();
            }
            Files.write(workFile.toPath(), targetContent.getBytes(StandardCharsets.UTF_8));
            git.add().addFilepattern(file).call();

            CredentialService.ResolvedCredential credential = credentialService.resolve(editorUsername);
            String authorName = resolveCommitAuthor(editorUsername, credential);
            String shortId = shortIdOf(target);
            String finalMessage = buildRollbackMessage(shortId, message);
            RevCommit newCommit = git.commit()
                    .setOnly(file)
                    .setAuthor(new PersonIdent(authorName, authorName + "@magic-api"))
                    .setMessage(finalMessage)
                    .call();
            try {
                git.push().setCredentialsProvider(repoHelper.credentialProvider(editorUsername)).call();
            } catch (Exception pushError) {
                throw new IllegalStateException("回退提交已生成本地提交，但推送远程失败（远端可能已有新提交），"
                        + "请点击拉取后重试回退或手动推送：" + pushError.getMessage(), pushError);
            }
            RollbackResult result = new RollbackResult();
            result.setCommitId(newCommit.getName());
            result.setShortId(shortIdOf(newCommit));
            result.setFile(file);
            result.setRolledBackTo(target.getName());
            result.setRolledBackToShortId(shortId);
            log.info("MagicAPI Git 已回退文件, 操作者: {}, 文件: {}, 目标提交: {}, 新提交: {}, 凭证来源: {}",
                    editorUsername, file, shortId, result.getShortId(), credential.getSource());
            return result;
        }
    }

    /**
     * 全量回退：把整个仓库工作区恢复到某次提交时的完整快照，
     * 生成一条新的回退提交并推送（不修改历史，可随时再次回退）。
     * <p>
     * 与单文件回退的差异：要求本地工作区干净（无未提交修改，否则拒绝执行）；
     * 先拉取远程最新，再比较当前 HEAD 树与目标提交树的差异，按差异写回/删除工作区文件，
     * 目标提交之后新增的文件会被删除，目标提交之后删除的文件会被恢复。
     * 调用方（{@link MagicGitSyncService}）负责持有同步互斥锁并在成功后刷新 magic-api 资源。
     *
     * @param editorUsername 编辑器登录用户名（凭证与提交 author 归属），可为 null
     * @param commitId       目标提交 id（完整或可解析的短 id）
     * @param message        可选的提交备注（为空时使用默认“回退到提交 <短ID>”）
     */
    public RollbackResult rollbackAll(String editorUsername, String commitId, String message) throws Exception {
        File rootDir = repoHelper.resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法回退");
        }
        try (Git git = Git.open(rootDir)) {
            Repository repository = git.getRepository();
            repoHelper.applyRemoteUrl(git);
            RevCommit target;
            try (RevWalk walk = new RevWalk(repository)) {
                target = resolveCommit(repository, walk, commitId);
            }
            Status status = git.status().call();
            if (!status.isClean()) {
                throw new IllegalStateException("本地存在未提交的修改，请先提交或撤销修改后再全量回退");
            }
            // 先拉取远程最新，避免生成回退提交后无法推送
            try {
                PullCommand pull = git.pull().setRemote("origin").setRemoteBranchName(gitProperties.getBranch());
                pull.setCredentialsProvider(repoHelper.credentialProvider(editorUsername));
                if (!pull.call().isSuccessful()) {
                    throw new IllegalStateException("拉取远程最新代码失败（可能存在本地未提交修改或合并冲突），请先处理后再重试回退");
                }
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("拉取远程最新代码失败：" + e.getMessage(), e);
            }
            // 拉取后重新解析目标提交与当前 HEAD（拉取可能已更新 HEAD）
            try (RevWalk walk = new RevWalk(repository)) {
                target = resolveCommit(repository, walk, commitId);
                RevCommit head = walk.parseCommit(repository.resolve("HEAD"));
                List<DiffEntry> entries = git.diff()
                        .setOldTree(prepareTreeParser(repository, head.getTree().getId()))
                        .setNewTree(prepareTreeParser(repository, target.getTree().getId()))
                        .call();
                if (entries.isEmpty()) {
                    throw new IllegalStateException("当前代码已与该提交版本一致，无需回退");
                }
                List<String> changedPaths = new ArrayList<>();
                for (DiffEntry entry : entries) {
                    String oldPath = entry.getOldPath();
                    String newPath = entry.getNewPath();
                    switch (entry.getChangeType()) {
                        case DELETE:
                            deleteWorktreeFile(rootDir, oldPath);
                            changedPaths.add(oldPath);
                            break;
                        case RENAME:
                            deleteWorktreeFile(rootDir, oldPath);
                            writeWorktreeFile(rootDir, newPath, readBlobBytes(repository, entry.getNewId().toObjectId()));
                            changedPaths.add(oldPath);
                            changedPaths.add(newPath);
                            break;
                        default:
                            // ADD / COPY / MODIFY：写入目标提交中的文件内容
                            writeWorktreeFile(rootDir, newPath, readBlobBytes(repository, entry.getNewId().toObjectId()));
                            changedPaths.add(newPath);
                            break;
                    }
                }
                for (String path : changedPaths) {
                    File workFile = new File(rootDir, path);
                    if (workFile.exists()) {
                        git.add().addFilepattern(path).call();
                    } else {
                        // 已删除文件：只暂存删除操作
                        git.add().setUpdate(true).addFilepattern(path).call();
                    }
                }
                CredentialService.ResolvedCredential credential = credentialService.resolve(editorUsername);
                String authorName = resolveCommitAuthor(editorUsername, credential);
                String shortId = shortIdOf(target);
                String finalMessage = buildRollbackMessage(shortId, message);
                RevCommit newCommit = git.commit()
                        .setAuthor(new PersonIdent(authorName, authorName + "@magic-api"))
                        .setMessage(finalMessage)
                        .call();
                try {
                    git.push().setCredentialsProvider(repoHelper.credentialProvider(editorUsername)).call();
                } catch (Exception pushError) {
                    throw new IllegalStateException("回退提交已生成本地提交，但推送远程失败（远端可能已有新提交），"
                            + "请点击拉取后重试回退或手动推送：" + pushError.getMessage(), pushError);
                }
                RollbackResult result = new RollbackResult();
                result.setCommitId(newCommit.getName());
                result.setShortId(shortIdOf(newCommit));
                result.setFull(true);
                result.setFiles(changedPaths);
                result.setRolledBackTo(target.getName());
                result.setRolledBackToShortId(shortId);
                log.info("MagicAPI Git 已全量回退, 操作者: {}, 目标提交: {}, 新提交: {}, 变更文件数: {}, 凭证来源: {}",
                        editorUsername, shortId, result.getShortId(), changedPaths.size(), credential.getSource());
                return result;
            }
        }
    }

    /** 解析提交 author：开启归属注入时为编辑器登录用户（或默认作者），否则回退为 Git 账号名 */
    private String resolveCommitAuthor(String editorUsername, CredentialService.ResolvedCredential credential) {
        MagicGitSyncProperties.AuthorInject authorInject = syncProperties.getAuthorInject();
        boolean inject = authorInject != null && authorInject.isEnabled();
        if (inject) {
            return isBlank(editorUsername)
                    ? nonEmpty(authorInject.getDefaultAuthor(), "unknown") : editorUsername.trim();
        }
        String gitUsername = credential.getGitUsername();
        return isBlank(gitUsername) ? "magic-api" : gitUsername;
    }

    /** 回退提交说明：只记录自定义备注；未填写时使用默认“回退到提交 <短ID>” */
    private String buildRollbackMessage(String targetShortId, String message) {
        String custom = message == null ? "" : message.trim();
        return custom.isEmpty() ? "回退到提交 " + targetShortId : custom;
    }

    private String shortIdOf(RevCommit commit) {
        String name = commit == null ? "" : commit.getName();
        return name.length() > 7 ? name.substring(0, 7) : name;
    }

    /** 读取目标提交中文件的原始字节（二进制安全） */
    private byte[] readBlobBytes(Repository repository, ObjectId blobId) throws Exception {
        ObjectLoader loader = repository.open(blobId);
        return loader.getBytes();
    }

    /** 写入工作区文件（自动创建父目录） */
    private void writeWorktreeFile(File rootDir, String path, byte[] bytes) throws Exception {
        File target = new File(rootDir, path);
        if (target.getParentFile() != null && !target.getParentFile().exists()) {
            target.getParentFile().mkdirs();
        }
        Files.write(target.toPath(), bytes);
    }

    /** 删除工作区文件，并向上清理空目录（不删除仓库根目录） */
    private void deleteWorktreeFile(File rootDir, String path) throws Exception {
        File target = new File(rootDir, path);
        Files.deleteIfExists(target.toPath());
        String rootPath = rootDir.getCanonicalPath();
        File dir = target.getParentFile();
        while (dir != null && dir.exists() && dir.isDirectory()) {
            if (rootPath.equals(dir.getCanonicalPath())) {
                break;
            }
            String[] children = dir.list();
            if (children == null || children.length > 0) {
                break;
            }
            if (!dir.delete()) {
                break;
            }
            dir = dir.getParentFile();
        }
    }

    private boolean isDirtyPath(Status status, String file) {
        return status.getAdded().contains(file)
                || status.getChanged().contains(file)
                || status.getRemoved().contains(file)
                || status.getMissing().contains(file)
                || status.getModified().contains(file)
                || status.getUntracked().contains(file)
                || status.getConflicting().contains(file)
                || status.getUncommittedChanges().contains(file);
    }

    // ===================== 校验与工具方法 =====================

    /**
     * 规范化仓库相对脚本文件路径：只允许 api/、function/、task/ 目录下的 .ms 文件，
     * 拒绝 ..、反斜杠、空字符等路径穿越形式。
     *
     * @param required 为 true 时空路径抛异常，否则返回 null
     */
    private String normalizeScriptFile(String rawFile, boolean required) {
        if (rawFile == null || rawFile.trim().isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("文件路径不能为空");
            }
            return null;
        }
        String path = rawFile.trim().replace('\\', '/');
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        if (path.indexOf('\0') >= 0 || path.contains("..") || !isScriptFile(path)) {
            throw new IllegalArgumentException("仅支持回退 api/、function/、task/ 目录下的 .ms 脚本文件");
        }
        return path;
    }

    private boolean isScriptFile(String path) {
        if (path == null || !path.endsWith(".ms")) {
            return false;
        }
        for (String folder : SCRIPT_FOLDERS) {
            if (path.startsWith(folder + "/") && path.length() > folder.length() + 4) {
                return true;
            }
        }
        return false;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private String nonEmpty(String value, String defaultValue) {
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }

    // ===================== 结果数据结构 =====================

    /** 单条提交摘要 */
    public static final class CommitSummary {

        private String id;

        private String shortId;

        private String author;

        private String email;

        /** 提交时间（毫秒时间戳） */
        private long time;

        /** 提交说明首行 */
        private String subject;

        /** 完整提交说明 */
        private String message;

        /** 按文件过滤时：该文件在此提交中是否存在（null 表示未按文件过滤） */
        private Boolean fileExists;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getShortId() {
            return shortId;
        }

        public void setShortId(String shortId) {
            this.shortId = shortId;
        }

        public String getAuthor() {
            return author;
        }

        public void setAuthor(String author) {
            this.author = author;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }

        public long getTime() {
            return time;
        }

        public void setTime(long time) {
            this.time = time;
        }

        public String getSubject() {
            return subject;
        }

        public void setSubject(String subject) {
            this.subject = subject;
        }

        public String getMessage() {
            return message;
        }

        public void setMessage(String message) {
            this.message = message;
        }

        public Boolean getFileExists() {
            return fileExists;
        }

        public void setFileExists(Boolean fileExists) {
            this.fileExists = fileExists;
        }
    }

    /** 提交列表分页结果 */
    public static final class CommitPage {

        private String head;

        private String branch;

        /** 实际用于过滤的文件路径（null 表示全部提交） */
        private String file;

        private int page;

        private int size;

        private boolean hasMore;

        private List<CommitSummary> commits = new ArrayList<>();

        public String getHead() {
            return head;
        }

        public void setHead(String head) {
            this.head = head;
        }

        public String getBranch() {
            return branch;
        }

        public void setBranch(String branch) {
            this.branch = branch;
        }

        public String getFile() {
            return file;
        }

        public void setFile(String file) {
            this.file = file;
        }

        public int getPage() {
            return page;
        }

        public void setPage(int page) {
            this.page = page;
        }

        public int getSize() {
            return size;
        }

        public void setSize(int size) {
            this.size = size;
        }

        public boolean isHasMore() {
            return hasMore;
        }

        public void setHasMore(boolean hasMore) {
            this.hasMore = hasMore;
        }

        public List<CommitSummary> getCommits() {
            return commits;
        }

        public void setCommits(List<CommitSummary> commits) {
            this.commits = commits;
        }
    }

    /** 提交中变更的文件 */
    public static final class ChangedFile {

        private String path;

        private String oldPath;

        /** ADD / MODIFY / DELETE / RENAME / COPY */
        private String changeType;

        /** 是否允许回退此文件到该提交版本（仅未删除的 .ms 脚本） */
        private boolean rollbackable;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getOldPath() {
            return oldPath;
        }

        public void setOldPath(String oldPath) {
            this.oldPath = oldPath;
        }

        public String getChangeType() {
            return changeType;
        }

        public void setChangeType(String changeType) {
            this.changeType = changeType;
        }

        public boolean isRollbackable() {
            return rollbackable;
        }

        public void setRollbackable(boolean rollbackable) {
            this.rollbackable = rollbackable;
        }
    }

    /** 指定文件在提交前后及当前工作区中的状态 */
    public static final class FileRevision {

        private String path;

        private boolean existsAtCommit;

        /** 该提交中此文件的内容 */
        private String content;

        private boolean existsAtParent;

        /** 上一提交（父提交）中此文件的内容 */
        private String previousContent;

        private boolean existsNow;

        /** 当前工作区中此文件的内容 */
        private String currentContent;

        private boolean rollbackable;

        private String rollbackHint;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public boolean isExistsAtCommit() {
            return existsAtCommit;
        }

        public void setExistsAtCommit(boolean existsAtCommit) {
            this.existsAtCommit = existsAtCommit;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }

        public boolean isExistsAtParent() {
            return existsAtParent;
        }

        public void setExistsAtParent(boolean existsAtParent) {
            this.existsAtParent = existsAtParent;
        }

        public String getPreviousContent() {
            return previousContent;
        }

        public void setPreviousContent(String previousContent) {
            this.previousContent = previousContent;
        }

        public boolean isExistsNow() {
            return existsNow;
        }

        public void setExistsNow(boolean existsNow) {
            this.existsNow = existsNow;
        }

        public String getCurrentContent() {
            return currentContent;
        }

        public void setCurrentContent(String currentContent) {
            this.currentContent = currentContent;
        }

        public boolean isRollbackable() {
            return rollbackable;
        }

        public void setRollbackable(boolean rollbackable) {
            this.rollbackable = rollbackable;
        }

        public String getRollbackHint() {
            return rollbackHint;
        }

        public void setRollbackHint(String rollbackHint) {
            this.rollbackHint = rollbackHint;
        }
    }

    /** 提交详情 */
    public static final class CommitDetail {

        private CommitSummary commit;

        private List<ChangedFile> files = new ArrayList<>();

        /** 传入文件路径时返回该文件的版本信息，否则为 null */
        private FileRevision file;

        public CommitSummary getCommit() {
            return commit;
        }

        public void setCommit(CommitSummary commit) {
            this.commit = commit;
        }

        public List<ChangedFile> getFiles() {
            return files;
        }

        public void setFiles(List<ChangedFile> files) {
            this.files = files;
        }

        public FileRevision getFile() {
            return file;
        }

        public void setFile(FileRevision file) {
            this.file = file;
        }
    }

    /** 回退结果 */
    public static final class RollbackResult {

        /** 新生成的回退提交 id */
        private String commitId;

        private String shortId;

        /** 被回退的文件（全量回退时为 null） */
        private String file;

        /** 是否为全量回退（false 表示单文件回退） */
        private boolean full;

        /** 全量回退时本次变更（写入/删除）的文件路径列表 */
        private List<String> files = new ArrayList<>();

        /** 回退到的目标提交 id */
        private String rolledBackTo;

        private String rolledBackToShortId;

        public String getCommitId() {
            return commitId;
        }

        public void setCommitId(String commitId) {
            this.commitId = commitId;
        }

        public String getShortId() {
            return shortId;
        }

        public void setShortId(String shortId) {
            this.shortId = shortId;
        }

        public String getFile() {
            return file;
        }

        public void setFile(String file) {
            this.file = file;
        }

        public boolean isFull() {
            return full;
        }

        public void setFull(boolean full) {
            this.full = full;
        }

        public List<String> getFiles() {
            return files;
        }

        public void setFiles(List<String> files) {
            this.files = files == null ? new ArrayList<String>() : files;
        }

        public String getRolledBackTo() {
            return rolledBackTo;
        }

        public void setRolledBackTo(String rolledBackTo) {
            this.rolledBackTo = rolledBackTo;
        }

        public String getRolledBackToShortId() {
            return rolledBackToShortId;
        }

        public void setRolledBackToShortId(String rolledBackToShortId) {
            this.rolledBackToShortId = rolledBackToShortId;
        }
    }
}
