# Git 私人令牌（Personal Access Token）获取教程

> 适用场景：使用 **magic-api-git-sync-starter** 插件时，为每位成员在 **Gitee（码云）** 或 **GitHub** 获取 HTTPS Git 私人令牌。
>
> 私人令牌（Personal Access Token，简称 PAT）相当于"专用密码"，用于 HTTPS 拉取/推送代码。**令牌只在生成时显示一次**，生成后请立即复制保存；不要提交到 Git 仓库，也不要发到群聊、工单截图里。

---

## 一、先了解：插件里哪里会用到令牌

| 使用位置 | 配置项 / 字段 | 填写内容 |
| --- | --- | --- |
| 默认 Git 用户（数据库凭证默认启用，**必须配置**） | 数据库凭证表 `magic_git_sync_credential` 中 `editor_username='admin'`（默认值，可由 `credential.db.default-user` 调整）的 `git_username` / `git_token` | 未命中个人凭证、未登录、克隆仓库、启动拉取、定时拉取以及个人凭证不可用时都默认使用 admin 的 Git 配置；表中缺少可用的 admin 配置时插件提示“请先去配置用户” |
| 成员个人账号（推荐，按编辑器用户区分） | `magic_git_sync_credential.git_username` / `git_token` | `git_username` 填 Git 平台账号，`git_token` 填私人令牌明文或 `enc:v1:` 密文 |
| 全局备用账号（仅 `credential.db.enabled=false` 时使用） | `magic-api.resource.git.username` / `password` | `username` 填 Git 平台账号，`password` 填私人令牌；开启数据库凭证时不再读取（插件 2.0.0 默认开启数据库凭证） |

> 说明：`git_username` 是 Git 平台的**账号名**（Gitee 为个人空间地址里的用户名，如 `https://gitee.com/<用户名>` 中的 `<用户名>`；GitHub 为登录用户名），不是昵称或邮箱。该账号必须是目标仓库的成员/协作者，并拥有推送权限。

令牌所需权限：**仓库代码读写**（能够 clone / pull / push）。不同平台的具体权限项见下文。

---

## 二、Gitee（码云）获取私人令牌

### 2.1 生成步骤

1. 使用**测试账号**登录 Gitee：<https://gitee.com>。
   - 确认该账号已加入测试仓库（仓库 → 管理 → 仓库成员，角色至少为"开发者"；或由仓库管理员在成员管理中邀请）。
2. 点击右上角头像 → **设置** → 左侧菜单 **安全设置** → **私人令牌**。
   - 直达链接：<https://gitee.com/profile/personal_access_tokens>
3. 点击 **生成新令牌**。
4. 填写令牌信息：
   - **令牌描述**：写清用途和归属，例如 `magic-api-test-devA-202612`；
   - **有效期**：按团队安全要求选择（测试环境可选 30/90 天或 1 年；如页面支持"自定义"请设置合理期限）；
   - **权限范围**：至少勾选 **`projects`**（仓库/项目相关权限，拉取、推送代码必需）；
     其余权限（`issues`、`pull_requests` 等）按最小权限原则，不需要就不要勾选。
5. 点击 **提交**，按提示输入 Gitee 登录密码或完成二次验证。
6. 页面显示生成的令牌字符串后，**立即复制**并保存到团队约定的安全位置（密码管理器/加密文档）。页面关闭后无法再次查看；如果丢失只能删除并重新生成。

### 2.2 注意事项

- 使用 Gitee 私人令牌作为 HTTPS Git 密码时，Git 用户名填 Gitee 用户名，密码填令牌原文。
- 如果仓库开启了**分支保护**（如限制 `master` 直接推送），需要仓库管理员开放测试账号的推送权限，或改用允许推送的分支测试。
- Gitee 部分功能/推送要求账号完成手机号绑定或实名认证；如无法推送，先确认账号状态与仓库成员权限。
- 默认通过数据库凭证表管理凭证（`admin` 默认用户 + 成员个人用户），建议不要把令牌写进 `application.yml` 后提交到仓库；确需配置全局账号时用环境变量占位，或统一使用数据库凭证表 + 加密存储。

### 2.3 验证令牌是否可用（可选）

在 Git Bash 中执行（把 `<用户名>`、`<令牌>`、`<owner>`、`<repo>` 替换为实际值）：

```bash
git ls-remote "https://<用户名>:<令牌>@gitee.com/<owner>/<repo>.git" HEAD
```

- 返回一行 40 位提交 ID（类似 `xxxxxxxx... HEAD`）说明令牌可正常访问仓库；
- 返回 `Authentication failed` / `403`：令牌错误、过期、被撤销，或缺少 `projects` 权限；
- 返回 `404`（私有仓库）：账号没有该仓库权限，或仓库地址写错。

