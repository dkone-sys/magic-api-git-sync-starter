package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.core.model.BaseDefinition;
import org.ssssssss.magicapi.core.model.DataType;
import org.ssssssss.magicapi.core.model.Group;
import org.ssssssss.magicapi.core.model.Header;
import org.ssssssss.magicapi.core.model.MagicEntity;
import org.ssssssss.magicapi.core.model.Parameter;
import org.ssssssss.magicapi.core.model.Path;
import org.ssssssss.magicapi.core.model.TreeNode;
import org.ssssssss.magicapi.core.service.MagicResourceService;
import org.ssssssss.magicapi.utils.JsonUtils;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown 接口文档导出服务
 * <p>
 * 遍历 magic-api 资源树提取接口元数据（路径、方法、分组、脚本、注解），
 * 解析脚本注释注解（@summary / @param / @header / @response）补充文档字段，
 * 注解缺失时从脚本与定义树推断（如 body.xxx 入参、return 对象字段）；
 * 导出前对每个接口做轻量校验（复用 {@link ScriptValidator}），不通过的接口在树中标记；
 * 示例中的敏感字段（密码/令牌等）自动脱敏。
 */
public class DocExportService {

    private static final Logger log = LoggerFactory.getLogger(DocExportService.class);

    private static final Pattern ANNOTATION_PATTERN = Pattern.compile("@([A-Za-z][\\w-]*)\\s*(.*)");

    private static final Pattern RETURN_OBJECT_PATTERN = Pattern.compile("(?s)\\breturn\\s*\\{([^{}]*)\\}");

    private static final Pattern OBJECT_KEY_PATTERN = Pattern.compile("([A-Za-z_][\\w]*)\\s*:");

    private static final Pattern SENSITIVE_KEY_PATTERN = Pattern.compile(
            "(?i)^(?:.*(?:password|passwd|pwd|token|secret|credential).*|private[_-]?key|access[_-]?key)$");

    private static final Set<String> REQUIRED_TOKENS = new HashSet<>(Arrays.asList(
            "是", "否", "必填", "非必填", "true", "false", "yes", "no", "required", "optional", "y", "n"));

    private static final Set<String> KNOWN_TYPES = new HashSet<>(Arrays.asList(
            "string", "integer", "int", "long", "double", "float", "boolean", "bool", "object", "array",
            "list", "date", "datetime", "number", "bigdecimal", "multipartfile", "multipartfiles", "byte", "short"));

    /** 从脚本 body.xxx 推断入参 */
    private static final Pattern BODY_FIELD_PATTERN = Pattern.compile("\\bbody\\.([A-Za-z_][\\w]*)");

    private static final long VALIDATE_CACHE_TTL_MS = 5 * 60 * 1000L;

    private static final int VALIDATE_CACHE_MAX_SIZE = 2048;

    private static final int VALIDATE_THREADS = Math.max(2,
            Math.min(4, Runtime.getRuntime().availableProcessors()));

    /** 接口校验线程池（守护线程）：接口较多时并发校验，避免首次打开导出面板串行卡顿 */
    private static final ExecutorService VALIDATE_EXECUTOR = Executors.newFixedThreadPool(VALIDATE_THREADS,
            new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger();

                @Override
                public Thread newThread(Runnable r) {
                    Thread thread = new Thread(r, "magic-doc-validate-" + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }
            });

    private final MagicResourceService magicResourceService;

    private final ScriptValidator scriptValidator;

    /** 接口轻量校验结果缓存：key 含脚本内容哈希，脚本变更后自动失效 */
    private final ConcurrentHashMap<String, CachedValidation> validationCache = new ConcurrentHashMap<>();

    public DocExportService(MagicResourceService magicResourceService, ScriptValidator scriptValidator) {
        this.magicResourceService = magicResourceService;
        this.scriptValidator = scriptValidator;
    }

