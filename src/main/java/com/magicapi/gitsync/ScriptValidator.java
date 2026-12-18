package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.script.MagicScript;
import org.ssssssss.script.MagicScriptEngineFactory;

import javax.script.ScriptEngine;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MagicAPI 脚本校验器（加载前校验 / pre-push 校验 / 导出前轻量校验共用）
 * <p>
 * 校验项：
 * <ol>
 *   <li>脚本语法可解析（magic-script 编译，error）</li>
 *   <li>SQL 引用的表/字段存在于默认数据源 schema（简单静态 SQL，error；
 *       动态 SQL（含 ${}）、复杂 SQL（join/子查询/函数）跳过表字段校验避免误报）</li>
 *   <li>入参有校验（引用 body. 但未发现 assert/判空，warning）</li>
 *   <li>返回结构符合契约（无 return 语句时提示无法确认返回结构，warning）</li>
 *   <li>SQL 拼接风险（字符串拼接 SQL、${} 拼接，warning）</li>
 * </ol>
 * 仅 level=error 的校验项阻断加载 / push；warning 仅提示。
 */
public class ScriptValidator {

    private static final Logger log = LoggerFactory.getLogger(ScriptValidator.class);

    public static final String LEVEL_ERROR = "error";

    public static final String LEVEL_WARNING = "warning";

    private static final int MAX_SCRIPT_SIZE = 2 * 1024 * 1024;

    private static final long META_CACHE_TTL_MS = 10 * 60 * 1000L;

    private static final Pattern TABLE_PATTERN = Pattern.compile(
            "(?i)\\b(?:from|join|update|into)\\s+([A-Za-z_`\\[][\\w$`\\]]*(?:\\.[A-Za-z_`\\[][\\w$`\\]]*)?)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SELECT_PATTERN = Pattern.compile(
            "(?is)\\bselect\\s+(.+?)\\s+from\\s+([A-Za-z_`\\[][\\w$`\\]]*(?:\\.[A-Za-z_`\\[][\\w$`\\]]*)?)");

    private static final Pattern SQL_CONCAT_PATTERN = Pattern.compile(
            "(?i)[\"'][^\"'\\n]*(?:select|insert|update|delete)\\b[^\"'\\n]*[\"']\\s*\\+");

    private static final Pattern SQL_DOLLAR_PATTERN = Pattern.compile(
            "(?is)\\b(?:select|insert|update|delete)\\b[^;\"']{0,400}?\\$\\{");

    private static final Pattern BODY_ACCESS_PATTERN = Pattern.compile("\\bbody\\s*\\.");

    private static final Pattern ASSERT_PATTERN = Pattern.compile("\\bassert\\b");

    private static final Pattern IF_NULL_CHECK_PATTERN = Pattern.compile(
            "(?i)\\bif\\s*\\([^)]{0,200}(?:null|empty|isEmpty|isBlank|!\\s*[\\w.]+\\s*\\))");

    private static final Pattern RETURN_PATTERN = Pattern.compile("(?m)(^|[;{}\\s])return\\b");

    private static final Pattern SIMPLE_SELECT_LIST = Pattern.compile("[A-Za-z_][\\w$]*(\\.[A-Za-z_][\\w$]*)?");

    private static final Set<String> SYSTEM_SCHEMAS = new HashSet<>(
            Arrays.asList("information_schema", "mysql", "performance_schema", "sys", "pg_catalog"));

    private final ObjectProvider<DataSource> dataSourceProvider;

    /** 复用的脚本引擎实例：仅用于语法解析/编译，MagicScript 内部有线程安全编译缓存 */
    private final ScriptEngine scriptEngine = new MagicScriptEngineFactory().getScriptEngine();

    /** 表元数据缓存（表是否存在 + 全部字段小写集合），按表批量加载避免每列多次元数据查询 */
    private final ConcurrentHashMap<String, CachedTableMeta> tableMetaCache = new ConcurrentHashMap<>();

    public ScriptValidator(ObjectProvider<DataSource> dataSourceProvider) {
        this.dataSourceProvider = dataSourceProvider;
    }

    /**
     * 校验脚本内容
     *
     * @param interfacePath 接口标识（用于错误信息定位，如 GET /api/user/list）
     * @param script        脚本内容
     */
    public List<Issue> validate(String interfacePath, String script) {
        return doValidate(interfacePath, script, null);
    }

    /**
     * 校验接口实体
     *
     * @param api  接口实体
     * @param file 文件相对路径（可为空）
     */
    public List<Issue> validateApi(ApiInfo api, String file) {
        String path = buildDisplayPath(api, file);
        return doValidate(path, api == null ? null : api.getScript(), file);
    }

