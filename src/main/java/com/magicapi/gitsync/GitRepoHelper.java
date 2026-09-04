package com.magicapi.gitsync;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullCommand;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.NoHeadException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.ssssssss.magicapi.core.config.MagicAPIProperties;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.context.RequestContext;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;
import org.ssssssss.magicapi.core.servlet.MagicHttpServletRequest;
import org.ssssssss.magicapi.git.MagicGitProperties;

import javax.sql.DataSource;
import java.io.File;

/**
 * Git 仓库操作与凭证解析助手
 * <p>
 * 封装本地克隆目录定位、origin 地址校准、拉取、提交推送等仓库操作，
 * 以及按编辑器登录用户名解析个人凭证：
 * 数据库表（db.table）→ yml 列表（credentials）→ 单人配置（credential）
 * → magic-api.resource.git 全局账号。
 */
public class GitRepoHelper {

    private static final Logger log = LoggerFactory.getLogger(GitRepoHelper.class);

    /** 编辑器登录态 token 请求头（magic-api 编辑器所有请求统一携带） */
    private static final String TOKEN_HEADER = "Magic-Token";

    private final MagicGitProperties gitProperties;

    private final MagicAPIProperties magicAPIProperties;

    private final MagicGitSyncProperties syncProperties;

    private final ObjectProvider<DataSource> dataSourceProvider;

    private final AuthorizationInterceptor authorizationInterceptor;

