package com.magicapi.gitsync;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * MagicAPI Git 同步插件配置（统一前缀 magic-api.git-sync.*）
 * <p>
 * 主要能力与开关：
 * <ul>
 *   <li>conflict-check：保存时冲突检测（拒绝 + 三方对比 + 解决选项）</li>
 *   <li>author-inject：提交 author 注入编辑器登录用户（提交说明只记录填写备注，不自动拼接署名）</li>
 *   <li>preload-check：pull 后加载前校验与强制加载开关</li>
 *   <li>pull.lock-timeout：pull 互斥锁等待超时</li>
 *   <li>export.format：文档导出格式（md）</li>
 *   <li>auto-pull：服务器侧定时自动 pull（默认关闭，可配置间隔）</li>
 *   <li>credential.db：数据库凭证表（按编辑器用户匹配个人凭证，未命中/禁用/无效/解密失败时回退默认用户 default-user 的 Git 配置，默认用户不可用时提示先去配置用户；仅 credential.db.enabled=false 时回退全局 resource.git 账号）</li>
 * </ul>
 * 不再支持 yml 内嵌 credentials 列表，凭证来源为数据库凭证表（含默认用户回退）与全局账号（仅关闭数据库凭证时）。
 */
@ConfigurationProperties(prefix = "magic-api.git-sync")
public class MagicGitSyncProperties {

    /** 插件总开关，默认 true */
    private boolean enabled = true;

    /**
     * 保存/删除/重命名后是否自动提交并推送，默认 true（与官方 git 存储行为一致）。
     * 设为 false 时保存只写本地文件，由编辑器右上角"提交"按钮手动提交推送。
     */
    private boolean autoCommit = true;

    /**
     * 可选：同步前自动将 origin 远程地址改写为该值，
     * 保证本地克隆与凭证方式一致（如 https 凭证必须配 https 地址）
     */
    private String remoteUrl;

    /** 保存时冲突检测 */
    private ConflictCheck conflictCheck = new ConflictCheck();

    /** 提交者身份归属注入（只写入提交 author） */
    private AuthorInject authorInject = new AuthorInject();

    /** pull 后加载前校验 */
    private PreloadCheck preloadCheck = new PreloadCheck();

    /** pull 互斥与并发控制 */
    private Pull pull = new Pull();

    /** 文档导出 */
    private Export export = new Export();

    /** 服务器侧自动 pull */
    private AutoPull autoPull = new AutoPull();

    /** 远程变更检测（编辑器拉取按钮蓝色提示） */
    private StatusCheck statusCheck = new StatusCheck();

    /** 凭证配置（数据库表方式） */
    private Credential credential = new Credential();

    /** pre-push 校验钩子对接 */
    private PrePush prePush = new PrePush();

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

    public String getRemoteUrl() {
        return remoteUrl;
    }

    public void setRemoteUrl(String remoteUrl) {
        this.remoteUrl = remoteUrl;
    }

    public ConflictCheck getConflictCheck() {
        return conflictCheck;
    }

    public void setConflictCheck(ConflictCheck conflictCheck) {
        this.conflictCheck = conflictCheck;
    }

    public AuthorInject getAuthorInject() {
        return authorInject;
    }

    public void setAuthorInject(AuthorInject authorInject) {
        this.authorInject = authorInject;
    }

    public PreloadCheck getPreloadCheck() {
        return preloadCheck;
    }

    public void setPreloadCheck(PreloadCheck preloadCheck) {
        this.preloadCheck = preloadCheck;
    }

    public Pull getPull() {
        return pull;
    }

    public void setPull(Pull pull) {
        this.pull = pull;
    }

    public Export getExport() {
        return export;
    }

    public void setExport(Export export) {
        this.export = export;
    }

    public AutoPull getAutoPull() {
        return autoPull;
    }

    public void setAutoPull(AutoPull autoPull) {
        this.autoPull = autoPull;
    }

    public StatusCheck getStatusCheck() {
        return statusCheck;
    }

    public void setStatusCheck(StatusCheck statusCheck) {
        this.statusCheck = statusCheck;
    }

    public Credential getCredential() {
        return credential;
    }

    public void setCredential(Credential credential) {
        this.credential = credential;
    }

    public PrePush getPrePush() {
        return prePush;
    }

    public void setPrePush(PrePush prePush) {
        this.prePush = prePush;
    }

    /** 冲突检测配置 */
    public static class ConflictCheck {

        /** 冲突检测开关，默认 true */
        private boolean enabled = true;