    private List<Issue> doValidate(String interfacePath, String script, String file) {
        List<Issue> issues = new ArrayList<>();
        String path = interfacePath == null ? "" : interfacePath;
        if (script == null || script.trim().isEmpty()) {
            issues.add(Issue.error(path, "脚本内容为空", file));
            return issues;
        }
        if (script.length() > MAX_SCRIPT_SIZE) {
            issues.add(Issue.warning(path, "脚本过大，已跳过校验", file));
            return issues;
        }
        if (!checkSyntax(path, script, file, issues)) {
            // 语法不通过时跳过后续静态分析，避免误报
            return issues;
        }
        checkSqlTablesAndColumns(path, script, file, issues);
        checkParameterValidation(path, script, file, issues);
        checkReturnStructure(path, script, file, issues);
        checkSqlInjectionRisks(path, script, file, issues);
        return issues;
    }

    /** 是否有阻断级错误 */
    public static boolean hasErrors(List<Issue> issues) {
        if (issues == null) {
            return false;
        }
        for (Issue issue : issues) {
            if (issue.errorLevel()) {
                return true;
            }
        }
        return false;
    }

    private boolean checkSyntax(String interfacePath, String script, String file, List<Issue> issues) {
        try {
            MagicScript magicScript = MagicScript.create(script, scriptEngine);
            magicScript.compile();
            return true;
        } catch (Throwable t) {
            issues.add(Issue.error(interfacePath, "脚本语法错误: " + cleanMessage(t), file));
            return false;
        }
    }

    private void checkSqlTablesAndColumns(String interfacePath, String script, String file, List<Issue> issues) {
        if (script.contains("${")) {
            // 动态 SQL 无法静态确定表名，跳过表字段校验（${} 注入风险由 checkSqlInjectionRisks 提示）
            return;
        }
        Set<String> tables = new LinkedHashSet<>();
        Matcher tableMatcher = TABLE_PATTERN.matcher(script);
        while (tableMatcher.find()) {
            String table = normalizeIdentifier(tableMatcher.group(1));
            if (table != null && !isIgnoredTable(table)) {
                tables.add(table);
            }
        }
        if (tables.isEmpty()) {
            return;
        }
        Map<String, Set<String>> columnsByTable = collectSimpleSelectColumns(script);

        // 优先读取表元数据缓存；全部命中时无需获取数据库连接
        Map<String, TableMeta> metas = new LinkedHashMap<>();
        boolean cacheMiss = false;
        for (String table : tables) {
            TableMeta cached = cachedTableMeta(table);
            if (cached == null) {
                cacheMiss = true;
            } else {
                metas.put(table, cached);
            }
        }
        if (cacheMiss) {
            DataSource dataSource = dataSourceProvider.getIfAvailable();
            if (dataSource == null) {
                issues.add(Issue.warning(interfacePath, "应用中没有可用的 DataSource，已跳过表/字段校验", file));
                return;
            }
            try (Connection connection = dataSource.getConnection()) {
                for (String table : tables) {
                    if (metas.containsKey(table)) {
                        continue;
                    }
                    TableMeta meta = loadTableMeta(connection, table);
                    if (meta == null) {
                        issues.add(Issue.warning(interfacePath, "无法查询数据库元数据，已跳过表/字段校验", file));
                        return;
                    }
                    metas.put(table, meta);
                }
            } catch (Exception e) {
                issues.add(Issue.warning(interfacePath, "无法连接数据库校验表字段，已跳过: " + notNullMessage(e), file));
                return;
            }
        }
        for (String table : tables) {
            TableMeta meta = metas.get(table);
            if (meta == null) {
                issues.add(Issue.warning(interfacePath, "无法查询数据库元数据，已跳过表/字段校验", file));
                return;
            }
            if (!meta.exists) {
                issues.add(Issue.error(interfacePath, "数据表不存在: " + table, file));
                continue;
            }
            Set<String> columns = columnsByTable.get(table);
            if (columns == null) {
                continue;
            }
            for (String column : columns) {
                if (!meta.columns.contains(column.toLowerCase(Locale.ROOT))) {
                    issues.add(Issue.error(interfacePath, "数据表 " + table + " 中不存在字段: " + column, file));
                }
            }
        }
    }