> 不要把带令牌的 URL 写入仓库的 `.git/config` 或留存在命令历史中；验证完请关闭终端或清理历史。

---

## 三、GitHub 获取私人令牌

GitHub 有两种令牌：**Fine-grained token（细粒度令牌，推荐）** 和 **Classic token（经典令牌，备选）**。日常测试推荐使用 Fine-grained token，可限制到单个测试仓库。

### 3.1 Fine-grained personal access token（推荐）

1. 使用**测试账号**登录 GitHub：<https://github.com>。
   - 确认账号已验证邮箱，且已被加入目标仓库为 Collaborator（有 Write 权限）。
2. 点击右上角头像 → **Settings** → 左侧最下方 **Developer settings** → **Personal access tokens** → **Fine-grained tokens**。
   - 直达链接：<https://github.com/settings/personal-access-tokens>
3. 点击 **Generate new token**。
4. 填写表单：
   - **Token name**：如 `magic-api-test-devA`；
   - **Expiration**：按团队要求选择（如 30/60/90 天或 Custom）；
   - **Description**：可填用途说明；
   - **Resource owner**：选择个人账号（若测试仓库属于组织，需选对应组织，且可能需要组织管理员审批）；
   - **Repository access**：推荐选 **Only select repositories**，只勾选测试仓库（最多 50 个仓库）；也可选 All repositories（权限更大，不推荐）；
   - **Permissions** → **Repository permissions**：
     - 找到 **Contents**，设置为 **Read and write**（克隆、拉取、推送代码必需）；
     - `Metadata` 为只读权限，GitHub 会自动附带，无需手动修改；
     - 如需修改 `.github/workflows/` 下的工作流文件，再加 `Workflows: Read and write`（普通插件测试通常不需要）。
5. 点击 **Generate token** 并确认。
6. 页面显示以 `github_pat_` 开头的令牌字符串，**立即复制保存**（只显示一次）。

### 3.2 Classic personal access token（备选）

1. 登录 GitHub → 头像 → **Settings** → **Developer settings** → **Personal access tokens** → **Tokens (classic)**。
   - 直达链接：<https://github.com/settings/tokens>（新建：<https://github.com/settings/tokens/new>）
2. 点击 **Generate new token** → **Generate new token (classic)**。
3. 填写：
   - **Note**：如 `magic-api-test-devA`；
   - **Expiration**：选择过期时间；
   - **Select scopes**：至少勾选 **`repo`**（私有仓库的完整读写；公开仓库推送也需要该权限）。如要改 `.github/workflows/`，额外勾选 `workflow`。
4. 点击 **Generate token**，按提示输入密码/完成 2FA。
5. 页面显示以 `ghp_` 开头的令牌，**立即复制保存**（只显示一次）。

### 3.3 验证令牌是否可用（可选）

在 Git Bash 中执行：

```bash
git ls-remote "https://<GitHub用户名>:<令牌>@github.com/<owner>/<repo>.git" HEAD
```

- 返回 `HEAD` 提交 ID 表示成功；
- `Authentication failed` / `403`：令牌错误、过期、被撤销或权限不足；
- `404`（私有仓库）：账号未被邀请为 Collaborator 或令牌未授权该仓库；
- GitHub 已禁用"账号密码"方式推送 HTTPS，必须使用令牌。

---

## 四、在插件测试中如何使用令牌

### 4.1 明文方式（测试环境最简单）

在数据库凭证表中直接填写令牌原文（不加任何前缀）：

```sql
UPDATE `magic_git_sync_credential`
SET `git_username` = 'devA_gitee',
    `git_token` = '你的私人令牌明文',
    `enabled` = 1
WHERE `editor_username` = 'alice';
```

修改后无需重启：在编辑器右上角"提交"弹窗中点击 **刷新凭证缓存**（调用 `POST /magic/git-sync/credential/refresh`），或等待 `cache-ttl`（默认 5 分钟）过期。

### 4.2 加密方式（推荐用于长期/共享环境）

配置解密密钥 `magic-api.git-sync.credential.db.token-encrypt-key`（建议用环境变量注入），然后用插件内置命令加密令牌，把**整串输出**写入 `git_token`（输出已自动包含 `enc:v1:` 前缀，不要手工加前缀，也不要再加密一次）：

```bash
java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher encrypt '<私人令牌>' '<密钥>'
```

可选自检（应还原出令牌原文）：

```bash
java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher decrypt '<上一步整串密文>' '<密钥>'
```

> 更多明文/密文混用、常见错误与排查见插件 `README.md` 及 `sql/magic_git_sync_credential.sql` 注释。

### 4.3 默认用户 admin（必需）与全局账号（关闭数据库凭证时）