        /** 冲突处理模式：仅支持 reject-with-diff（拒绝保存 + 三方对比 + 解决选项） */
        private String mode = "reject-with-diff";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }
    }

    /** 提交者归属注入配置 */
    public static class AuthorInject {

        /** 是否开启归属注入，默认 true */
        private boolean enabled = true;

        /** 无登录用户（或关闭注入时的回退）使用的默认提交标识 */
        private String defaultAuthor = "unknown";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getDefaultAuthor() {
            return defaultAuthor;
        }

        public void setDefaultAuthor(String defaultAuthor) {
            this.defaultAuthor = defaultAuthor;
        }
    }

    /** pull 后加载前校验配置 */
    public static class PreloadCheck {

        /** 校验开关，默认 true */
        private boolean enabled = true;

        /** 是否允许强制加载（跳过校验），默认 true */
        private boolean forceLoadEnabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isForceLoadEnabled() {
            return forceLoadEnabled;
        }

        public void setForceLoadEnabled(boolean forceLoadEnabled) {
            this.forceLoadEnabled = forceLoadEnabled;
        }
    }

    /** pull 互斥配置 */
    public static class Pull {

        /** pull 互斥锁等待超时，默认 30s */
        private Duration lockTimeout = Duration.ofSeconds(30);

        public Duration getLockTimeout() {
            return lockTimeout;
        }

        public void setLockTimeout(Duration lockTimeout) {
            this.lockTimeout = lockTimeout;
        }
    }

    /** 远程变更检测配置：前端轮询 /magic/git-sync/status，远程有新提交时拉取按钮变蓝（IDEA 风格） */
    public static class StatusCheck {

        /** 是否开启远程变更检测，默认 true */
        private boolean enabled = true;

        /** 前端轮询间隔，默认 20s（允许范围 5s~300s） */
        private Duration interval = Duration.ofSeconds(20);

        /** 后端 fetch 结果缓存时长，默认 5s，避免多标签/多用户频繁访问远端 */
        private Duration fetchCache = Duration.ofSeconds(5);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        public Duration getFetchCache() {
            return fetchCache;
        }

        public void setFetchCache(Duration fetchCache) {
            this.fetchCache = fetchCache;
        }
    }

    /** 文档导出配置 */
    public static class Export {

        /** 导出格式，默认 md */
        private String format = "md";

        public String getFormat() {
            return format;
        }

        public void setFormat(String format) {
            this.format = format;
        }
    }

    /** 服务器侧自动 pull 配置 */
    public static class AutoPull {

        /** 是否开启定时自动 pull，默认 false */
        private boolean enabled = false;

        /** 自动 pull 间隔，默认 5m */
        private Duration interval = Duration.ofMinutes(5);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }
    }

    /** 凭证配置 */
    public static class Credential {

        /** 数据库凭证表配置 */
        private Db db = new Db();

        public Db getDb() {
            return db;
        }

        public void setDb(Db db) {
            this.db = db;
        }
    }

    /**
     * 数据库凭证表配置。
     * 命中且 enabled=1 时使用个人 Git 账号；未命中/禁用/无效时默认使用 defaultUser（admin）在表中的 Git 配置；
     * 数据库凭证启用时表中必须存在可用的 defaultUser 配置，否则提示先去配置用户。
     */
    public static class Db {

        /** 是否启用数据库凭证，默认 true */
        private boolean enabled = true;

        /** 凭证表名，默认 magic_git_sync_credential */
        private String table = "magic_git_sync_credential";

        /** 默认 Git 用户（未命中个人凭证时回退使用该用户在凭证表中的 Git 配置），默认 admin */
        private String defaultUser = "admin";

        /** 编辑器登录用户名列 */
        private String userColumn = "editor_username";

        /** Git 账号列 */
        private String usernameColumn = "git_username";

        /** 私人令牌列 */
        private String tokenColumn = "git_token";

        /** Web 登录密码列（明文；为空时不启用数据库 Web 登录校验） */
        private String passwordColumn = "web_password";

        /** 启用列（为空时不按启用列过滤） */
        private String enabledColumn = "enabled";

        /** 凭证缓存 TTL，默认 5m */
        private Duration cacheTtl = Duration.ofMinutes(5);

        /** 令牌解密密钥（建议通过环境变量注入）；未配置则按明文处理并告警 */
        private String tokenEncryptKey;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getTable() {
            return table;
        }

        public void setTable(String table) {
            this.table = table;
        }

        public String getDefaultUser() {
            return defaultUser;
        }

        public void setDefaultUser(String defaultUser) {
            this.defaultUser = defaultUser;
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

        public String getPasswordColumn() {
            return passwordColumn;
        }

        public void setPasswordColumn(String passwordColumn) {
            this.passwordColumn = passwordColumn;
        }

        public String getEnabledColumn() {
            return enabledColumn;
        }

        public void setEnabledColumn(String enabledColumn) {
            this.enabledColumn = enabledColumn;
        }

        public Duration getCacheTtl() {
            return cacheTtl;
        }

        public void setCacheTtl(Duration cacheTtl) {
            this.cacheTtl = cacheTtl;
        }

        public String getTokenEncryptKey() {
            return tokenEncryptKey;
        }

        public void setTokenEncryptKey(String tokenEncryptKey) {
            this.tokenEncryptKey = tokenEncryptKey;
        }
    }

    /** pre-push 校验钩子对接配置 */
    public static class PrePush {

        /**
         * 校验接口（POST /magic/git-sync/validate）的共享令牌（可选）。
         * 配置后，pre-push 钩子需在 X-Git-Sync-Token 请求头携带该值。
         */
        private String token;

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }
    }
}
