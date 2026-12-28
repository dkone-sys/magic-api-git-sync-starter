package com.magicapi.gitsync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;
import org.ssssssss.magicapi.core.model.ApiInfo;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MagicAPI Git 同步/提交/文档导出/校验接口
 * <p>
 * 供编辑器右上角按钮与 pre-push 钩子调用：
 * <ul>
 *   <li>POST /magic/git-sync：拉取并重载（force=true 强制加载跳过校验）</li>
 *   <li>GET /magic/git-sync/status：远程变更检测（拉取按钮变蓝提示）</li>
 *   <li>POST /magic/git-commit：提交本地全部变更并推送（兼容旧版全量提交）</li>
 *   <li>GET /magic/git-sync/local-changes：读取本地工作区未提交的变更文件列表（供提交弹窗勾选部分提交）</li>
 *   <li>GET /magic/git-sync/local-diff：读取本地某变更文件相对 HEAD 的内容（提交弹窗点击文件查看修改内容）</li>
 *   <li>POST /magic/git-sync/commit-selected：只提交并推送勾选的文件，未勾选修改保留在工作区</li>
 *   <li>POST /magic/git-sync/resolve-merge：提交冲突面板的合并结果，重新合并、生成合并提交并推送</li>
 *   <li>GET /magic/git-sync/history：代码修改历史（按接口文件 / 全部提交 / 关键词，提交级）</li>
 *   <li>GET /magic/git-sync/history/commit：提交详情与文件版本内容（差异预览）</li>
 *   <li>POST /magic/git-sync/rollback：代码回退到指定提交（单文件或全量，生成新提交，不改写历史）</li>
 *   <li>POST /magic/git-sync/credential/refresh：刷新数据库凭证缓存</li>
 *   <li>GET /magic/git-sync/doc/tree：导出文档可选接口树（仅接口与分组，不做脚本校验）</li>
 *   <li>POST /magic/git-sync/doc/export：按勾选/前缀/分组导出 Markdown 文档</li>
 *   <li>POST /magic/git-sync/validate：pre-push 钩子校验（语法/表字段/入参校验/返回结构/SQL 拼接）</li>
 * </ul>
 * 编辑器按钮类接口复用编辑器登录态：请求携带 Magic-Token 请求头，未登录拒绝；
 * pre-push 校验接口使用 magic-api.git-sync.pre-push.token（X-Git-Sync-Token 请求头）或登录态鉴权。
 */
@RestController
public class MagicGitSyncController {

    private static final Logger log = LoggerFactory.getLogger(MagicGitSyncController.class);

    /** 编辑器登录态 token 请求头（magic-api 编辑器所有请求统一携带） */
    private static final String TOKEN_HEADER = "Magic-Token";

    /** pre-push 钩子校验共享令牌请求头 */
    private static final String PREPUSH_TOKEN_HEADER = "X-Git-Sync-Token";

    private final MagicGitSyncService magicGitSyncService;

    private final CredentialService credentialService;

    private final DocExportService docExportService;

    private final ScriptValidator scriptValidator;

    private final GitHistoryService gitHistoryService;

    private final MagicGitSyncProperties syncProperties;

    private final AuthorizationInterceptor authorizationInterceptor;

    public MagicGitSyncController(MagicGitSyncService magicGitSyncService,
                                  CredentialService credentialService,
                                  DocExportService docExportService,
                                  ScriptValidator scriptValidator,
                                  GitHistoryService gitHistoryService,
                                  MagicGitSyncProperties syncProperties,
                                  AuthorizationInterceptor authorizationInterceptor) {
        this.magicGitSyncService = magicGitSyncService;
        this.credentialService = credentialService;
        this.docExportService = docExportService;
        this.scriptValidator = scriptValidator;
        this.gitHistoryService = gitHistoryService;
        this.syncProperties = syncProperties;
        this.authorizationInterceptor = authorizationInterceptor;
    }

