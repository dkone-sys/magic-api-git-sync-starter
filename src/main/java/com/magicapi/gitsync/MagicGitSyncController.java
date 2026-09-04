package com.magicapi.gitsync;

import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * MagicAPI Git 手动同步/提交接口
 * <p>
 * 供编辑器右上角的"拉取"与"提交"按钮调用：
 * <ul>
 *   <li>拉取：立即执行 git pull 并刷新内存接口</li>
 *   <li>提交：将本地变更按填写的提交说明提交并推送</li>
 * </ul>
 * 鉴权复用编辑器登录态：请求携带编辑器统一的 Magic-Token 请求头，
 * 与内置 /reload 走同一套校验，无需额外配置秘钥；未登录时按钮不会渲染，接口也拒绝访问。
 */
@RestController
public class MagicGitSyncController {

    /** 编辑器登录态 token 请求头（magic-api 编辑器所有请求统一携带） */
    private static final String TOKEN_HEADER = "Magic-Token";

    private final MagicGitSyncService magicGitSyncService;

    private final AuthorizationInterceptor authorizationInterceptor;

    public MagicGitSyncController(MagicGitSyncService magicGitSyncService,
                                  AuthorizationInterceptor authorizationInterceptor) {
        this.magicGitSyncService = magicGitSyncService;
        this.authorizationInterceptor = authorizationInterceptor;
    }

    /**
     * 路径位于 magic-api.web（/magic/web）之外，不会进入编辑器自身的请求映射，
     * 编辑器页面内以相对路径 ../git-sync 即可访问。
     */
    @PostMapping("/magic/git-sync")
    public Map<String, Object> gitSync(@RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            // 传入编辑器登录用户名，后端据此匹配该开发者的个人 Git 凭证（数据库表或 yml 列表）
            boolean updated = magicGitSyncService.sync(user.getUsername());
            result.put("code", 200);
            result.put("message", updated ? "已同步最新代码并重新加载接口" : "已是最新代码，无需更新");
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "同步失败：" + e.getMessage());
        }
        return result;
    }

    /**
     * 主动提交：将本地全部变更按提交说明提交并推送，
     * 提交人与推送凭证为当前登录编辑器用户对应的个人凭证
     */
    @PostMapping("/magic/git-commit")
    public Map<String, Object> gitCommit(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                         @RequestParam(value = "message", required = false) String message) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        if (message == null || message.trim().isEmpty()) {
            result.put("code", 400);
            result.put("message", "提交说明不能为空");
            return result;
        }
        try {
            String commitResult = magicGitSyncService.commit(user.getUsername(), message.trim());
            result.put("code", 200);
            result.put("message", commitResult);
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "提交失败：" + e.getMessage());
        }
        return result;
    }

    /** 按 Magic-Token 解析编辑器登录用户，无效或过期返回 null */
    private MagicUser currentUser(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            return authorizationInterceptor.getUserByToken(token);
        } catch (Exception ignored) {
            // token 无效或已过期，按未登录处理
            return null;
        }
    }

    private Map<String, Object> unauthorized(Map<String, Object> result) {
        result.put("code", 401);
        result.put("message", "未登录或登录已过期，请先登录编辑器");
        return result;
    }
}
