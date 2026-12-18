package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.ssssssss.magicapi.git.MagicGitProperties;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Git 凭证解析服务
 * <p>
 * 凭证来源按优先级解析：
 * <ol>
 *   <li>数据库凭证表（credential.db，按编辑器登录用户名查表，命中且 enabled=1 时使用个人 Git 账号）</li>
 *   <li>数据库默认用户（credential.db.default-user，默认 admin）在凭证表中的 Git 配置：
 *       未登录 / 未命中 / 禁用 / 凭证无效 / 查询异常时回退使用；
 *       默认用户也不可用时抛出异常提示先去配置用户</li>
 *   <li>全局账号：magic-api.resource.git（仅当 credential.db.enabled=false 时使用）</li>
 * </ol>
 * 查表结果带 TTL 缓存（默认 5 分钟），避免每次提交打库；可通过 {@link #refreshCache()} 立即失效。
 * 日志记录凭证来源（db / default / global），不打印令牌明文。
 * <p>
 * 同时提供 magic-api Web 编辑器登录密码校验（{@link #verifyWebPassword(String, String)}）：
 * 从同一张凭证表的明文密码列（默认 web_password）按编辑器用户名查库比对，
 * 供宿主 AuthorizationInterceptor 与内置硬编码账号并存使用（不在此处缓存，改表即时生效）。
 */
public class CredentialService {

    private static final Logger log = LoggerFactory.getLogger(CredentialService.class);

    public static final String SOURCE_DB = "db";

    public static final String SOURCE_GLOBAL = "global";

    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]*(\\.[A-Za-z_][A-Za-z0-9_$]*)?$");

    private static final String DEFAULT_USER_FALLBACK = "admin";

    private final MagicGitSyncProperties properties;

    private final MagicGitProperties gitProperties;

    private final ObjectProvider<DataSource> dataSourceProvider;

    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    private final AtomicBoolean plaintextWarned = new AtomicBoolean(false);

    private final AtomicBoolean defaultUserWarned = new AtomicBoolean(false);

    public CredentialService(MagicGitSyncProperties properties,
                             MagicGitProperties gitProperties,
                             ObjectProvider<DataSource> dataSourceProvider) {
        this.properties = properties;
        this.gitProperties = gitProperties;
        this.dataSourceProvider = dataSourceProvider;
    }

    /**
     * 解析指定编辑器用户应使用的 Git 凭证。
     * <p>
     * 数据库凭证启用时：按编辑器用户名查表，命中且有效则使用个人 Git 账号；
     * 否则回退使用默认用户（default-user，默认 admin）在凭证表中的 Git 配置；
     * 默认用户也不存在或不可用时抛出异常，提示先去配置用户。
     * 数据库凭证关闭时：回退 magic-api.resource.git 全局账号。
     */
    public ResolvedCredential resolve(String editorUsername) {
        if (!isDbEnabled()) {
            String gitUsername = gitProperties.getUsername();
            log.info("MagicAPI Git 凭证来源: {}, 编辑器用户: {}, Git账号: {}",
                    SOURCE_GLOBAL, editorUsername, gitUsername);
            return new ResolvedCredential(gitUsername, gitProperties.getPassword(), SOURCE_GLOBAL);
        }
        String defaultUser = defaultUser();
        boolean hasEditorUser = editorUsername != null && !editorUsername.isEmpty();
        boolean editorIsDefault = hasEditorUser && defaultUser.equals(editorUsername);
        if (hasEditorUser) {
            // 默认用户未命中时不缓存失败结果，配置入库后下次操作即时生效
            ResolvedCredential fromDb = lookupWithCache(editorUsername, !editorIsDefault);
            if (fromDb != null) {
                if (editorIsDefault) {
                    defaultUserWarned.set(false);
                }
                log.info("MagicAPI Git 凭证来源: {}, 编辑器用户: {}, Git账号: {}",
                        SOURCE_DB, editorUsername, fromDb.getGitUsername());
                return fromDb;
            }
            if (editorIsDefault) {
                throw defaultUserMissing(defaultUser);
            }
        }
        ResolvedCredential fromDefault = lookupWithCache(defaultUser, false);
        if (fromDefault != null) {
            defaultUserWarned.set(false);
            log.info("MagicAPI Git 凭证来源: {}, 编辑器用户: {}, 默认用户: {}, Git账号: {}",
                    SOURCE_DB, editorUsername, defaultUser, fromDefault.getGitUsername());
            return fromDefault;
        }
        throw defaultUserMissing(defaultUser);
    }

    /** 清空凭证缓存（新增/调整成员后无需重启即可生效） */
    public void refreshCache() {
        cache.clear();
        defaultUserWarned.set(false);
        log.info("MagicAPI Git 凭证缓存已刷新");
    }

    /**
     * 校验 magic-api Web 编辑器登录密码（明文密码）
     * <p>
     * 从凭证表按编辑器用户名查询明文密码列（默认 web_password）：
     * 仅在数据库凭证启用、记录存在、enabled 为启用状态、密码非空且与输入一致时返回 true；
     * 未命中 / 密码为空 / 禁用 / 查询异常一律返回 false，由调用方继续按原有内存账号回退，
     * 实现“数据表与硬编码账号并存，两者均可登录”。
     * 不做缓存，改表后下次登录即时生效；日志只记录用户名，不打印密码。
     */
    public boolean verifyWebPassword(String editorUsername, String password) {
        if (editorUsername == null || editorUsername.isEmpty() || password == null || password.isEmpty()) {
            return false;
        }
        if (!isDbEnabled()) {
            return false;
        }
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            return false;
        }
        MagicGitSyncProperties.Db db = properties.getCredential().getDb();
        String table = safeIdentifier(db.getTable(), true);
        String userColumn = safeIdentifier(db.getUserColumn(), false);
        String passwordColumn = safeIdentifier(db.getPasswordColumn(), false);
        String enabledColumn = safeIdentifier(db.getEnabledColumn(), false);
        if (passwordColumn == null) {
            // 未配置密码列：不启用数据库 Web 登录校验（返回 false 回退内置账号）
            return false;
        }
        if (table == null || userColumn == null) {
            log.warn("MagicAPI Git 数据库凭证表/列配置非法，跳过数据库 Web 登录校验");
            return false;
        }
        final String enabledColName = enabledColumn;
        StringBuilder sql = new StringBuilder("SELECT ").append(passwordColumn);
        if (enabledColName != null) {
            sql.append(", ").append(enabledColName);
        }
        sql.append(" FROM ").append(table).append(" WHERE ").append(userColumn).append(" = ?");
        try {
            return new JdbcTemplate(dataSource).query(sql.toString(), rs -> {
                if (!rs.next()) {
                    return false;
                }
                if (enabledColName != null && !isEnabledValue(rs, enabledColName)) {
                    log.info("MagicAPI Git 数据库用户已禁用(enabled 非启用状态)，跳过数据库 Web 登录: {}", editorUsername);
                    return false;
                }
                String stored = rs.getString(1);
                if (stored == null || stored.isEmpty()) {
                    return false;
                }
                boolean matched = MessageDigest.isEqual(
                        stored.getBytes(StandardCharsets.UTF_8),
                        password.getBytes(StandardCharsets.UTF_8));
                if (matched) {
                    log.info("MagicAPI Git Web 登录来源: db, 编辑器用户: {}", editorUsername);
                }
                return matched;
            }, editorUsername);
        } catch (Exception e) {
            log.warn("MagicAPI Git 查询凭证表 {} 校验 Web 登录失败（如表尚未升级，请先增加 {} 列），已回退内置账号校验: {}",
                    table, passwordColumn, e.getMessage());
            return false;
        }
    }

    private boolean isDbEnabled() {
        MagicGitSyncProperties.Db db = properties.getCredential().getDb();
        return db != null && db.isEnabled() && db.getTable() != null && !db.getTable().trim().isEmpty();
    }

    private String defaultUser() {
        MagicGitSyncProperties.Db db = properties.getCredential().getDb();
        String user = db == null ? null : db.getDefaultUser();
        return user == null || user.trim().isEmpty() ? DEFAULT_USER_FALLBACK : user.trim();
    }

    /** 默认用户不可用时的提示异常（不缓存失败结果，配置后即可生效） */
    private IllegalStateException defaultUserMissing(String defaultUser) {
        String table = safeIdentifier(properties.getCredential().getDb().getTable(), true);
        String tableName = table == null ? "magic_git_sync_credential" : table;
        if (defaultUserWarned.compareAndSet(false, true)) {
            log.warn("MagicAPI Git 数据库凭证表 {} 中不存在可用的默认用户[{}]配置，请先去配置用户", tableName, defaultUser);
        }
        return new IllegalStateException("请先去配置用户，数据库凭证表 " + tableName
                + " 中不存在可用的默认用户[" + defaultUser + "]配置（需要 editor_username='" + defaultUser
                + "'、enabled=1、git_username/git_token 非空）");
    }

    private ResolvedCredential lookupWithCache(String editorUsername, boolean cacheMiss) {
        long ttlMs = cacheTtlMillis();
        if (ttlMs > 0) {
            CacheEntry entry = cache.get(editorUsername);
            if (entry != null && entry.expireAt > System.currentTimeMillis()) {
                return entry.credential;
            }
        }
        QueryResult result = queryDb(editorUsername);
        if (result.cacheable && ttlMs > 0 && (result.credential != null || cacheMiss)) {
            cache.put(editorUsername, new CacheEntry(result.credential, System.currentTimeMillis() + ttlMs));
        }
        return result.credential;
    }

    private long cacheTtlMillis() {
        MagicGitSyncProperties.Db db = properties.getCredential().getDb();
        if (db == null || db.getCacheTtl() == null) {
            return 5 * 60 * 1000L;
        }
        return Math.max(0L, db.getCacheTtl().toMillis());
    }

    private QueryResult queryDb(String editorUsername) {
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            log.warn("MagicAPI Git 已启用数据库凭证但应用中没有可用的 DataSource，无法查询凭证表");
            return QueryResult.notCacheable();
        }
        MagicGitSyncProperties.Db db = properties.getCredential().getDb();
        String table = safeIdentifier(db.getTable(), true);
        String userColumn = safeIdentifier(db.getUserColumn(), false);
        String usernameColumn = safeIdentifier(db.getUsernameColumn(), false);
        String tokenColumn = safeIdentifier(db.getTokenColumn(), false);
        String enabledColumn = safeIdentifier(db.getEnabledColumn(), false);
        if (table == null || userColumn == null || usernameColumn == null || tokenColumn == null) {
            log.warn("MagicAPI Git 数据库凭证表/列配置非法，无法查询凭证表");
            return QueryResult.notCacheable();
        }
        final String enabledColName = enabledColumn;
        StringBuilder sql = new StringBuilder("SELECT ").append(usernameColumn).append(", ").append(tokenColumn);
        if (enabledColName != null) {
            sql.append(", ").append(enabledColName);
        }
        sql.append(" FROM ").append(table).append(" WHERE ").append(userColumn).append(" = ?");
        try {
            return new JdbcTemplate(dataSource).query(sql.toString(), rs -> {
                if (!rs.next()) {
                    return QueryResult.cacheable(null);
                }
                if (enabledColName != null && !isEnabledValue(rs, enabledColName)) {
                    log.info("MagicAPI Git 数据库凭证已禁用(enabled 非启用状态)，编辑器用户: {}", editorUsername);
                    return QueryResult.cacheable(null);
                }
                String gitUsername = rs.getString(1);
                String rawToken = rs.getString(2);
                if (gitUsername == null || gitUsername.trim().isEmpty()
                        || rawToken == null || rawToken.trim().isEmpty()) {
                    log.warn("MagicAPI Git 数据库凭证不完整(git_username/git_token 为空)，编辑器用户: {}", editorUsername);
                    return QueryResult.cacheable(null);
                }
                String token;
                try {
                    String key = db.getTokenEncryptKey() == null ? null : db.getTokenEncryptKey().trim();
                    if (!TokenCipher.isEncrypted(rawToken) && (key == null || key.isEmpty())
                            && plaintextWarned.compareAndSet(false, true)) {
                        log.warn("MagicAPI Git 未配置 credential.db.token-encrypt-key，凭证令牌按明文处理（建议配置密钥并加密存储）");
                    }
                    token = TokenCipher.decrypt(rawToken.trim(), key);
                } catch (Exception e) {
                    log.warn("MagicAPI Git 凭证令牌解密失败，回退默认用户账号, 编辑器用户: {}, 原因: {}",
                            editorUsername, e.getMessage());
                    return QueryResult.cacheable(null);
                }
                return QueryResult.cacheable(
                        new ResolvedCredential(gitUsername.trim(), token, SOURCE_DB));
            }, editorUsername);
        } catch (Exception e) {
            log.warn("MagicAPI Git 查询凭证表 {} 失败，回退默认用户账号: {}", table, e.getMessage());
            return QueryResult.notCacheable();
        }
    }

    private boolean isEnabledValue(ResultSet rs, String column) throws SQLException {
        try {
            Object value = rs.getObject(column);
            if (value == null) {
                return false;
            }
            if (value instanceof Boolean) {
                return (Boolean) value;
            }
            if (value instanceof Number) {
                return ((Number) value).intValue() != 0;
            }
            String text = value.toString().trim();
            return "1".equals(text) || "true".equalsIgnoreCase(text)
                    || "y".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text);
        } catch (Exception e) {
            try {
                return rs.getBoolean(column);
            } catch (Exception ignored) {
                return false;
            }
        }
    }

    private String safeIdentifier(String identifier, boolean allowSchema) {
        if (identifier == null) {
            return null;
        }
        String value = identifier.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (!allowSchema && value.contains(".")) {
            return null;
        }
        return IDENTIFIER.matcher(value).matches() ? value : null;
    }

    private static final class CacheEntry {
        private final ResolvedCredential credential;
        private final long expireAt;

        private CacheEntry(ResolvedCredential credential, long expireAt) {
            this.credential = credential;
            this.expireAt = expireAt;
        }
    }

    private static final class QueryResult {
        private final boolean cacheable;
        private final ResolvedCredential credential;

        private QueryResult(boolean cacheable, ResolvedCredential credential) {
            this.cacheable = cacheable;
            this.credential = credential;
        }

        static QueryResult cacheable(ResolvedCredential credential) {
            return new QueryResult(true, credential);
        }

        static QueryResult notCacheable() {
            return new QueryResult(false, null);
        }
    }

    /** 解析后的 Git 凭证 */
    public static final class ResolvedCredential {

        private final String gitUsername;
        private final String gitPassword;
        private final String source;

        public ResolvedCredential(String gitUsername, String gitPassword, String source) {
            this.gitUsername = gitUsername;
            this.gitPassword = gitPassword;
            this.source = source;
        }

        public String getGitUsername() {
            return gitUsername;
        }

        public String getGitPassword() {
            return gitPassword;
        }

        /** 凭证来源：db（含回退默认用户）或 global（仅关闭数据库凭证时） */
        public String getSource() {
            return source;
        }
    }
}