插件 2.0.0 默认启用数据库凭证（`credential.db.enabled=true`），拉取 / 提交 / 克隆 / 启动拉取 / 定时拉取默认使用凭证表中 `editor_username='admin'` 的 Git 配置。**必须在凭证表中配置可用的 admin 行**（`enabled=1` 且 `git_username`、`git_token` 非空），否则操作时提示“请先去配置用户”：

```sql
INSERT INTO `magic_git_sync_credential`
  (`editor_username`, `git_username`, `git_token`, `web_password`, `enabled`)
VALUES
  ('admin', '<admin_git_username>', '<admin_private_token>', NULL, 1)
ON DUPLICATE KEY UPDATE
  `git_username` = VALUES(`git_username`),
  `git_token`    = VALUES(`git_token`),
  `enabled`      = VALUES(`enabled`);
```

> - 默认用户名可通过 `magic-api.git-sync.credential.db.default-user` 调整（默认 `admin`）。
> - 未命中个人凭证、个人凭证禁用 / 不完整 / 解密失败 / 查询异常时，均回退使用默认用户 admin 的 Git 配置。
> - 仅当 `credential.db.enabled=false` 时才改为读取 `magic-api.resource.git` 全局账号：

```yaml
magic-api:
  resource:
    git:
      url: https://gitee.com/<owner>/<repo>.git
      # username / password 仅在 credential.db.enabled=false 时作为全局回退账号使用
      username: <Git平台用户名>
      password: <私人令牌>   # 建议用环境变量占位：${GIT_TOKEN:}
      branch: master
```

---

## 五、安全注意事项与常见问题

### 5.1 安全要求

- **只在生成时可见**：生成后立即保存；遗失只能撤销重建。
- **最小权限**：只给测试仓库所需的仓库读写权限；Fine-grained token 只勾选测试仓库。
- **设置有效期**：定期轮换令牌；测试结束后及时在平台撤销（Gitee：私人令牌页面删除；GitHub：Settings → Developer settings → Personal access tokens 中 Delete/Revoke）。
- **不要硬编码入库**：不要把真实令牌、密码写入代码、配置文件、测试文档或提交到 Git；CI/部署使用环境变量或密钥管理。
- **怀疑泄露立即处理**：到 Git 平台撤销旧令牌 → 重新生成 → 更新数据库凭证表或配置 → 点"刷新凭证缓存"或重启应用。

### 5.2 常见问题

| 现象 | 可能原因 | 处理方式 |
| --- | --- | --- |
| `remote: Authentication failed` / `403` | 令牌错误、已过期/被撤销；Gitee 未勾选 `projects`；Git 用户名填错 | 核对用户名与令牌；重新生成令牌并勾选仓库读写权限 |
| 推送 `403` / `pre-receive hook declined` | 账号不是仓库成员/无写权限；分支受保护 | 让管理员添加为协作者/开发者；放开测试分支保护 |
| 私有仓库 `404` / `Repository not found` | 账号未被授权该仓库；Fine-grained token 未选中该仓库 | 邀请账号为 Collaborator；令牌 Repository access 勾选测试仓库 |
| GitHub 提示密码认证不受支持 | GitHub 已禁用 HTTPS 密码认证 | 使用私人令牌代替密码 |
| 插件日志出现"解密失败/回退默认用户" | `git_token` 写成了手工拼接的 `enc:v1:` 前缀，或密钥不一致/未配置 | 用 `TokenCipher encrypt` 重新生成并整串入库；确认 `token-encrypt-key` 一致；刷新凭证缓存（该用户会回退使用默认用户 admin 的配置） |
| 操作提示"请先去配置用户" | 凭证表中不存在可用的默认用户 `admin`（未配置 / `enabled=0` / `git_username` 或 `git_token` 为空 / 密文解密失败），或 `default-user` 指定的用户不存在 | 按 4.3 在凭证表中配置可用的默认用户 Git 凭证；默认用户未命中不缓存，配置后下次操作即生效，也可点"刷新凭证缓存" |
| 修改凭证表后不生效 | 凭证查询有 5 分钟缓存（`cache-ttl`） | 点"提交"弹窗中的"刷新凭证缓存"，或等待缓存过期 |
| 插件日志出现令牌明文 | 令牌被其他组件错误打印 | 立即改密/撤销令牌；插件自身日志只记录来源（`db`/`default`/`global`）和 Git 账号，不打印令牌 |

### 5.3 平台入口汇总

- Gitee 私人令牌：<https://gitee.com/profile/personal_access_tokens>
- GitHub Fine-grained tokens：<https://github.com/settings/personal-access-tokens>
- GitHub Classic tokens：<https://github.com/settings/tokens>
- GitHub 官方说明：<https://docs.github.com/zh/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens>
