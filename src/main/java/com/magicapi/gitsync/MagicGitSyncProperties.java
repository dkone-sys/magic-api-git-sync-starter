package com.magicapi.gitsync;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * MagicAPI Git 同步插件配置
 * <p>
 * 解决 magic-api 的 git 存储一个项目只能配置一套全局账号（magic-api.resource.git）的问题：
 * 多个开发者协作时，按编辑器登录用户名匹配各自的个人凭证（HTTPS 账号/私人令牌）。
 * 凭证来源支持两种（可同时配置，按顺序查找）：
 * <ol>
 *   <li>数据库表：配置 db.table 后实时查表，新增成员无需重启应用</li>
 *   <li>yml 列表：credentials 中直接维护</li>
 * </ol>
 * 均未命中时回退 credential 单人配置，再回退全局账号。
 * <p>
 * 配置示例（application.yml）：
 * <pre>
 * magic-api:
 *   git-sync:
 *     auto-commit: true                                     # 保存时是否自动提交并推送，默认 true
 *     credentials:                                          # yml 方式：多人凭证列表
 *       - user: admin                                       # magic-api 编辑器登录用户名（匹配键）
 *         username: your-gitee-account                      # 个人 Git 账号
 *         password: your-private-token                      # 个人私人令牌
 *     db:
 *       table: magic_git_sync_credential                    # 数据库方式：配置表名即启用，实时查表
 * </pre>
 */
@ConfigurationProperties(prefix = "magic-api.git-sync")
public class MagicGitSyncProperties {

    /** 是否启用同步插件，默认 true */
    private boolean enabled = true;

    /**
     * 保存/删除/重命名后是否自动提交并推送，默认 true（与官方 git 存储行为一致）。
     * 设为 false 时保存只写本地文件，由编辑器右上角"提交"按钮手动提交推送。
     */
    private boolean autoCommit = true;

    /** 个人 Git 凭证（单人），配置后优先于 magic-api.resource.git 中的全局账号 */
    private Credential credential = new Credential();

    /** 多开发者凭证列表（yml 方式），按编辑器登录用户名匹配，优先于 credential */
    private List<UserCredential> credentials = new ArrayList<>();

    /** 数据库凭证表配置（数据库方式），配置表名后优先于 credentials 实时查表 */
    private Db db = new Db();

    /**
     * 可选：同步前自动将 origin 远程地址改写为该值，
     * 保证本地克隆与凭证方式一致（如 https 凭证必须配 https 地址）
     */
    private String remoteUrl;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isAutoCommit() {
        return autoCommit;
    }

    public void setAutoCommit(boolean autoCommit) {
        this.autoCommit = autoCommit;
    }

    public Credential getCredential() {
        return credential;
    }

    public void setCredential(Credential credential) {
        this.credential = credential;
    }

    public List<UserCredential> getCredentials() {
        return credentials;
    }

    public void setCredentials(List<UserCredential> credentials) {
        this.credentials = credentials;
    }

    public Db getDb() {
        return db;
    }

    public void setDb(Db db) {
        this.db = db;
    }

    public String getRemoteUrl() {
        return remoteUrl;
    }

    public void setRemoteUrl(String remoteUrl) {
        this.remoteUrl = remoteUrl;
    }

    /** 凭证类型 */
    public enum CredentialType {
        /** 未配置个人凭证，回退使用 magic-api.resource.git 的全局账号 */
        NONE,
        /** 使用个人 SSH 私钥（远程地址需为 ssh 格式，可配合 remote-url 自动切换） */
        SSH,
        /** 使用个人 HTTPS 账号/密码（或私人令牌） */
        HTTPS
    }

    /** 多开发者凭证条目（yml 方式），以编辑器登录用户名为匹配键 */
    public static class UserCredential {

        /** magic-api 编辑器登录用户名（匹配键） */
        private String user;

        /** 个人 Git 账号 */
        private String username;

        /** 个人私人令牌（Personal Access Token） */
        private String password;

        public UserCredential() {
        }

        public UserCredential(String user, String username, String password) {
            this.user = user;
            this.username = username;
            this.password = password;
        }

        public String getUser() {
            return user;
        }

        public void setUser(String user) {
            this.user = user;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }

    /** 数据库凭证表配置：配置表名即启用，按编辑器用户名实时查询个人凭证 */
    public static class Db {

        /** 凭证表名，未配置则不启用数据库方式 */
        private String table;

        /** 编辑器用户名列 */
        private String userColumn = "editor_username";

        /** Git 账号列 */
        private String usernameColumn = "git_username";

        /** 私人令牌列 */
        private String tokenColumn = "git_token";

        public String getTable() {
            return table;
        }

        public void setTable(String table) {
            this.table = table;
        }

        public String getUserColumn() {
            return userColumn;
        }

        public void setUserColumn(String userColumn) {
            this.userColumn = userColumn;
        }

        public String getUsernameColumn() {
            return usernameColumn;
        }

        public void setUsernameColumn(String usernameColumn) {
            this.usernameColumn = usernameColumn;
        }

        public String getTokenColumn() {
            return tokenColumn;
        }

        public void setTokenColumn(String tokenColumn) {
            this.tokenColumn = tokenColumn;
        }
    }

    /** 个人凭证配置 */
    public static class Credential {

        /** 凭证类型：NONE 回退全局账号，SSH 私钥，HTTPS 个人账号 */
        private CredentialType type = CredentialType.NONE;

        /** SSH 私钥文件路径，支持 ~ 前缀（解析为用户主目录）；不配则默认 ~/.ssh/id_rsa */
        private String privateKey;

        /** SSH 私钥口令，无口令可不填 */
        private String passphrase;

        /** HTTPS 模式的用户名 */
        private String username;

        /** HTTPS 模式的密码或私人令牌（Personal Access Token） */
        private String password;

        /**
         * 可选：同步前自动将 origin 远程地址改写为该值。
         * 典型用途：仓库全局配置为 https 地址，开发者切换为
         * git@gitee.com:xxx/xxx.git 以便用个人私钥拉取。
         */
        private String remoteUrl;

        public CredentialType getType() {
            return type;
        }

        public void setType(CredentialType type) {
            this.type = type;
        }

        public String getPrivateKey() {
            return privateKey;
        }

        public void setPrivateKey(String privateKey) {
            this.privateKey = privateKey;
        }

        public String getPassphrase() {
            return passphrase;
        }

        public void setPassphrase(String passphrase) {
            this.passphrase = passphrase;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getRemoteUrl() {
            return remoteUrl;
        }

        public void setRemoteUrl(String remoteUrl) {
            this.remoteUrl = remoteUrl;
        }
    }
}