    public GitRepoHelper(MagicGitProperties gitProperties,
                         MagicAPIProperties magicAPIProperties,
                         MagicGitSyncProperties syncProperties,
                         ObjectProvider<DataSource> dataSourceProvider,
                         AuthorizationInterceptor authorizationInterceptor) {
        this.gitProperties = gitProperties;
        this.magicAPIProperties = magicAPIProperties;
        this.syncProperties = syncProperties;
        this.dataSourceProvider = dataSourceProvider;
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

    /**
     * 提交本地全部变更并推送
     *
     * @param editorUsername 编辑器登录用户名，用于匹配个人凭证与提交人，可为 null
     * @param message        提交说明
     * @return 结果描述
     */
    public String commitAndPush(String editorUsername, String message) throws Exception {
        File rootDir = resolveRepoDir();
        if (rootDir == null) {
            throw new IllegalStateException("本地 Git 仓库不存在，无法提交");
        }
        MagicGitSyncProperties.UserCredential credential = resolveCredential(editorUsername);
        String gitUsername = credential != null ? credential.getUsername() : gitProperties.getUsername();
        // 提交成功提示中的"提交人"用编辑器登录用户名（admin/烜/坤，直观对应到人），
        // 解析不到时回退 Git 账号名；Git 提交记录的 author 仍用 Git 账号，推送认证也仍用个人凭证
        String committerDisplay = (editorUsername != null && !editorUsername.isEmpty()) ? editorUsername : gitUsername;
        try (Git git = Git.open(rootDir)) {
            applyRemoteUrl(git);
            git.add().setUpdate(false).addFilepattern(".").call();
            git.add().setUpdate(true).addFilepattern(".").call();
            Status status = git.status().call();
            if (status.isClean()) {
                return "没有需要提交的变更";
            }
            git.commit()
                    .setMessage(message)
                    .setAuthor(new PersonIdent(gitUsername, gitUsername + "@magic-api"))
                    .call();
            // 推送前先拉取合并远程变更，避免非快进推送被拒绝
            PullCommand pull = git.pull().setRemote("origin").setRemoteBranchName(gitProperties.getBranch());
            pull.setCredentialsProvider(credentialProvider(editorUsername));
            if (!pull.call().isSuccessful()) {
                throw new IllegalStateException("提交后拉取远程失败，请手动处理冲突后再推送");
            }
            git.push().setCredentialsProvider(credentialProvider(editorUsername)).call();
            log.info("MagicAPI Git 已提交并推送, 提交人: {}, 说明: {}", committerDisplay, message);
            return "已提交并推送成功（提交人：" + committerDisplay + "）";
        } catch (NoHeadException e) {
            throw new IllegalStateException("仓库尚无任何提交，请先确认远程仓库内容", e);
        }
    }

    /**
     * 解析当前请求对应的个人凭证（数据库表 → yml 列表），未命中返回 null（由调用方回退）
     */
    public MagicGitSyncProperties.UserCredential resolveCredential(String editorUsername) {
        if (editorUsername == null || editorUsername.isEmpty()) {
            return null;
        }
        MagicGitSyncProperties.UserCredential fromDb = findCredentialFromDb(editorUsername);
        if (fromDb != null) {
            return fromDb;
        }
        for (MagicGitSyncProperties.UserCredential item : syncProperties.getCredentials()) {
            if (editorUsername.equals(item.getUser())
                    && item.getUsername() != null && !item.getUsername().trim().isEmpty()) {
                return item;
            }
        }
        return null;
    }

    /**
     * 从当前请求上下文中解析编辑器登录用户名（通过 Magic-Token 请求头），解析不到返回 null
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
     * 按编辑器登录用户名构建拉取/推送凭证，查找顺序：
     * 数据库表 → yml credentials 列表 → credential 单人配置 → 全局账号
     */
    public CredentialsProvider credentialProvider(String editorUsername) {
        MagicGitSyncProperties.UserCredential matched = resolveCredential(editorUsername);
        if (matched != null) {
            log.info("MagicAPI Git 使用个人凭证, 编辑器用户: {}, Git 账号: {}", editorUsername, matched.getUsername());
            return new UsernamePasswordCredentialsProvider(matched.getUsername(), matched.getPassword());
        }
        MagicGitSyncProperties.Credential credential = syncProperties.getCredential();
        if (credential.getType() == MagicGitSyncProperties.CredentialType.HTTPS
                && credential.getUsername() != null && !credential.getUsername().trim().isEmpty()) {
            return new UsernamePasswordCredentialsProvider(credential.getUsername(), credential.getPassword());
        }
        return globalCredential();
    }

    /** 全局账号凭证（magic-api.resource.git） */
    public CredentialsProvider globalCredential() {
        return new UsernamePasswordCredentialsProvider(gitProperties.getUsername(), gitProperties.getPassword());
    }

    /**
     * 从数据库凭证表查询个人凭证；未配置表名、无数据源、查无记录或查询异常时返回 null（继续回退）
     */
    private MagicGitSyncProperties.UserCredential findCredentialFromDb(String editorUsername) {
        MagicGitSyncProperties.Db db = syncProperties.getDb();
        if (db == null || db.getTable() == null || db.getTable().trim().isEmpty()) {
            return null;
        }
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            log.warn("配置了 magic-api.git-sync.db.table 但应用中没有可用的 DataSource，跳过数据库凭证查询");
            return null;
        }
        // 表名/列名来自配置文件，仅按位置取值，避免列名大小写差异导致取错
        String sql = "SELECT " + db.getUsernameColumn() + ", " + db.getTokenColumn()
                + " FROM " + db.getTable() + " WHERE " + db.getUserColumn() + " = ?";
        try {
            return new JdbcTemplate(dataSource).query(sql, rs -> {
                if (rs.next()) {
                    return new MagicGitSyncProperties.UserCredential(editorUsername, rs.getString(1), rs.getString(2));
                }
                return null;
            }, editorUsername);
        } catch (Exception e) {
            log.warn("查询 Git 凭证表 {} 失败，回退其它凭证来源: {}", db.getTable(), e.getMessage());
            return null;
        }
    }

    /**
     * 若配置了 remote-url（顶层优先，兼容 credential.remote-url 旧配置）且与当前 origin 不一致，
     * 自动改写远程地址，使开发者无需手工修改本地克隆仓库
     */
    public void applyRemoteUrl(Git git) throws Exception {
        String remoteUrl = syncProperties.getRemoteUrl();
        if (remoteUrl == null || remoteUrl.trim().isEmpty()) {
            remoteUrl = syncProperties.getCredential().getRemoteUrl();
        }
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
}