    /**
     * 从简单 select 语句（单表、无函数/无星号/无动态变量）中提取引用的字段
     */
    private Map<String, Set<String>> collectSimpleSelectColumns(String script) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        Matcher matcher = SELECT_PATTERN.matcher(script);
        while (matcher.find()) {
            String columnList = matcher.group(1);
            String table = normalizeIdentifier(matcher.group(2));
            if (table == null || isIgnoredTable(table)) {
                continue;
            }
            if (columnList.length() > 500 || columnList.indexOf(';') >= 0 || columnList.indexOf('(') >= 0
                    || columnList.indexOf('*') >= 0 || columnList.indexOf('#') >= 0
                    || columnList.toUpperCase(Locale.ROOT).contains("DISTINCT")) {
                continue;
            }
            Set<String> columns = result.get(table);
            if (columns == null) {
                columns = new LinkedHashSet<>();
                result.put(table, columns);
            }
            for (String rawItem : columnList.split(",")) {
                String item = rawItem.trim();
                if (item.isEmpty()) {
                    continue;
                }
                item = item.replaceAll("(?is)\\s+as\\s+[\\w`\\[\\]]+$", "").trim();
                String[] parts = item.split("\\s+");
                if (parts.length == 0) {
                    continue;
                }
                String token = normalizeIdentifier(parts[0]);
                if (token == null) {
                    continue;
                }
                String column = token;
                int dot = token.lastIndexOf('.');
                if (dot >= 0) {
                    column = token.substring(dot + 1);
                }
                if (SIMPLE_SELECT_LIST.matcher(column).matches()) {
                    columns.add(column);
                }
            }
        }
        return result;
    }

    private void checkParameterValidation(String interfacePath, String script, String file, List<Issue> issues) {
        if (BODY_ACCESS_PATTERN.matcher(script).find()
                && !ASSERT_PATTERN.matcher(script).find()
                && !IF_NULL_CHECK_PATTERN.matcher(script).find()) {
            issues.add(Issue.warning(interfacePath,
                    "接口引用了入参(body.)但未发现参数校验逻辑（建议使用 assert 或判空校验）", file));
        }
    }

    private void checkReturnStructure(String interfacePath, String script, String file, List<Issue> issues) {
        if (!RETURN_PATTERN.matcher(script).find()) {
            issues.add(Issue.warning(interfacePath, "脚本未发现 return 返回语句，返回结构无法确认", file));
        }
    }

    private void checkSqlInjectionRisks(String interfacePath, String script, String file, List<Issue> issues) {
        if (SQL_CONCAT_PATTERN.matcher(script).find()) {
            issues.add(Issue.warning(interfacePath,
                    "检测到 SQL 字符串拼接（\"...\" + 变量），存在 SQL 注入风险，建议改用参数占位符", file));
        }
        if (SQL_DOLLAR_PATTERN.matcher(script).find()) {
            issues.add(Issue.warning(interfacePath,
                    "检测到 SQL 中使用 ${} 直接拼接变量，存在 SQL 注入风险，请确认来源可信", file));
        }
    }

    private TableMeta cachedTableMeta(String table) {
        CachedTableMeta cached = tableMetaCache.get(table.toLowerCase(Locale.ROOT));
        if (cached != null && cached.expireAt > System.currentTimeMillis()) {
            return cached.meta;
        }
        return null;
    }

    private TableMeta loadTableMeta(Connection connection, String table) {
        try {
            TableMeta meta = queryTableMeta(connection, table);
            putTableMeta(table, new CachedTableMeta(meta, System.currentTimeMillis() + META_CACHE_TTL_MS));
            return meta;
        } catch (Exception e) {
            log.debug("查询表元数据失败 {}: {}", table, e.getMessage());
            return null;
        }
    }

    private void putTableMeta(String table, CachedTableMeta cached) {
        if (tableMetaCache.size() > 2048) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, CachedTableMeta> entry : tableMetaCache.entrySet()) {
                if (entry.getValue().expireAt <= now) {
                    tableMetaCache.remove(entry.getKey(), entry.getValue());
                }
            }
            if (tableMetaCache.size() > 2048) {
                tableMetaCache.clear();
            }
        }
        tableMetaCache.put(table.toLowerCase(Locale.ROOT), cached);
    }

    /** 一次查询加载整表元数据（是否存在 + 全部字段集合），避免每个字段重复请求数据库元数据 */
    private TableMeta queryTableMeta(Connection connection, String table) throws Exception {
        String schema = null;
        String name = table;
        int dot = table.indexOf('.');
        if (dot > 0) {
            schema = table.substring(0, dot);
            name = table.substring(dot + 1);
        }
        DatabaseMetaData meta = connection.getMetaData();
        String catalog = null;
        try {
            catalog = connection.getCatalog();
        } catch (Exception ignored) {
            // 部分驱动不支持 catalog
        }
        String[] types = {"TABLE", "VIEW"};
        String matchedTable = null;
        for (String candidate : caseVariants(name)) {
            if (queryTables(meta, catalog, schema, candidate, types)
                    || queryTables(meta, null, schema, candidate, types)) {
                matchedTable = candidate;
                break;
            }
        }
        TableMeta result = new TableMeta();
        if (matchedTable == null) {
            result.exists = false;
            result.columns = new HashSet<>();
            return result;
        }
        result.exists = true;
        Set<String> columns = new HashSet<>();
        // 优先用命中的表名大小写查询字段，再尝试其他变体
        List<String> orderedCandidates = new ArrayList<>(caseVariants(name));
        orderedCandidates.remove(matchedTable);
        orderedCandidates.add(0, matchedTable);
        for (String candidate : orderedCandidates) {
            if (collectColumns(meta, catalog, schema, candidate, columns)
                    || collectColumns(meta, null, schema, candidate, columns)) {
                break;
            }
        }
        result.columns = columns;
        return result;
    }

    private boolean queryTables(DatabaseMetaData meta, String catalog, String schema,
                                String table, String[] types) throws Exception {
        try (ResultSet rs = meta.getTables(catalog, schema, table, types)) {
            return rs.next();
        }
    }

    /** 一次性读取表下全部字段名（小写）；有返回行时返回 true */
    private boolean collectColumns(DatabaseMetaData meta, String catalog, String schema,
                                   String table, Set<String> columns) throws Exception {
        boolean found = false;
        try (ResultSet rs = meta.getColumns(catalog, schema, table, null)) {
            while (rs.next()) {
                String column = rs.getString("COLUMN_NAME");
                if (column != null && !column.trim().isEmpty()) {
                    columns.add(column.trim().toLowerCase(Locale.ROOT));
                    found = true;
                }
            }
        }
        return found;
    }

    private List<String> caseVariants(String name) {
        List<String> variants = new ArrayList<>(3);
        variants.add(name);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.equals(name)) {
            variants.add(lower);
        }
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.equals(name) && !upper.equals(lower)) {
            variants.add(upper);
        }
        return variants;
    }

    private String normalizeIdentifier(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().replace("`", "").replace("[", "").replace("]", "");
        if (value.isEmpty()) {
            return null;
        }
        if (!value.matches("[A-Za-z_][\\w$]*(\\.[A-Za-z_][\\w$]*)?")) {
            return null;
        }
        return value;
    }

    private boolean isIgnoredTable(String table) {
        String lower = table.toLowerCase(Locale.ROOT);
        int dot = lower.indexOf('.');
        if (dot > 0) {
            String schema = lower.substring(0, dot);
            if (SYSTEM_SCHEMAS.contains(schema)) {
                return true;
            }
            lower = lower.substring(dot + 1);
        }
        return "dual".equals(lower) || SYSTEM_SCHEMAS.contains(lower);
    }

    private String buildDisplayPath(ApiInfo api, String file) {
        if (api != null) {
            String path = api.getPath();
            if (path == null || path.trim().isEmpty()) {
                path = api.getName();
            }
            String method = api.getMethod() == null ? "" : api.getMethod().trim();
            String p = path == null ? "" : path.trim();
            if (!p.isEmpty()) {
                return method.isEmpty() ? p : method + " " + p;
            }
        }
        return file == null ? "" : file;
    }

    private String cleanMessage(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.trim().isEmpty()) {
            message = t.toString();
        }
        message = message.replace("\r", " ").replace("\n", " ").trim();
        if (message.length() > 300) {
            message = message.substring(0, 300) + "...";
        }
        return message;
    }

    private String notNullMessage(Throwable t) {
        String message = t.getMessage();
        return message == null || message.trim().isEmpty() ? t.getClass().getSimpleName() : message.trim();
    }

    private static final class TableMeta {
        private boolean exists;
        private Set<String> columns;
    }

    private static final class CachedTableMeta {
        private final TableMeta meta;
        private final long expireAt;

        private CachedTableMeta(TableMeta meta, long expireAt) {
            this.meta = meta;
            this.expireAt = expireAt;
        }
    }

    /** 单条校验结果 */
    public static final class Issue {

        private final String interfacePath;

        private final String level;

        private final String message;

        private final String file;

        private Issue(String interfacePath, String level, String message, String file) {
            this.interfacePath = interfacePath;
            this.level = level;
            this.message = message;
            this.file = file;
        }

        public static Issue error(String interfacePath, String message, String file) {
            return new Issue(interfacePath, LEVEL_ERROR, message, file);
        }

        public static Issue warning(String interfacePath, String message, String file) {
            return new Issue(interfacePath, LEVEL_WARNING, message, file);
        }

        public String getInterfacePath() {
            return interfacePath;
        }

        public String getLevel() {
            return level;
        }

        public String getMessage() {
            return message;
        }

        public String getFile() {
            return file;
        }

        public boolean errorLevel() {
            return LEVEL_ERROR.equalsIgnoreCase(level);
        }
    }
}