    /**
     * 构建可选接口树（分组树 + 接口列表 + 轻量校验标记）
     */
    public Map<String, Object> buildTree() {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> groups = new ArrayList<>();
        List<Map<String, Object>> rootApis = new ArrayList<>();
        result.put("groups", groups);
        result.put("rootApis", rootApis);
        try {
            Map<String, TreeNode<Group>> tree = magicResourceService.tree();
            TreeNode<Group> root = tree == null ? null : tree.get("api");
            if (root == null) {
                return result;
            }
            prefetchValidations(root);
            if (root.getNode() != null && root.getNode().getId() != null) {
                String rootGroupPath = safeGroupPath(root.getNode().getId());
                rootApis.addAll(buildApiEntries(root.getNode().getId(), rootGroupPath));
            }
            if (root.getChildren() != null) {
                for (TreeNode<Group> child : root.getChildren()) {
                    if (child != null && child.getNode() != null) {
                        groups.add(buildGroupEntry(child));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("MagicAPI Git 构建导出接口树失败: {}", e.getMessage());
        }
        return result;
    }

    private Map<String, Object> buildGroupEntry(TreeNode<Group> node) {
        Group group = node.getNode();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", group.getId());
        entry.put("name", group.getName());
        String groupPath = safeGroupPath(group.getId());
        entry.put("path", groupPath);
        entry.put("apis", buildApiEntries(group.getId(), groupPath));
        List<Map<String, Object>> children = new ArrayList<>();
        if (node.getChildren() != null) {
            for (TreeNode<Group> child : node.getChildren()) {
                if (child != null && child.getNode() != null) {
                    children.add(buildGroupEntry(child));
                }
            }
        }
        entry.put("children", children);
        return entry;
    }

    private List<Map<String, Object>> buildApiEntries(String groupId, String groupPath) {
        List<Map<String, Object>> list = new ArrayList<>();
        List<ApiInfo> apis = safeFiles(groupId);
        for (ApiInfo api : apis) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", api.getId());
            entry.put("name", api.getName());
            entry.put("path", api.getPath());
            entry.put("method", api.getMethod());
            entry.put("url", buildUrl(groupPath, api));
            ValidationResult validation = validationResult(api);
            entry.put("valid", validation.valid);
            entry.put("message", validation.valid ? "" : validation.message);
            list.add(entry);
        }
        return list;
    }

    /**
     * 预取并缓存全部接口的轻量校验结果（未命中缓存的接口并发校验）
     * <p>
     * 接口校验包含脚本编译与数据库表/字段元数据查询，接口较多时串行首次执行耗时明显；
     * 通过结果缓存 + 并发预取降低首次及后续打开导出面板的等待时间
     */
    private void prefetchValidations(TreeNode<Group> root) {
        List<ApiInfo> apis = new ArrayList<>();
        collectAllApis(root, apis);
        if (apis.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<ApiInfo> missing = new ArrayList<>();
        for (ApiInfo api : apis) {
            if (!isValidationCached(validationCacheKey(api), now)) {
                missing.add(api);
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        if (missing.size() == 1) {
            ApiInfo api = missing.get(0);
            computeValidation(api, validationCacheKey(api));
            return;
        }
        List<Future<?>> futures = new ArrayList<>();
        for (final ApiInfo api : missing) {
            final String key = validationCacheKey(api);
            futures.add(VALIDATE_EXECUTOR.submit(new Runnable() {
                @Override
                public void run() {
                    computeValidation(api, key);
                }
            }));
        }
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
                // computeValidation 内部已兜底异常并写入缓存
            }
        }
    }

    private void collectAllApis(TreeNode<Group> node, List<ApiInfo> out) {
        if (node == null) {
            return;
        }
        Group group = node.getNode();
        if (group != null && group.getId() != null) {
            out.addAll(safeFiles(group.getId()));
        }
        if (node.getChildren() != null) {
            for (TreeNode<Group> child : node.getChildren()) {
                collectAllApis(child, out);
            }
        }
    }

    private ValidationResult validationResult(ApiInfo api) {
        String key = validationCacheKey(api);
        long now = System.currentTimeMillis();
        CachedValidation cached = validationCache.get(key);
        if (cached != null && cached.expireAt > now) {
            return cached.result;
        }
        return computeValidation(api, key);
    }

    private ValidationResult computeValidation(ApiInfo api, String key) {
        ValidationResult result;
        try {
            List<ScriptValidator.Issue> issues = scriptValidator.validateApi(api, null);
            boolean valid = !ScriptValidator.hasErrors(issues);
            result = new ValidationResult(valid, valid ? "" : firstErrorMessage(issues));
        } catch (Exception e) {
            String message = e.getMessage();
            if (message == null || message.trim().isEmpty()) {
                message = e.getClass().getSimpleName();
            }
            result = new ValidationResult(false, "校验异常: " + message);
        }
        putValidationCache(key, result);
        return result;
    }

    private boolean isValidationCached(String key, long now) {
        CachedValidation cached = validationCache.get(key);
        return cached != null && cached.expireAt > now;
    }

    private String validationCacheKey(ApiInfo api) {
        String id = api.getId() == null ? "" : api.getId();
        String script = api.getScript() == null ? "" : api.getScript();
        String path = api.getPath() == null ? "" : api.getPath();
        String method = api.getMethod() == null ? "" : api.getMethod();
        return id + "|" + script.length() + "|" + script.hashCode() + "|" + path + "|" + method;
    }

    private void putValidationCache(String key, ValidationResult result) {
        if (validationCache.size() > VALIDATE_CACHE_MAX_SIZE) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, CachedValidation> entry : validationCache.entrySet()) {
                if (entry.getValue().expireAt <= now) {
                    validationCache.remove(entry.getKey(), entry.getValue());
                }
            }
            if (validationCache.size() > VALIDATE_CACHE_MAX_SIZE) {
                validationCache.clear();
            }
        }
        validationCache.put(key, new CachedValidation(result, System.currentTimeMillis() + VALIDATE_CACHE_TTL_MS));
    }

    /**
     * 按条件筛选并导出 Markdown 文档
     *
     * @param ids      手动勾选的接口 id 列表（可为空）
     * @param prefix   接口路径/URL 前缀（可为空）
     * @param groupIds 分组 id 列表（含其子分组，可为空）
     * @return 文件名与 Markdown 内容
     */
    public Map<String, Object> export(List<String> ids, String prefix, List<String> groupIds) {
        Set<String> idSet = new HashSet<>();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.trim().isEmpty()) {
                    idSet.add(id.trim());
                }
            }
        }
        String normalizedPrefix = prefix == null ? "" : prefix.trim();
        Set<String> groupPaths = new HashSet<>();
        Set<String> groupIdSet = new HashSet<>();
        if (groupIds != null) {
            for (String gid : groupIds) {
                if (gid == null || gid.trim().isEmpty()) {
                    continue;
                }
                groupIdSet.add(gid.trim());
                String path = safeGroupPath(gid.trim());
                if (!path.isEmpty()) {
                    groupPaths.add(path);
                }
            }
        }
        boolean noFilter = idSet.isEmpty() && normalizedPrefix.isEmpty() && groupIdSet.isEmpty();

        List<DocItem> selected = new ArrayList<>();
        for (DocItem item : collectAll()) {
            if (noFilter || matches(item, idSet, normalizedPrefix, groupIdSet, groupPaths)) {
                selected.add(item);
            }
        }
        String content = buildMarkdown(selected);
        String filename = "magic-api-docs-" + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date()) + ".md";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("filename", filename);
        result.put("content", content);
        result.put("count", selected.size());
        return result;
    }

    private boolean matches(DocItem item, Set<String> idSet, String prefix,
                            Set<String> groupIdSet, Set<String> groupPaths) {
        ApiInfo api = item.api;
        if (idSet.contains(api.getId())) {
            return true;
        }
        if (groupIdSet.contains(item.groupId)) {
            return true;
        }
        if (!groupPaths.isEmpty()) {
            for (String groupPath : groupPaths) {
                if (item.groupPath.equals(groupPath) || item.groupPath.startsWith(groupPath + "/")) {
                    return true;
                }
            }
        }
        if (!prefix.isEmpty()) {
            String url = buildUrl(item.groupPath, api);
            String path = api.getPath() == null ? "" : api.getPath();
            if (url.startsWith(prefix) || path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private List<DocItem> collectAll() {
        List<DocItem> items = new ArrayList<>();
        try {
            Map<String, TreeNode<Group>> tree = magicResourceService.tree();
            TreeNode<Group> root = tree == null ? null : tree.get("api");
            if (root == null) {
                return items;
            }
            if (root.getNode() != null) {
                collectGroupItems(root.getNode(), items);
            }
            if (root.getChildren() != null) {
                for (TreeNode<Group> child : root.getChildren()) {
                    collectNodeItems(child, items);
                }
            }
        } catch (Exception e) {
            log.warn("MagicAPI Git 收集接口失败: {}", e.getMessage());
        }
        return items;
    }

    private void collectNodeItems(TreeNode<Group> node, List<DocItem> items) {
        if (node == null || node.getNode() == null) {
            return;
        }
        collectGroupItems(node.getNode(), items);
        if (node.getChildren() != null) {
            for (TreeNode<Group> child : node.getChildren()) {
                collectNodeItems(child, items);
            }
        }
    }

    private void collectGroupItems(Group group, List<DocItem> items) {
        if (group == null || group.getId() == null) {
            return;
        }
        String groupPath = safeGroupPath(group.getId());
        for (ApiInfo api : safeFiles(group.getId())) {
            items.add(new DocItem(group.getId(), groupPath, api));
        }
    }

    private List<ApiInfo> safeFiles(String groupId) {
        List<ApiInfo> list = new ArrayList<>();
        if (groupId == null) {
            return list;
        }
        try {
            // 按分组 id 从资源缓存读取接口列表（与编辑器资源树一致）；
            // 注意不能用 files(groupId)：其参数语义是存储类型（api/function/...），传分组 id 会失败返回空
            List<MagicEntity> files = magicResourceService.listFiles(groupId);
            if (files != null) {
                for (MagicEntity entity : files) {
                    if (entity instanceof ApiInfo) {
                        list.add((ApiInfo) entity);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("读取分组 {} 接口失败: {}", groupId, e.getMessage());
        }
        return list;
    }

    private String safeGroupPath(String groupId) {
        if (groupId == null) {
            return "";
        }
        try {
            String path = magicResourceService.getGroupPath(groupId);
            if (path == null) {
                return "";
            }
            String trimmed = path.trim();
            while (trimmed.startsWith("/")) {
                trimmed = trimmed.substring(1);
            }
            while (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            return trimmed;
        } catch (Exception e) {
            return "";
        }
    }

    private String buildUrl(String groupPath, ApiInfo api) {
        String apiPath = api.getPath() == null ? "" : api.getPath().trim();
        if (!apiPath.startsWith("/")) {
            apiPath = "/" + apiPath;
        }
        String url = groupPath == null || groupPath.isEmpty() ? apiPath : "/" + groupPath + apiPath;
        return url.replaceAll("/{2,}", "/");
    }

    private String firstErrorMessage(List<ScriptValidator.Issue> issues) {
        if (issues == null) {
            return "";
        }
        for (ScriptValidator.Issue issue : issues) {
            if (issue.errorLevel()) {
                return issue.getMessage();
            }
        }
        return "";
    }

    // ==================== Markdown 生成 ====================

    private String buildMarkdown(List<DocItem> items) {
        StringBuilder sb = new StringBuilder();
        sb.append("# MagicAPI 接口文档\n\n");
        sb.append("> 生成时间：").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()))
                .append(" ｜ 接口数量：").append(items.size()).append("\n\n");
        if (items.isEmpty()) {
            sb.append("（未选择任何接口）\n");
            return sb.toString();
        }
        sb.append("## 目录\n\n");
        for (DocItem item : items) {
            String summary = resolveSummary(item.api, parseAnnotations(item.api.getScript()));
            sb.append("- [").append(summary).append("](#").append(anchorOf(summary)).append(")\n");
        }
        sb.append("\n");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append("\n");
            }
            sb.append("---\n\n");
            appendApiDoc(sb, items.get(i));
        }
        return sb.toString();
    }

    /** 生成 GitHub 风格标题锚点（保留中文/字母/数字，空白转连字符） */
    private String anchorOf(String heading) {
        String lower = heading == null ? "" : heading.trim().toLowerCase(Locale.ROOT);
        String cleaned = lower.replaceAll("[^\\p{L}\\p{N}\\p{M}_\\-\\s]", "");
        return cleaned.replaceAll("\\s+", "-");
    }

    private void appendApiDoc(StringBuilder sb, DocItem item) {
        ApiInfo api = item.api;
        String script = api.getScript();
        List<Annotation> annotations = parseAnnotations(script);

        String summary = resolveSummary(api, annotations);
        String displayName = api.getName() == null || api.getName().trim().isEmpty()
                ? summary : api.getName().trim();
        String method = api.getMethod() == null ? "" : api.getMethod();
        String url = buildUrl(item.groupPath, api);

        List<DocField> headers = resolveHeaders(api, annotations);
        List<DocField> params = resolveParams(api, annotations, script);
        List<DocField> responseFields = resolveResponseFields(api, annotations, script);
        String requestExample = buildRequestExample(api, params);
        String responseExample = buildResponseExample(api, responseFields);

        sb.append("## ").append(summary).append("\n\n");
        sb.append("`").append(method).append("` `").append(url).append("`\n\n");

        // 没有任何请求/响应说明的接口使用精简表格，避免出现大量空章节
        boolean plain = headers.isEmpty() && params.isEmpty() && responseFields.isEmpty()
                && requestExample == null && responseExample == null;
        if (plain) {
            sb.append("| 项 | 值 |\n|---|---|\n");
            sb.append("| 接口名称 | ").append(cell(displayName)).append(" |\n");
            sb.append("| 请求头 | 无 |\n");
            sb.append("| 入参 | 无 |\n");
            sb.append("| 返回参数 | 无 |\n");
            return;
        }

        sb.append("**接口名称**：").append(displayName).append("\n\n");

        // 请求头
        sb.append("### 请求头\n\n");
        if (headers.isEmpty()) {
            sb.append("无\n");
        } else {
            appendTable(sb, new String[]{"名称", "类型", "必填", "注释"}, headers);
        }

        // 入参
        sb.append("\n### 入参\n\n");
        if (params.isEmpty()) {
            sb.append("无\n");
        } else {
            appendTable(sb, new String[]{"参数名", "类型", "必填", "注释", "示例"}, params);
        }
        if (requestExample != null) {
            sb.append("\n**入参示例**\n\n```json\n").append(requestExample).append("\n```\n");
        }

        // 返回参数
        sb.append("\n### 返回参数\n\n");
        if (responseFields.isEmpty()) {
            sb.append("无\n");
        } else {
            appendTable(sb, new String[]{"字段", "类型", "必填", "注释"}, responseFields);
        }
        if (responseExample != null) {
            sb.append("\n**返回示例**\n\n```json\n").append(responseExample).append("\n```\n");
        }
    }

    private void appendTable(StringBuilder sb, String[] headers, List<DocField> fields) {
        sb.append("| ").append(String.join(" | ", headers)).append(" |\n|");
        for (int i = 0; i < headers.length; i++) {
            sb.append("---|");
        }
        sb.append("\n");
        for (DocField field : fields) {
            sb.append("| ").append(cell(field.name)).append(" | ").append(cell(field.type))
                    .append(" | ").append(field.required ? "是" : "否")
                    .append(" | ").append(cell(field.description));
            if (headers.length > 4) {
                String example = isSensitiveName(field.name) ? "******" : cell(field.example);
                sb.append(" | ").append(example);
            }
            sb.append(" |\n");
        }
    }

    private String cell(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
    }

    private String resolveSummary(ApiInfo api, List<Annotation> annotations) {
        for (Annotation annotation : annotations) {
            if ("summary".equals(annotation.name) || "title".equals(annotation.name)
                    || "name".equals(annotation.name) || "description".equals(annotation.name)) {
                if (!annotation.value.isEmpty()) {
                    return annotation.value;
                }
            }
        }
        String description = api.getDescription();
        if (description != null) {
            description = description.trim();
            if (!description.isEmpty() && !description.startsWith("{") && !description.startsWith("[")) {
                return description;
            }
        }
        if (api.getName() != null && !api.getName().trim().isEmpty()) {
            return api.getName().trim();
        }
        return api.getPath() == null ? "未命名接口" : api.getPath();
    }

    private List<DocField> resolveHeaders(ApiInfo api, List<Annotation> annotations) {
        List<DocField> headers = new ArrayList<>();
        if (api.getHeaders() != null) {
            for (Header header : api.getHeaders()) {
                headers.add(fromDefinition(header));
            }
        }
        for (Annotation annotation : annotations) {
            if (!"header".equals(annotation.name)) {
                continue;
            }
            DocField parsed = parseFieldAnnotation(annotation.value, true);
            if (parsed == null) {
                continue;
            }
            DocField existing = findField(headers, parsed.name);
            if (existing == null) {
                headers.add(parsed);
            } else if (existing.description.isEmpty()) {
                existing.description = parsed.description;
            }
        }
        return headers;
    }

    private List<DocField> resolveParams(ApiInfo api, List<Annotation> annotations, String script) {
        List<DocField> params = new ArrayList<>();
        if (api.getPaths() != null) {
            for (Path path : api.getPaths()) {
                DocField field = fromDefinition(path);
                field.required = true;
                params.add(field);
            }
        }
        if (api.getParameters() != null) {
            for (Parameter parameter : api.getParameters()) {
                params.add(fromDefinition(parameter));
            }
        }
        for (Annotation annotation : annotations) {
            if (!"param".equals(annotation.name)) {
                continue;
            }
            DocField parsed = parseFieldAnnotation(annotation.value, false);
            if (parsed == null) {
                continue;
            }
            DocField existing = findField(params, parsed.name);
            if (existing == null) {
                params.add(parsed);
            } else {
                if (existing.description.isEmpty()) {
                    existing.description = parsed.description;
                }
                if (!parsed.required && existing.required) {
                    // 保留定义中的必填声明
                } else if (parsed.required) {
                    existing.required = true;
                }
                if (existing.example.isEmpty() && !parsed.example.isEmpty()) {
                    existing.example = parsed.example;
                }
            }
        }
        // 注解缺失时从脚本 body.xxx 推断入参
        Set<String> bodyFields = extractBodyFields(script);
        for (String field : bodyFields) {
            if (findField(params, field) == null) {
                params.add(new DocField(field, "String", false, "（从脚本 body." + field + " 推断）", ""));
            }
        }
        return params;
    }

    private Set<String> extractBodyFields(String script) {
        Set<String> fields = new HashSet<>();
        if (script == null) {
            return fields;
        }
        Matcher matcher = BODY_FIELD_PATTERN.matcher(script);
        while (matcher.find()) {
            fields.add(matcher.group(1));
        }
        return fields;
    }

    private List<DocField> resolveResponseFields(ApiInfo api, List<Annotation> annotations, String script) {
        List<DocField> fields = new ArrayList<>();
        BaseDefinition definition = api.getResponseBodyDefinition();
        if (definition != null) {
            flattenDefinition(definition, null, fields);
        }
        for (Annotation annotation : annotations) {
            if (!"response".equals(annotation.name)) {
                continue;
            }
            DocField parsed = parseFieldAnnotation(annotation.value, false);
            if (parsed == null) {
                continue;
            }
            DocField existing = findField(fields, parsed.name);
            if (existing == null) {
                fields.add(parsed);
            } else if (existing.description.isEmpty()) {
                existing.description = parsed.description;
            }
        }
        if (fields.isEmpty() && script != null) {
            // 注解与定义均缺失时，尝试从 return { ... } 字面量推断顶层字段
            Matcher matcher = RETURN_OBJECT_PATTERN.matcher(script);
            while (matcher.find()) {
                String body = matcher.group(1);
                Matcher keyMatcher = OBJECT_KEY_PATTERN.matcher(body);
                while (keyMatcher.find()) {
                    String key = keyMatcher.group(1);
                    if (findField(fields, key) == null) {
                        fields.add(new DocField(key, "Object", false, "（从脚本 return 推断）", ""));
                    }
                }
            }
        }
        return fields;
    }

    private void flattenDefinition(BaseDefinition def, String prefix, List<DocField> out) {
        if (def == null) {
            return;
        }
        String name = def.getName() == null ? "" : def.getName().trim();
        boolean rootContainer = prefix == null && (name.isEmpty() || "root".equalsIgnoreCase(name)
                || "response".equalsIgnoreCase(name) || "responseBody".equalsIgnoreCase(name)
                || "result".equalsIgnoreCase(name))
                && def.getChildren() != null && !def.getChildren().isEmpty();
        String path;
        if (rootContainer) {
            path = null;
        } else if (prefix == null || prefix.isEmpty()) {
            path = name;
        } else {
            path = name.isEmpty() ? prefix : prefix + "." + name;
        }
        boolean isArray = isArrayType(def);
        if (path != null && !path.isEmpty()) {
            out.add(new DocField(path, typeName(def), def.isRequired(), descriptionOf(def), exampleOf(def)));
        }
        if (def.getChildren() != null) {
            if (rootContainer) {
                for (BaseDefinition child : def.getChildren()) {
                    flattenDefinition(child, null, out);
                }
            } else {
                String childPrefix = isArray ? path + "[]" : path;
                for (BaseDefinition child : def.getChildren()) {
                    flattenDefinition(child, childPrefix, out);
                }
            }
        }
    }

    private DocField fromDefinition(BaseDefinition definition) {
        DocField field = new DocField();
        field.name = definition.getName() == null ? "" : definition.getName();
        field.type = typeName(definition);
        field.required = definition.isRequired();
        field.description = descriptionOf(definition);
        field.example = exampleOf(definition);
        return field;
    }

    private boolean isArrayType(BaseDefinition definition) {
        if (definition == null) {
            return false;
        }
        if (definition.getDataType() == DataType.Array) {
            return true;
        }
        String type = definition.getType();
        return type != null && ("array".equalsIgnoreCase(type) || "list".equalsIgnoreCase(type));
    }

    private String typeName(BaseDefinition definition) {
        if (definition == null) {
            return "String";
        }
        if (definition.getDataType() != null) {
            return definition.getDataType().name();
        }
        String type = definition.getType();
        if (type != null && !type.trim().isEmpty()) {
            return type.trim();
        }
        if (definition.getChildren() != null && !definition.getChildren().isEmpty()) {
            return "Object";
        }
        return "String";
    }

    private String descriptionOf(BaseDefinition definition) {
        if (definition == null) {
            return "";
        }
        String description = definition.getDescription();
        return description == null ? "" : description.trim();
    }

    private String exampleOf(BaseDefinition definition) {
        if (definition == null) {
            return "";
        }
        if (definition.getDefaultValue() != null && !definition.getDefaultValue().trim().isEmpty()) {
            return definition.getDefaultValue().trim();
        }
        Object value = definition.getValue();
        if (value != null && !(value instanceof Map) && !(value instanceof List)) {
            String text = String.valueOf(value).trim();
            if (!text.isEmpty() && !"null".equals(text)) {
                return text;
            }
        }
        return "";
    }

    private DocField findField(List<DocField> fields, String name) {
        for (DocField field : fields) {
            if (field.name.equals(name)) {
                return field;
            }
        }
        return null;
    }

    private DocField parseFieldAnnotation(String value, boolean header) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        List<String> tokens = new ArrayList<>(Arrays.asList(value.trim().split("\\s+")));
        if (tokens.isEmpty()) {
            return null;
        }
        DocField field = new DocField();
        field.name = tokens.get(0);
        field.type = header ? "String" : "String";
        field.required = false;
        int index = 1;
        if (index < tokens.size() && KNOWN_TYPES.contains(tokens.get(index).toLowerCase(Locale.ROOT))) {
            field.type = normalizeType(tokens.get(index));
            index++;
        }
        if (index < tokens.size() && REQUIRED_TOKENS.contains(tokens.get(index).toLowerCase(Locale.ROOT))) {
            String token = tokens.get(index).toLowerCase(Locale.ROOT);
            field.required = "是".equals(token) || "必填".equals(token) || "true".equals(token)
                    || "yes".equals(token) || "required".equals(token) || "y".equals(token);
            index++;
        }
        if (index < tokens.size()) {
            StringBuilder desc = new StringBuilder();
            for (int i = index; i < tokens.size(); i++) {
                if (desc.length() > 0) {
                    desc.append(" ");
                }
                desc.append(tokens.get(i));
            }
            field.description = desc.toString();
        }
        field.example = "";
        return field;
    }

    private String normalizeType(String token) {
        String lower = token.toLowerCase(Locale.ROOT);
        if ("int".equals(lower)) {
            return "Integer";
        }
        if ("bool".equals(lower)) {
            return "Boolean";
        }
        if ("list".equals(lower)) {
            return "Array";
        }
        if ("bigdecimal".equals(lower) || "number".equals(lower)) {
            return "Double";
        }
        if ("datetime".equals(lower)) {
            return "Date";
        }
        if ("multipartfile".equals(lower)) {
            return "MultipartFile";
        }
        if ("multipartfiles".equals(lower)) {
            return "MultipartFiles";
        }
        return Character.toUpperCase(token.charAt(0)) + token.substring(1).toLowerCase(Locale.ROOT);
    }

    // ==================== 示例生成与脱敏 ====================

    private String buildRequestExample(ApiInfo api, List<DocField> params) {
        String requestBody = api.getRequestBody();
        if (requestBody != null && !requestBody.trim().isEmpty()) {
            return formatAndMask(requestBody.trim());
        }
        if (params == null || params.isEmpty()) {
            return null;
        }
        Map<String, Object> example = new LinkedHashMap<>();
        for (DocField param : params) {
            if (param.name == null || param.name.isEmpty()) {
                continue;
            }
            example.put(param.name, isSensitiveName(param.name) ? "******" : exampleValue(param));
        }
        if (example.isEmpty()) {
            return null;
        }
        return JsonUtils.toJsonString(example);
    }

    private String buildResponseExample(ApiInfo api, List<DocField> responseFields) {
        String responseBody = api.getResponseBody();
        if (responseBody != null && !responseBody.trim().isEmpty()) {
            return formatAndMask(responseBody.trim());
        }
        BaseDefinition definition = api.getResponseBodyDefinition();
        if (definition != null && definition.getChildren() != null && !definition.getChildren().isEmpty()) {
            Object example = exampleFromDefinition(definition);
            if (example != null) {
                return JsonUtils.toJsonString(maskSensitive(example));
            }
        }
        if (responseFields != null && !responseFields.isEmpty()) {
            Map<String, Object> example = new LinkedHashMap<>();
            for (DocField field : responseFields) {
                if (field.name == null || field.name.contains(".") || field.name.contains("[")) {
                    continue;
                }
                example.put(field.name, isSensitiveName(field.name) ? "******" : sampleValue(field.type));
            }
            if (!example.isEmpty()) {
                return JsonUtils.toJsonString(example);
            }
        }
        return null;
    }

    private Object exampleFromDefinition(BaseDefinition definition) {
        if (definition == null) {
            return null;
        }
        if (definition.getChildren() != null && !definition.getChildren().isEmpty()) {
            if (isArrayType(definition)) {
                List<Object> array = new ArrayList<>();
                Map<String, Object> item = new LinkedHashMap<>();
                for (BaseDefinition child : definition.getChildren()) {
                    item.put(childName(child), maskedExampleFromDefinition(child));
                }
                array.add(item);
                return array;
            }
            Map<String, Object> map = new LinkedHashMap<>();
            for (BaseDefinition child : definition.getChildren()) {
                map.put(childName(child), maskedExampleFromDefinition(child));
            }
            return map;
        }
        return sampleValue(typeName(definition));
    }

    private Object maskedExampleFromDefinition(BaseDefinition definition) {
        if (definition == null) {
            return null;
        }
        if (definition.getChildren() != null && !definition.getChildren().isEmpty()) {
            return exampleFromDefinition(definition);
        }
        String name = definition.getName();
        String example = exampleOf(definition);
        String type = typeName(definition);
        if (isSensitiveName(name)) {
            return "******";
        }
        if (!example.isEmpty()) {
            return convertExampleValue(example, type);
        }
        return sampleValue(type);
    }

    private String childName(BaseDefinition definition) {
        if (definition == null || definition.getName() == null || definition.getName().trim().isEmpty()) {
            return "field";
        }
        return definition.getName().trim();
    }

    private Object exampleValue(DocField field) {
        if (field.example != null && !field.example.isEmpty()) {
            return convertExampleValue(field.example, field.type);
        }
        return sampleValue(field.type);
    }

    private Object convertExampleValue(String example, String type) {
        if (type == null) {
            return example;
        }
        if ("Integer".equalsIgnoreCase(type) || "Long".equalsIgnoreCase(type)
                || "Short".equalsIgnoreCase(type) || "Byte".equalsIgnoreCase(type)) {
            try {
                return Long.parseLong(example.trim());
            } catch (Exception ignored) {
                return example;
            }
        }
        if ("Double".equalsIgnoreCase(type) || "Float".equalsIgnoreCase(type)) {
            try {
                return Double.parseDouble(example.trim());
            } catch (Exception ignored) {
                return example;
            }
        }
        if ("Boolean".equalsIgnoreCase(type)) {
            String text = example.trim();
            if ("true".equalsIgnoreCase(text) || "1".equals(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text) || "0".equals(text)) {
                return false;
            }
        }
        if ("Object".equalsIgnoreCase(type)) {
            try {
                return JsonUtils.readValue(example, Object.class);
            } catch (Exception ignored) {
                return example;
            }
        }
        return example;
    }

    private Object sampleValue(String type) {
        if (type == null) {
            return "string";
        }
        if ("Integer".equalsIgnoreCase(type) || "Long".equalsIgnoreCase(type)
                || "Short".equalsIgnoreCase(type) || "Byte".equalsIgnoreCase(type)) {
            return 1;
        }
        if ("Double".equalsIgnoreCase(type) || "Float".equalsIgnoreCase(type) || "BigDecimal".equalsIgnoreCase(type)) {
            return 1.0;
        }
        if ("Boolean".equalsIgnoreCase(type)) {
            return true;
        }
        if ("Array".equalsIgnoreCase(type) || "List".equalsIgnoreCase(type)) {
            return new ArrayList<>();
        }
        if ("Object".equalsIgnoreCase(type)) {
            return new LinkedHashMap<>();
        }
        if ("Date".equalsIgnoreCase(type)) {
            return "2026-01-01 00:00:00";
        }
        return "string";
    }

    /** 格式化 JSON 示例并脱敏；非 JSON 内容原样返回 */
    private String formatAndMask(String content) {
        try {
            Object parsed = JsonUtils.readValue(content, Object.class);
            if (parsed != null) {
                return JsonUtils.toJsonString(maskSensitive(parsed));
            }
        } catch (Exception ignored) {
            // 非 JSON 示例，保持原文
        }
        return content;
    }

    @SuppressWarnings("unchecked")
    private Object maskSensitive(Object value) {
        if (value instanceof Map) {
            Map<Object, Object> map = (Map<Object, Object>) value;
            Map<String, Object> masked = new LinkedHashMap<>();
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                if (isSensitiveName(key)) {
                    masked.put(key, "******");
                } else {
                    masked.put(key, maskSensitive(entry.getValue()));
                }
            }
            return masked;
        }
        if (value instanceof List) {
            List<Object> list = (List<Object>) value;
            List<Object> masked = new ArrayList<>();
            for (Object item : list) {
                masked.add(maskSensitive(item));
            }
            return masked;
        }
        return value;
    }

    private boolean isSensitiveName(String name) {
        return name != null && SENSITIVE_KEY_PATTERN.matcher(name).matches();
    }

    // ==================== 注解解析 ====================

    private List<Annotation> parseAnnotations(String script) {
        List<Annotation> annotations = new ArrayList<>();
        if (script == null || script.isEmpty()) {
            return annotations;
        }
        String[] lines = script.split("\\r?\\n");
        boolean inBlock = false;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            String content = null;
            if (inBlock) {
                int end = line.indexOf("*/");
                if (end >= 0) {
                    content = line.substring(0, end);
                    inBlock = false;
                } else {
                    content = line;
                }
                content = content.replaceFirst("^\\*+", "").trim();
            } else if (line.startsWith("//")) {
                content = line.substring(2).trim();
            } else if (line.startsWith("/*")) {
                int end = line.indexOf("*/", 2);
                if (end >= 0) {
                    content = line.substring(2, end).replaceFirst("^\\*+", "").trim();
                } else {
                    content = line.substring(2).replaceFirst("^\\*+", "").trim();
                    inBlock = true;
                }
            }
            if (content == null || content.isEmpty()) {
                continue;
            }
            Matcher matcher = ANNOTATION_PATTERN.matcher(content);
            if (matcher.find()) {
                String name = matcher.group(1).toLowerCase(Locale.ROOT);
                String value = matcher.group(2) == null ? "" : matcher.group(2).trim();
                annotations.add(new Annotation(name, value));
            }
        }
        return annotations;
    }

    private static final class ValidationResult {
        private final boolean valid;
        private final String message;

        private ValidationResult(boolean valid, String message) {
            this.valid = valid;
            this.message = message;
        }
    }

    private static final class CachedValidation {
        private final ValidationResult result;
        private final long expireAt;

        private CachedValidation(ValidationResult result, long expireAt) {
            this.result = result;
            this.expireAt = expireAt;
        }
    }

    private static final class Annotation {
        private final String name;
        private final String value;

        private Annotation(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }

    private static final class DocField {
        private String name = "";
        private String type = "String";
        private boolean required;
        private String description = "";
        private String example = "";

        private DocField() {
        }

        private DocField(String name, String type, boolean required, String description, String example) {
            this.name = name;
            this.type = type;
            this.required = required;
            this.description = description;
            this.example = example;
        }
    }

    private static final class DocItem {
        private final String groupId;
        private final String groupPath;
        private final ApiInfo api;

        private DocItem(String groupId, String groupPath, ApiInfo api) {
            this.groupId = groupId;
            this.groupPath = groupPath;
            this.api = api;
        }
    }
}