    /**
     * 拉取远程代码并重新加载接口。
     * 路径位于 magic-api.web（/magic/web）之外，编辑器页面内以相对路径 ../git-sync 即可访问。
     */
    @PostMapping("/magic/git-sync")
    public Map<String, Object> gitSync(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                       @RequestParam(value = "force", required = false, defaultValue = "false") boolean force) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            MagicGitSyncService.SyncResult syncResult = magicGitSyncService.sync(user.getUsername(), force);
            switch (syncResult.getStatus()) {
                case UPDATED:
                    result.put("code", 200);
                    result.put("message", "已同步最新代码并重新加载接口");
                    break;
                case NOT_CHANGED:
                    result.put("code", 200);
                    result.put("message", "已是最新代码，无需更新");
                    break;
                case PUSHED:
                    result.put("code", 200);
                    result.put("message", "已推送此前未成功推送的本地提交");
                    break;
                case VALIDATION_FAILED:
                    result.put("code", 422);
                    result.put("message", "拉取的脚本存在校验问题，未加载。请修复后重试或联系提交者。");
                    break;
                case LOCKED:
                    result.put("code", 429);
                    result.put("message", "正在同步中，请稍候重试");
                    break;
                case DIRTY_LOCAL:
                    result.put("code", 409);
                    result.put("message", "本地存在未提交的编辑器修改且远程有新提交，请先点击“提交”按钮提交本地修改（若与远端更新冲突会自动打开冲突处理面板）");
                    break;
                case CONFLICT:
                    result.put("code", 409);
                    result.put("message", syncResult.getConflict() != null && syncResult.getConflict().getMessage() != null
                            ? syncResult.getConflict().getMessage()
                            : "本地提交与远端更新存在冲突，请在冲突处理面板中解决");
                    break;
                default:
                    result.put("code", 500);
                    result.put("message", "未知同步状态");
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", syncResult.getStatus().name());
            data.put("issues", syncResult.getIssues());
            MagicGitSyncProperties.PreloadCheck preloadCheck = syncProperties.getPreloadCheck();
            data.put("forceLoadEnabled", preloadCheck == null || preloadCheck.isForceLoadEnabled());
            if (syncResult.getConflict() != null) {
                data.put("conflict", syncResult.getConflict());
            }
            result.put("data", data);
            log.info("MagicAPI Git 手动拉取, 操作者: {}, 结果: {}, force: {}",
                    user.getUsername(), syncResult.getStatus(), force);
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "同步失败：" + e.getMessage());
            log.warn("MagicAPI Git 手动拉取失败, 操作者: {}, 原因: {}", user.getUsername(), e.getMessage());
        }
        return result;
    }

    /**
     * 远程变更检测：编辑器“拉取”按钮轮询此接口，远端有新提交时变蓝（IDEA 风格）
     */
    @GetMapping("/magic/git-sync/status")
    public Map<String, Object> gitStatus(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                         @RequestParam(value = "refresh", required = false, defaultValue = "false") boolean refresh) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            if (refresh) {
                magicGitSyncService.invalidateRemoteStatusCache();
            }
            MagicGitSyncProperties.StatusCheck cfg = syncProperties.getStatusCheck();
            boolean enabled = cfg == null || cfg.isEnabled();
            GitRepoHelper.RemoteStatus status = enabled
                    ? magicGitSyncService.remoteStatus(user.getUsername())
                    : new GitRepoHelper.RemoteStatus();
            long intervalMillis = cfg == null || cfg.getInterval() == null
                    ? 20000L : cfg.getInterval().toMillis();
            // 限制轮询间隔在 5s~300s，避免误配置导致过于频繁或长期不更新
            long pollInterval = Math.max(5000L, Math.min(intervalMillis, 300000L));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("enabled", enabled);
            data.put("pollInterval", pollInterval);
            data.put("hasRemoteChanges", status.isHasRemoteChanges());
            data.put("behind", status.getBehind());
            data.put("ahead", status.getAhead());
            data.put("changedFiles", status.getChangedFiles());
            data.put("localChanges", status.isLocalChanges());
            if (status.getError() != null && !status.getError().isEmpty()) {
                data.put("error", status.getError());
            }
            result.put("code", 200);
            result.put("data", data);
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "检测远程变更失败：" + e.getMessage());
            log.warn("MagicAPI Git 检测远程变更异常, 操作者: {}, 原因: {}", user.getUsername(), e.getMessage());
        }
        return result;
    }

    /**
     * 主动提交（全量）：将本地全部变更按提交说明提交并推送，
     * 提交人与推送凭证为当前登录编辑器用户对应的个人凭证（未命中/不可用时回退默认用户 admin 的数据库凭证）。
     * 旧接口保持兼容；编辑器提交弹窗默认调用选择性提交接口。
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
        } catch (GitMergeConflictException e) {
            putConflictResult(result, e, user.getUsername());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "提交失败：" + e.getMessage());
        }
        return result;
    }

    /**
     * 读取本地工作区未提交的变更文件列表（提交弹窗展示本地修改的接口，供勾选部分提交）。
     * 返回 data.files：每项含 path、changeType、changeLabel、script、entityType（api/function/task/group/other）、
     * entityTypeLabel（接口/函数/任务/分组/其他）、entityId、name、apiPath、method、updateBy（updateBy 为空时回退 createBy）；
     * data.username 为当前登录账号（提交弹窗据此默认勾选当前账号的文件）。
     */
    @GetMapping("/magic/git-sync/local-changes")
    public Map<String, Object> localChanges(@RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            List<GitRepoHelper.LocalChange> changes = magicGitSyncService.localChanges();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("files", changes);
            data.put("total", changes.size());
            data.put("username", user.getUsername());
            result.put("code", 200);
            result.put("data", data);
        } catch (IllegalStateException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "读取本地修改失败：" + e.getMessage());
            log.warn("MagicAPI Git 读取本地修改失败, 操作者: {}, 原因: {}", user.getUsername(), e.getMessage());
        }
        return result;
    }

    /**
     * 读取本地某变更文件相对 HEAD 的内容（提交弹窗点击文件查看修改内容）。
     * 返回 data：path、changeType、changeLabel、oldContent（HEAD 版本）、newContent（工作区版本）、tooLarge。
     */
    @GetMapping("/magic/git-sync/local-diff")
    public Map<String, Object> localDiff(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                         @RequestParam(value = "path", required = false) String path) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        if (path == null || path.trim().isEmpty()) {
            result.put("code", 400);
            result.put("message", "文件路径不能为空");
            return result;
        }
        try {
            result.put("code", 200);
            result.put("data", magicGitSyncService.localDiff(path));
        } catch (IllegalArgumentException | IllegalStateException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "读取修改内容失败：" + e.getMessage());
            log.warn("MagicAPI Git 读取本地修改内容失败, 操作者: {}, 文件: {}, 原因: {}",
                    user.getUsername(), path, e.getMessage());
        }
        return result;
    }

    /**
     * 选择性提交：只提交并推送勾选的文件，未勾选的文件保留在本地工作区，不丢弃。
     * 请求体：{message, files:[仓库相对路径...]}；提交人与推送凭证仍按当前登录用户匹配。
     */
    @PostMapping("/magic/git-sync/commit-selected")
    public Map<String, Object> gitCommitSelected(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                                 @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        String message = body == null || body.get("message") == null ? null : String.valueOf(body.get("message")).trim();
        if (message == null || message.isEmpty()) {
            result.put("code", 400);
            result.put("message", "提交说明不能为空");
            return result;
        }
        List<String> files = toStringList(body == null ? null : body.get("files"));
        if (files.isEmpty()) {
            result.put("code", 400);
            result.put("message", "请至少选择一个要提交的文件");
            return result;
        }
        try {
            String commitResult = magicGitSyncService.commitSelected(user.getUsername(), message, files);
            result.put("code", 200);
            result.put("message", commitResult);
            log.info("MagicAPI Git 选择性提交成功, 操作者: {}, 文件数: {}, 文件: {}",
                    user.getUsername(), files.size(), files);
        } catch (GitMergeConflictException e) {
            putConflictResult(result, e, user.getUsername());
        } catch (IllegalArgumentException | IllegalStateException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "提交失败：" + e.getMessage());
            log.warn("MagicAPI Git 选择性提交失败, 操作者: {}, 文件数: {}, 原因: {}",
                    user.getUsername(), files.size(), e.getMessage());
        }
        return result;
    }

    /**
     * 解决 Git 合并冲突并推送：请求体 {message?, resolutions:[{path, content, deleted}]}，
     * 后端重新拉取、合并、按解决方案覆盖冲突文件、生成合并提交并推送，成功后刷新已加载接口。
     * 若远端在解决期间又有新提交导致冲突变化，返回 code 409 与最新冲突数据，由冲突面板刷新后重新解决。
     */
    @PostMapping("/magic/git-sync/resolve-merge")
    public Map<String, Object> gitResolveMerge(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                               @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        String message = body == null || body.get("message") == null ? null : String.valueOf(body.get("message"));
        List<GitMergeConflictException.MergeResolution> resolutions = parseResolutions(body == null ? null : body.get("resolutions"));
        if (resolutions.isEmpty()) {
            result.put("code", 400);
            result.put("message", "请提供冲突文件的解决结果");
            return result;
        }
        try {
            String resolveResult = magicGitSyncService.resolveMergeConflict(user.getUsername(), message, resolutions);
            result.put("code", 200);
            result.put("message", resolveResult);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", "RESOLVED");
            result.put("data", data);
            log.info("MagicAPI Git 合并冲突解决成功, 操作者: {}, 文件数: {}", user.getUsername(), resolutions.size());
        } catch (GitMergeConflictException e) {
            putConflictResult(result, e, user.getUsername());
        } catch (IllegalArgumentException | IllegalStateException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "解决冲突失败：" + e.getMessage());
            log.warn("MagicAPI Git 解决合并冲突失败, 操作者: {}, 原因: {}", user.getUsername(), e.getMessage());
        }
        return result;
    }

    /** 填充合并冲突响应：code 409 + data.status=CONFLICT + 结构化冲突数据 */
    private void putConflictResult(Map<String, Object> result, GitMergeConflictException e, String username) {
        result.put("code", 409);
        result.put("message", e.getMessage());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "CONFLICT");
        data.put("conflict", e.getConflict());
        result.put("data", data);
        log.info("MagicAPI Git 遇到合并冲突，等待冲突面板解决, 操作者: {}, 冲突文件数: {}", username,
                e.getConflict() == null ? 0 : e.getConflict().getFiles().size());
    }

    /** 解析前端提交的冲突解决结果列表 */
    private List<GitMergeConflictException.MergeResolution> parseResolutions(Object value) {
        List<GitMergeConflictException.MergeResolution> list = new ArrayList<>();
        if (!(value instanceof List)) {
            return list;
        }
        for (Object item : (List<?>) value) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> map = (Map<?, ?>) item;
            String path = map.get("path") == null ? null : String.valueOf(map.get("path")).trim();
            if (path == null || path.isEmpty()) {
                continue;
            }
            GitMergeConflictException.MergeResolution resolution = new GitMergeConflictException.MergeResolution();
            resolution.setPath(path);
            resolution.setContent(map.get("content") == null ? "" : String.valueOf(map.get("content")));
            Object deleted = map.get("deleted");
            resolution.setDeleted(deleted instanceof Boolean
                    ? (Boolean) deleted : "true".equalsIgnoreCase(String.valueOf(deleted)));
            list.add(resolution);
        }
        return list;
    }

    /**
     * 代码修改历史（提交级）：返回当前分支的提交列表，可按接口文件过滤、关键词筛选、分页。
     * apiId 为编辑器当前打开的接口 id，后端会解析为仓库内 .ms 文件路径并只返回修改过该文件的提交；
     * 同时传入 file 时以 file 为准（file 为仓库相对路径）。
     */
    @GetMapping("/magic/git-sync/history")
    public Map<String, Object> gitHistory(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                          @RequestParam(value = "apiId", required = false) String apiId,
                                          @RequestParam(value = "file", required = false) String file,
                                          @RequestParam(value = "keyword", required = false) String keyword,
                                          @RequestParam(value = "page", required = false, defaultValue = "1") int page,
                                          @RequestParam(value = "size", required = false, defaultValue = "20") int size) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            String targetFile = file;
            if (targetFile == null || targetFile.trim().isEmpty()) {
                targetFile = gitHistoryService.resolveScriptFilePath(apiId);
            }
            GitHistoryService.CommitPage data = gitHistoryService.listCommits(targetFile, keyword, page, size);
            result.put("code", 200);
            result.put("data", data);
        } catch (IllegalArgumentException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "读取提交历史失败：" + e.getMessage());
            log.warn("MagicAPI Git 读取提交历史失败, 操作者: {}, 原因: {}", user.getUsername(), e.getMessage());
        }
        return result;
    }

    /**
     * 提交详情：变更文件列表；传入 file 时额外返回该文件在该提交、其父提交及当前工作区中的内容，
     * 供编辑器展示差异并确认回退。
     */
    @GetMapping("/magic/git-sync/history/commit")
    public Map<String, Object> gitHistoryCommit(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                                @RequestParam(value = "id", required = false) String id,
                                                @RequestParam(value = "file", required = false) String file) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        if (id == null || id.trim().isEmpty()) {
            result.put("code", 400);
            result.put("message", "提交 ID 不能为空");
            return result;
        }
        try {
            result.put("code", 200);
            result.put("data", gitHistoryService.commitDetail(id.trim(), file));
        } catch (IllegalArgumentException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "读取提交详情失败：" + e.getMessage());
            log.warn("MagicAPI Git 读取提交详情失败, 操作者: {}, 提交: {}, 原因: {}",
                    user.getUsername(), id, e.getMessage());
        }
        return result;
    }

    /**
     * 代码回退：把指定接口脚本文件（body 带 file）或整个仓库（body 省略 file）恢复为所选提交时的版本，
     * 生成一条新的回退提交并推送，成功后立即刷新已加载接口（不改写历史，可再次回退）。
     * 请求体：{commitId, file?, message?}
     */
    @PostMapping("/magic/git-sync/rollback")
    public Map<String, Object> gitRollback(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                           @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        String commitId = body == null || body.get("commitId") == null ? null : String.valueOf(body.get("commitId")).trim();
        String file = body == null || body.get("file") == null ? null : String.valueOf(body.get("file")).trim();
        String message = body == null || body.get("message") == null ? null : String.valueOf(body.get("message"));
        if (commitId == null || commitId.isEmpty()) {
            result.put("code", 400);
            result.put("message", "回退参数不完整：需要 commitId");
            return result;
        }
        boolean fullRollback = file == null || file.isEmpty();
        try {
            GitHistoryService.RollbackResult rollbackResult = fullRollback
                    ? magicGitSyncService.rollbackAll(user.getUsername(), commitId, message)
                    : magicGitSyncService.rollback(user.getUsername(), commitId, file, message);
            int changedCount = rollbackResult.getFiles() == null ? 0 : rollbackResult.getFiles().size();
            result.put("code", 200);
            result.put("message", fullRollback
                    ? "已全量回退到提交 " + rollbackResult.getRolledBackToShortId()
                        + "（共变更 " + changedCount + " 个文件）并生成新提交 " + rollbackResult.getShortId() + " 推送成功"
                    : "已回退到提交 " + rollbackResult.getRolledBackToShortId()
                        + " 并生成新提交 " + rollbackResult.getShortId() + " 推送成功");
            result.put("data", rollbackResult);
            log.info("MagicAPI Git 代码回退成功, 操作者: {}, 范围: {}, 文件: {}, 回退到: {}, 新提交: {}",
                    user.getUsername(), fullRollback ? "全量" : "单文件", rollbackResult.getFile(),
                    rollbackResult.getRolledBackToShortId(), rollbackResult.getShortId());
        } catch (IllegalArgumentException | IllegalStateException e) {
            result.put("code", 400);
            result.put("message", e.getMessage());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "代码回退失败：" + e.getMessage());
            log.warn("MagicAPI Git 代码回退失败, 操作者: {}, 提交: {}, 文件: {}, 原因: {}",
                    user.getUsername(), commitId, file, e.getMessage());
        }
        return result;
    }

    /**
     * 刷新凭证缓存：调整数据库凭证表后无需重启或等待 TTL 过期即可生效
     */
    @PostMapping("/magic/git-sync/credential/refresh")
    public Map<String, Object> refreshCredential(@RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        credentialService.refreshCache();
        log.info("MagicAPI Git 凭证缓存已刷新, 操作者: {}", user.getUsername());
        result.put("code", 200);
        result.put("message", "凭证缓存已刷新");
        return result;
    }

    /**
     * 导出文档：可选接口树（分组树 + 接口列表 + 轻量校验标记）
     */
    @GetMapping("/magic/git-sync/doc/tree")
    public Map<String, Object> docTree(@RequestHeader(value = TOKEN_HEADER, required = false) String token) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            result.put("code", 200);
            result.put("data", docExportService.buildTree());
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "读取接口树失败：" + e.getMessage());
        }
        return result;
    }

    /**
     * 导出文档：按勾选 id / 分组 / 路径前缀筛选导出 Markdown
     */
    @PostMapping("/magic/git-sync/doc/export")
    public Map<String, Object> docExport(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                         @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> result = new HashMap<>();
        MagicUser user = currentUser(token);
        if (user == null) {
            return unauthorized(result);
        }
        try {
            List<String> ids = toStringList(body == null ? null : body.get("ids"));
            List<String> groupIds = toStringList(body == null ? null : body.get("groupIds"));
            String prefix = body == null || body.get("prefix") == null ? null : String.valueOf(body.get("prefix"));
            Map<String, Object> exported = docExportService.export(ids, prefix, groupIds);
            log.info("MagicAPI Git 导出接口文档, 操作者: {}, 接口数: {}, 勾选: {}, 分组: {}, 前缀: {}",
                    user.getUsername(), exported.get("count"), ids.size(), groupIds.size(), prefix);
            result.put("code", 200);
            result.put("message", "文档导出成功（共 " + exported.get("count") + " 个接口）");
            result.put("data", exported);
        } catch (Exception e) {
            result.put("code", 500);
            result.put("message", "导出失败：" + e.getMessage());
            log.warn("MagicAPI Git 导出接口文档失败, 操作者: {}, 原因: {}", user.getUsername(), e.getMessage());
        }
        return result;
    }

    /**
     * pre-push 校验接口：校验项与加载前校验对齐，
     * 请求体 {files:[{path, script}]}，其中 script 可为 .ms 文件完整内容或纯脚本。
     * 鉴权：配置了 pre-push.token 时校验 X-Git-Sync-Token 请求头；否则回退编辑器登录态。
     */
    @PostMapping("/magic/git-sync/validate")
    public Map<String, Object> validatePush(@RequestHeader(value = TOKEN_HEADER, required = false) String token,
                                            @RequestHeader(value = PREPUSH_TOKEN_HEADER, required = false) String pushToken,
                                            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> result = new HashMap<>();
        if (!authorizedForValidate(token, pushToken)) {
            result.put("code", 401);
            result.put("message", "未授权：请配置 magic-api.git-sync.pre-push.token 并在 X-Git-Sync-Token 请求头携带，或使用已登录的 Magic-Token");
            return result;
        }
        List<ScriptValidator.Issue> issues = new ArrayList<>();
        Object filesObj = body == null ? null : body.get("files");
        if (filesObj instanceof List) {
            for (Object item : (List<?>) filesObj) {
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<?, ?> file = (Map<?, ?>) item;
                // 支持明文 path/script（编辑器场景）与 Base64 的 pathBase64/contentBase64（pre-push 钩子场景，避免脚本转义）
                String path = decodeField(file, "path", "pathBase64");
                String content = decodeField(file, "script", "contentBase64");
                issues.addAll(validateFileEntry(path, content));
            }
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();
        for (ScriptValidator.Issue issue : issues) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("interfacePath", issue.getInterfacePath());
            entry.put("message", issue.getMessage());
            entry.put("file", issue.getFile());
            if (issue.errorLevel()) {
                errors.add(entry);
            } else {
                warnings.add(entry);
            }
        }
        boolean pass = errors.isEmpty();
        result.put("code", 200);
        result.put("message", pass ? "校验通过" : "校验未通过，共 " + errors.size() + " 个阻断问题");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", pass);
        data.put("errors", errors);
        data.put("warnings", warnings);
        result.put("data", data);
        log.info("MagicAPI Git pre-push 校验完成, 文件数: {}, 通过: {}, 阻断: {}, 提示: {}",
                filesObj instanceof List ? ((List<?>) filesObj).size() : 0, pass, errors.size(), warnings.size());
        return result;
    }

    /** 读取明文字段；不存在时回退读取同名 Base64 字段并解码 */
    private String decodeField(Map<?, ?> file, String plainKey, String base64Key) {
        Object plain = file.get(plainKey);
        if (plain != null) {
            return String.valueOf(plain);
        }
        Object encoded = file.get(base64Key);
        if (encoded == null) {
            return "";
        }
        try {
            return new String(Base64.getDecoder().decode(String.valueOf(encoded).trim()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 校验单个文件条目：.ms 完整内容优先按接口定义解析，否则按纯脚本校验 */
    private List<ScriptValidator.Issue> validateFileEntry(String path, String content) {
        ApiInfo api = MagicGitSyncService.parseApiFile(content);
        if (api != null) {
            return scriptValidator.validateApi(api, path);
        }
        String display = path == null || path.isEmpty() ? "未命名脚本" : path;
        return scriptValidator.validate(display, content);
    }

    private boolean authorizedForValidate(String loginToken, String pushToken) {
        String configured = syncProperties.getPrePush() == null ? null : syncProperties.getPrePush().getToken();
        if (configured != null && !configured.trim().isEmpty()) {
            return pushToken != null && configured.trim().equals(pushToken.trim());
        }
        // 未配置共享令牌时回退编辑器登录态：不需要登录的部署直接放行，需要登录的部署校验 Magic-Token
        if (!authorizationInterceptor.requireLogin()) {
            return true;
        }
        return currentUser(loginToken) != null;
    }

    private List<String> toStringList(Object value) {
        List<String> list = new ArrayList<>();
        if (value instanceof List) {
            for (Object item : (List<?>) value) {
                if (item != null && !String.valueOf(item).trim().isEmpty()) {
                    list.add(String.valueOf(item).trim());
                }
            }
        }
        return list;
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
