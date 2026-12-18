package com.magicapi.gitsync;

/**
 * 当前请求的 Git 同步上下文（线程内传递）
 * <p>
 * 保存接口时由 {@link GitSyncConflictFilter} 解析请求体并写入当前编辑器用户、
 * 接口路径与操作摘要，随后在同一线程内触发资源写入（{@link GitSyncResource}）
 * 自动提交时读取：编辑器用户用于提交 author 归属与凭证匹配；
 * 提交说明只记录用户填写的备注（自动提交无备注时默认“保存更新”），不额外拼接接口路径与摘要
 */
public final class GitSyncContext {

    private static final ThreadLocal<Info> HOLDER = new ThreadLocal<>();

    private GitSyncContext() {
    }

    public static void set(Info info) {
        HOLDER.set(info);
    }

    public static Info get() {
        return HOLDER.get();
    }

    public static void clear() {
        HOLDER.remove();
    }

    public static final class Info {

        /** 编辑器登录用户名（可能为空） */
        private final String editorUsername;

        /** 接口路径标识（如 GET /api/user/list），为空表示非保存接口操作 */
        private final String interfacePath;

        /** 变更摘要（如 保存修改 / 新建接口） */
        private final String summary;

        public Info(String editorUsername, String interfacePath, String summary) {
            this.editorUsername = editorUsername;
            this.interfacePath = interfacePath;
            this.summary = summary;
        }

        public String getEditorUsername() {
            return editorUsername;
        }

        public String getInterfacePath() {
            return interfacePath;
        }

        public String getSummary() {
            return summary;
        }
    }
}
