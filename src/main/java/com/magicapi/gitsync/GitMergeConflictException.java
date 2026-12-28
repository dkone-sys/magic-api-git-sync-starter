package com.magicapi.gitsync;

import java.util.ArrayList;
import java.util.List;

/**
 * Git 合并冲突异常：本地提交与远端更新修改了同一文件（或检测到旧版本遗留的未完成合并）时抛出。
 * <p>
 * 携带结构化冲突数据（基线/本地/远端三方内容），供编辑器冲突面板进行可视化合并解决；
 * 发生冲突时仓库会被安全中止合并（不留 MERGING 状态），本地提交与原有未提交修改均保留。
 */
public class GitMergeConflictException extends RuntimeException {

    /** 冲突数据（null 表示未采集到具体文件） */
    private final MergeConflict conflict;

    public GitMergeConflictException(String message, MergeConflict conflict) {
        super(message);
        this.conflict = conflict;
    }

    public MergeConflict getConflict() {
        return conflict;
    }

    /** 合并冲突数据（本地提交 ↔ 远端分支） */
    public static final class MergeConflict {

        /** 提示信息 */
        private String message;

        /** 本地 HEAD 提交 id */
        private String localCommit;

        /** 远端分支当前提交 id */
        private String remoteCommit;

        /** 远端分支名 */
        private String remoteBranch;

        /** 是否已生成本地提交后发生的冲突（编辑器“提交”按钮场景） */
        private boolean afterLocalCommit;

        /** 用户原始提交说明（“提交”按钮触发冲突时记录，解决冲突后用作提交说明；拉取冲突等无原始备注时为空） */
        private String commitMessage;

        /** 是否是从旧版本遗留的未完成合并状态恢复而来 */
        private boolean recovered;

        /** 冲突文件列表 */
        private List<MergeConflictFile> files = new ArrayList<>();

        public String getMessage() {
            return message;
        }

        public void setMessage(String message) {
            this.message = message;
        }

        public String getLocalCommit() {
            return localCommit;
        }

        public void setLocalCommit(String localCommit) {
            this.localCommit = localCommit;
        }

        public String getRemoteCommit() {
            return remoteCommit;
        }

        public void setRemoteCommit(String remoteCommit) {
            this.remoteCommit = remoteCommit;
        }

        public String getRemoteBranch() {
            return remoteBranch;
        }

        public void setRemoteBranch(String remoteBranch) {
            this.remoteBranch = remoteBranch;
        }

        public boolean isAfterLocalCommit() {
            return afterLocalCommit;
        }

        public void setAfterLocalCommit(boolean afterLocalCommit) {
            this.afterLocalCommit = afterLocalCommit;
        }

        public String getCommitMessage() {
            return commitMessage;
        }

        public void setCommitMessage(String commitMessage) {
            this.commitMessage = commitMessage;
        }

        public boolean isRecovered() {
            return recovered;
        }

        public void setRecovered(boolean recovered) {
            this.recovered = recovered;
        }

        public List<MergeConflictFile> getFiles() {
            return files;
        }

        public void setFiles(List<MergeConflictFile> files) {
            this.files = files == null ? new ArrayList<MergeConflictFile>() : files;
        }
    }

    /** 单个冲突文件的三方内容（base=共同基线，local=本地 HEAD，remote=远端分支） */
    public static final class MergeConflictFile {

        /** 仓库相对路径（正斜杠） */
        private String path;

        /** 脚本文件头中的实体 id（非脚本为空） */
        private String entityId;

        /** 接口/函数名称（脚本解析得到；非脚本为文件名） */
        private String name;

        /** 请求方法（脚本解析得到） */
        private String method;

        /** 接口路径（脚本解析得到） */
        private String apiPath;

        /** 是否为 api/function/task 下的 .ms 脚本文件 */
        private boolean script;

        /** 基线版本内容 */
        private String baseContent = "";

        /** 本地版本内容（本地提交 L） */
        private String localContent = "";

        /** 远端版本内容（远端分支最新） */
        private String remoteContent = "";

        /** 基线版本中该文件是否不存在（新建） */
        private boolean baseDeleted;

        /** 本地版本中该文件是否不存在（本地删除） */
        private boolean localDeleted;

        /** 远端版本中该文件是否不存在（远端删除） */
        private boolean remoteDeleted;

        /** 是否为本地提交与远端更新都修改、但改动不重叠而被自动合并的文件（无文本冲突，面板中仍需用户确认合并结果） */
        private boolean autoMerged;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getEntityId() {
            return entityId;
        }

        public void setEntityId(String entityId) {
            this.entityId = entityId;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getMethod() {
            return method;
        }

        public void setMethod(String method) {
            this.method = method;
        }

        public String getApiPath() {
            return apiPath;
        }

        public void setApiPath(String apiPath) {
            this.apiPath = apiPath;
        }

        public boolean isScript() {
            return script;
        }

        public void setScript(boolean script) {
            this.script = script;
        }

        public String getBaseContent() {
            return baseContent;
        }

        public void setBaseContent(String baseContent) {
            this.baseContent = baseContent == null ? "" : baseContent;
        }

        public String getLocalContent() {
            return localContent;
        }

        public void setLocalContent(String localContent) {
            this.localContent = localContent == null ? "" : localContent;
        }

        public String getRemoteContent() {
            return remoteContent;
        }

        public void setRemoteContent(String remoteContent) {
            this.remoteContent = remoteContent == null ? "" : remoteContent;
        }

        public boolean isBaseDeleted() {
            return baseDeleted;
        }

        public void setBaseDeleted(boolean baseDeleted) {
            this.baseDeleted = baseDeleted;
        }

        public boolean isLocalDeleted() {
            return localDeleted;
        }

        public void setLocalDeleted(boolean localDeleted) {
            this.localDeleted = localDeleted;
        }

        public boolean isRemoteDeleted() {
            return remoteDeleted;
        }

        public void setRemoteDeleted(boolean remoteDeleted) {
            this.remoteDeleted = remoteDeleted;
        }

        public boolean isAutoMerged() {
            return autoMerged;
        }

        public void setAutoMerged(boolean autoMerged) {
            this.autoMerged = autoMerged;
        }
    }

    /** 前端提交的单个冲突文件解决结果：保留/合并后的内容，或选择删除 */
    public static final class MergeResolution {

        /** 仓库相对路径 */
        private String path;

        /** 合并后的文件内容（deleted=true 时忽略） */
        private String content = "";

        /** 是否删除该文件（采用删除一侧的结果） */
        private boolean deleted;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content == null ? "" : content;
        }

        public boolean isDeleted() {
            return deleted;
        }

        public void setDeleted(boolean deleted) {
            this.deleted = deleted;
        }
    }
}
