package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.filter.OncePerRequestFilter;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.core.model.MagicEntity;
import org.ssssssss.magicapi.core.model.PathMagicEntity;
import org.ssssssss.magicapi.core.service.MagicResourceService;
import org.ssssssss.magicapi.utils.JsonUtils;
import org.ssssssss.magicapi.utils.ROT13Utils;

import javax.servlet.FilterChain;
import javax.servlet.ReadListener;
import javax.servlet.ServletException;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 保存链路拦截过滤器（保存冲突检测 + 归属上下文）
 * <p>
 * 拦截 magic-api 编辑器的保存请求 POST .../resource/file/{folder}/save：
 * <ol>
 *   <li>缓存请求体并按 magic-api 的 ROT13+Base64 规则解出保存的接口实体</li>
 *   <li>解析当前编辑器登录用户与接口路径，写入 {@link GitSyncContext} 供自动提交构建归属信息</li>
 *   <li>若请求携带 Magic-Base-Version 且与存储中最新实体版本哈希不一致，
 *       拒绝保存并返回 code=409 冲突响应（含最新实体内容），不写入任何数据；
 *       请求头 Magic-Force-Save: true 时跳过检测（用户在冲突面板二次确认覆盖后由前端携带）</li>
 * </ol>
 * 未携带版本标识（如非编辑器直接调用接口）或未登录时不做冲突检测，直接放行，保持兼容。
 * 请求体缓存后以包装请求回放给后续链路，不影响 magic-api 自身的保存逻辑。
 */
