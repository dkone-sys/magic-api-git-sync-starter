package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.ssssssss.magicapi.core.exception.MagicAPIException;
import org.ssssssss.magicapi.core.resource.FileResource;
import org.ssssssss.magicapi.core.resource.Resource;
import org.ssssssss.magicapi.utils.IoUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 增强版 Git 存储资源，顶替官方 magic-api-plugin-git 的 GitResource
 * （官方 magicGitResource Bean 带 @ConditionalOnMissingBean，本插件先注册即自动替换）。
 * <p>
 * 与官方行为的差异：
 * <ol>
 *   <li>保存/删除/重命名后是否自动提交推送由 magic-api.git-sync.auto-commit 控制（官方固定每次保存都提交推送）</li>
 *   <li>提交与推送使用触发操作的编辑器登录用户对应的凭证（数据库凭证表个人用户 → 默认用户 admin；关闭数据库凭证时回退全局账号）</li>
 *   <li>提交 author 注入编辑器登录用户；提交说明只记录用户填写的提交备注，不额外拼接接口路径、作者等信息</li>
 * </ol>
 */
public class GitSyncResource extends FileResource {

    private static final Logger log = LoggerFactory.getLogger(GitSyncResource.class);

    private final GitRepoHelper helper;

    private final MagicGitSyncProperties syncProperties;

    public GitSyncResource(boolean readonly, File file, String rootPath,
                           GitRepoHelper helper, MagicGitSyncProperties syncProperties) {
        super(file, readonly, rootPath);
        this.helper = helper;
        this.syncProperties = syncProperties;
    }

    /**
     * 构建工作区资源：确保本地仓库已克隆，并在启动时拉取一次远程最新代码
     */
    public static GitSyncResource of(boolean readonly, GitRepoHelper helper, MagicGitSyncProperties syncProperties) throws Exception {
        File root = helper.ensureRepo();
        try {
            // 启动时同步一次远程；失败不阻断启动，本地已有文件仍可加载
            boolean changed = helper.pull(null);
            log.info("MagicAPI Git 存储启动拉取完成, 有新提交: {}", changed);
        } catch (GitMergeConflictException e) {
            // 冲突已安全中止合并（不残留 MERGING 状态），本地提交与文件保留，进编辑器后由冲突面板解决
            log.warn("MagicAPI Git 存储启动拉取检测到合并冲突，已中止合并并使用本地现有文件，请在编辑器冲突面板中解决: {}",
                    e.getMessage());
        } catch (Exception e) {
            log.error("MagicAPI Git 存储启动拉取失败，使用本地现有文件: {}", e.getMessage());
        }
        return new GitSyncResource(readonly, root, root.getAbsolutePath(), helper, syncProperties);
    }

    @Override
    public boolean write(byte[] content) {
        boolean result = super.write(content);
        afterChange();
        return result;
    }

    @Override
    public boolean write(String content) {
        boolean result = super.write(content);
        afterChange();
        return result;
    }

    @Override
    public boolean delete() {
        boolean result = super.delete();
        afterChange();
        return result;
    }

    @Override
    public boolean mkdir() {
        boolean result = super.mkdir();
        afterChange();
        return result;
    }

    @Override
    public boolean renameTo(Resource resource) {
        boolean result = super.renameTo(resource);
        afterChange();
        return result;
    }

    /**
     * 变更后的 git 处理：未开启自动提交时只写本地文件；
     * 开启时以当前编辑器登录用户的凭证提交并推送，提交说明仅记录备注（自动提交无备注时默认“保存更新”）
     */
    private void afterChange() {
        if (!syncProperties.isAutoCommit()) {
            return;
        }
        GitSyncContext.Info info = GitSyncContext.get();
        String editorUsername = info != null && info.getEditorUsername() != null
                ? info.getEditorUsername() : helper.currentEditorUsername();
        try {
            helper.commitAndPush(editorUsername, null);
        } catch (Exception e) {
            log.error("MagicAPI Git 自动提交失败", e);
            throw new MagicAPIException("git更新失败, 请重试或尝试手动更新：" + e.getMessage());
        }
    }

    // ==================== 子资源同样包装为 GitSyncResource，保证深层文件的保存也能触发提交 ====================

    @Override
    public Resource getResource(String name) {
        return new GitSyncResource(readonly(), new File(file, name), rootPath, helper, syncProperties);
    }

    @Override
    public Resource getDirectory(String name) {
        return getResource(name);
    }

    @Override
    public Resource parent() {
        // 与官方 FileResource/GitResource 行为对齐：到达根路径必须返回 null，
        // 否则 FileResource.getFilePath()（导出/下载时调用）会无限向上遍历，
        // 越过仓库根后 file.getParentFile() 为 null，导致 NPE
        if (rootPath.equals(file.getAbsolutePath()) || file.getParentFile() == null) {
            return null;
        }
        return new GitSyncResource(readonly(), file.getParentFile(), rootPath, helper, syncProperties);
    }

    @Override
    public List<Resource> resources() {
        File[] files = file.listFiles();
        if (files == null) {
            return new ArrayList<>();
        }
        List<Resource> resources = new ArrayList<>();
        for (File item : files) {
            resources.add(new GitSyncResource(readonly(), item, rootPath, helper, syncProperties));
        }
        return resources;
    }

    @Override
    public List<Resource> dirs() {
        List<Resource> resources = new ArrayList<>();
        for (File dir : IoUtils.dirs(file)) {
            resources.add(new GitSyncResource(readonly(), dir, rootPath, helper, syncProperties));
        }
        return resources;
    }

    @Override
    public List<Resource> files(String suffix) {
        List<Resource> resources = new ArrayList<>();
        for (File item : IoUtils.files(file, suffix)) {
            resources.add(new GitSyncResource(readonly(), item, rootPath, helper, syncProperties));
        }
        return resources;
    }
}