public class GitSyncConflictFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(GitSyncConflictFilter.class);

    /** 编辑器登录态 token 请求头（magic-api 编辑器所有请求统一携带） */
    private static final String TOKEN_HEADER = "Magic-Token";

    /** 前端保存时携带的基线版本请求头 */
    public static final String BASE_VERSION_HEADER = "Magic-Base-Version";

    /** 冲突确认覆盖后前端二次请求携带的强制保存请求头 */
    public static final String FORCE_SAVE_HEADER = "Magic-Force-Save";

    /** 保存请求路径：/resource/file/{folder}/save（含 context-path 前缀） */
    private static final Pattern SAVE_URI_PATTERN = Pattern.compile(".*/resource/file/[^/]+/save$");

    private static final int MAX_BODY_SIZE = 50 * 1024 * 1024;

    private final MagicGitSyncProperties properties;

    private final ObjectProvider<MagicResourceService> magicResourceServiceProvider;

    private final AuthorizationInterceptor authorizationInterceptor;

    public GitSyncConflictFilter(MagicGitSyncProperties properties,
                                 ObjectProvider<MagicResourceService> magicResourceServiceProvider,
                                 AuthorizationInterceptor authorizationInterceptor) {
        this.properties = properties;
        this.magicResourceServiceProvider = magicResourceServiceProvider;
        this.authorizationInterceptor = authorizationInterceptor;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (!"POST".equalsIgnoreCase(request.getMethod()) || uri == null
                || !SAVE_URI_PATTERN.matcher(uri).matches()) {
            filterChain.doFilter(request, response);
            return;
        }
        byte[] body;
        try {
            body = readBody(request);
        } catch (Exception e) {
            log.warn("MagicAPI Git 读取保存请求体失败，跳过冲突检测: {}", e.getMessage());
            filterChain.doFilter(request, response);
            return;
        }
        HttpServletRequest wrapped = new CachedBodyHttpServletRequest(request, body);
        String editorUsername = resolveEditorUsername(request);
        ApiInfo entity;
        try {
            entity = parseEntity(body);
        } catch (Exception e) {
            // 无法解析（非标准保存请求）时按原样放行，由 magic-api 自身处理
            entity = null;
        }
        if (entity == null) {
            filterChain.doFilter(wrapped, response);
            return;
        }
        try {
            String interfacePath = buildInterfacePath(entity);
            boolean creating = entity.getId() == null || entity.getId().isEmpty();
            GitSyncContext.set(new GitSyncContext.Info(editorUsername, interfacePath, creating ? "新建接口" : "保存修改"));

            if (shouldCheckConflict(request, entity, editorUsername)) {
                String baseVersion = request.getHeader(BASE_VERSION_HEADER);
                MagicResourceService service = magicResourceServiceProvider.getIfAvailable();
                MagicEntity latest = service == null ? null : service.file(entity.getId());
                if (latest != null) {
                    String latestVersion = GitSyncVersionUtils.versionOf(latest);
                    if (!latestVersion.equals(baseVersion)) {
                        // 基线不一致时再比较本次保存内容与最新版本：完全一致（如仅换行符/旧版基线算法差异）
                        // 说明保存不会覆盖任何实际改动，直接放行，不弹冲突面板
                        String localVersion = GitSyncVersionUtils.versionOf(entity);
                        if (latestVersion.equals(localVersion)) {
                            log.info("MagicAPI Git 保存跳过冲突（内容与最新一致）, 接口: {}, 操作者: {}, 携带版本: {}",
                                    interfacePath, editorUsername, baseVersion);
                        } else {
                            log.warn("MagicAPI Git 保存冲突被拒绝, 接口: {}, 操作者: {}, 携带版本: {}, 本地版本: {}, 最新版本: {}",
                                    interfacePath, editorUsername, baseVersion, localVersion, latestVersion);
                            writeConflict(response, entity, interfacePath, baseVersion, latestVersion, latest);
                            return;
                        }
                    }
                }
            }
            filterChain.doFilter(wrapped, response);
        } finally {
            GitSyncContext.clear();
        }
    }

    private boolean shouldCheckConflict(HttpServletRequest request, ApiInfo entity, String editorUsername) {
        if (!properties.getConflictCheck().isEnabled()) {
            return false;
        }
        String mode = properties.getConflictCheck().getMode();
        if (mode != null && !mode.trim().isEmpty() && !"reject-with-diff".equalsIgnoreCase(mode.trim())) {
            log.warn("MagicAPI Git 冲突处理模式 {} 不受支持，按 reject-with-diff 处理", mode);
        }
        if ("true".equalsIgnoreCase(request.getHeader(FORCE_SAVE_HEADER))) {
            return false;
        }
        if (entity.getId() == null || entity.getId().isEmpty()) {
            // 新建接口不存在版本冲突
            return false;
        }
        String baseVersion = request.getHeader(BASE_VERSION_HEADER);
        if (baseVersion == null || baseVersion.trim().isEmpty()) {
            // 未携带版本标识（非编辑器请求或旧前端），不做冲突检测，保持兼容
            return false;
        }
        // 需要登录的部署下，未登录请求交给 magic-api 自身鉴权，避免向未认证请求泄露接口内容
        if (editorUsername == null && authorizationInterceptor.requireLogin()) {
            return false;
        }
        return true;
    }

    /** 解析当前编辑器登录用户名，解析不到返回 null */
    private String resolveEditorUsername(HttpServletRequest request) {
        try {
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
     * 解出保存请求中的接口实体：请求体为 JSON 字符串包裹的 ROT13(Base64(UTF-8 JSON))，
     * 与 magic-api MagicResourceController.saveFile 的 ROT13Utils.decrypt 规则一致。
     */
    private ApiInfo parseEntity(byte[] body) {
        String json = decodeBodyJson(body);
        if (json == null) {
            return null;
        }
        ApiInfo entity = JsonUtils.readValue(json, ApiInfo.class);
        if (entity != null) {
            // ApiInfo 构造器默认 method=GET：请求 JSON 未携带 method（如函数等非接口实体）时还原为 null，
            // 避免接口路径、冲突信息、版本哈希被错误地带上 GET
            try {
                Map<?, ?> raw = JsonUtils.readValue(json, Map.class);
                if (raw != null && !raw.containsKey("method")) {
                    entity.setMethod(null);
                }
            } catch (Exception e) {
                // 原始字段解析失败时保留 ApiInfo 默认值
            }
        }
        return entity;
    }

    /** 解码保存请求体：JSON 字符串包裹的 ROT13(Base64(UTF-8 JSON)) → 原始 JSON */
    private String decodeBodyJson(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            return null;
        }
        if (raw.charAt(0) == '"') {
            raw = raw.substring(1);
            if (raw.endsWith("\"")) {
                raw = raw.substring(0, raw.length() - 1);
            }
        }
        String base64 = ROT13Utils.rot13(raw).trim();
        byte[] decoded = Base64.getDecoder().decode(base64);
        return new String(decoded, StandardCharsets.UTF_8);
    }

    private String buildInterfacePath(ApiInfo entity) {
        String path = entity.getPath();
        if (path == null || path.trim().isEmpty()) {
            path = entity.getName();
        }
        String p = path == null ? "" : path.trim();
        String m = entity.getMethod() == null ? "" : entity.getMethod().trim();
        return m.isEmpty() ? p : m + " " + p;
    }

    private void writeConflict(HttpServletResponse response, ApiInfo local, String interfacePath,
                               String baseVersion, String latestVersion, MagicEntity latest) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", local.getId());
        data.put("name", latest.getName());
        data.put("method", latest instanceof ApiInfo ? ((ApiInfo) latest).getMethod() : local.getMethod());
        data.put("interfacePath", interfacePath);
        data.put("baseVersion", baseVersion);
        data.put("latestVersion", latestVersion);
        data.put("latestUpdateBy", latest.getUpdateBy());
        data.put("latestUpdateTime", latest.getUpdateTime());
        Map<String, Object> remote = new LinkedHashMap<>();
        remote.put("id", latest.getId());
        remote.put("name", latest.getName());
        remote.put("groupId", latest.getGroupId());
        remote.put("script", latest.getScript());
        remote.put("updateBy", latest.getUpdateBy());
        remote.put("updateTime", latest.getUpdateTime());
        if (latest instanceof PathMagicEntity) {
            remote.put("path", ((PathMagicEntity) latest).getPath());
        }
        if (latest instanceof ApiInfo) {
            remote.put("method", ((ApiInfo) latest).getMethod());
        }
        data.put("remote", remote);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("code", 409);
        result.put("message", "保存冲突：该接口已被他人修改，请根据差异对比处理后重试");
        result.put("data", data);
        writeJson(response, result);
    }

    private void writeJson(HttpServletResponse response, Object obj) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JsonUtils.toJsonStringWithoutPretty(obj));
    }

    private byte[] readBody(HttpServletRequest request) throws IOException {
        InputStream in = request.getInputStream();
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int len;
        int total = 0;
        while ((len = in.read(buffer)) != -1) {
            total += len;
            if (total > MAX_BODY_SIZE) {
                throw new IOException("请求体过大");
            }
            out.write(buffer, 0, len);
        }
        return out.toByteArray();
    }

    /** 缓存请求体的包装请求，支持重复读取请求体 */
    private static class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyHttpServletRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            final ByteArrayInputStream bais = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return bais.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return bais.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    // 同步读取场景不需要
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
