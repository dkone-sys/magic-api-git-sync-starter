# magic-api-git-sync-starter

magic-api（2.2.x）Git 存储协作增强插件。解决官方 git 存储的三个痛点：

1. **运行期无法同步远程代码** —— 官方只在启动时拉取一次，别人推上去的代码必须重启才能生效。
   本插件在编辑器工具栏注入 **拉取** 按钮，点击立即 `git pull` 并重新加载内存中的接口，免重启。
2. **一个项目只有一套全局 Git 账号** —— 官方 `magic-api.resource.git` 只能配置一个账号，
   多人共用会导致提交记录全是同一个人、且密码/令牌暴露给所有成员。
   本插件支持**每个开发者用自己的 Git 账号 + 私人令牌**拉取/提交，按编辑器登录用户名自动匹配。
3. **每次保存都强制提交推送** —— 官方行为固定为保存即提交推送。
   本插件提供 `auto-commit` 开关，可改为"保存只写本地，攒一批后用编辑器 **提交** 按钮填写说明统一提交"。

另外附带一个小增强：**导出弹窗模糊搜索**（打开"导出"弹窗时顶部自动出现搜索框）。

## 1. 快速接入

### 前提条件

- 项目已启用 magic-api 的 git 存储（`magic-api.resource.type: git`），即已引入
  `magic-api-spring-boot-starter` 与 `magic-api-plugin-git`（本插件依赖全部为 `provided`，不传递任何依赖）
- Spring Boot 2.x（Servlet 栈），JDK 1.8+
- 使用数据库凭证表方式时，应用中需有可用 `DataSource`

### 引入依赖

```xml
<dependency>
    <groupId>io.github.dkone-sys</groupId>
    <artifactId>magic-api-git-sync-starter</artifactId>
    <version>1.2.4</version>
</dependency>
```

### 编辑器配置

```yaml
magic-api:
  resource:
    type: git
    git:
      url: https://gitee.com/xxx/xxx.git
      username: 全局账号          # 未匹配到个人凭证时的回退账号
      password: 密码或私人令牌
      branch: master
  # 注入"提交/拉取"按钮与导出搜索框（JS 已内置在 jar 中，固定这样写即可）
  editor-config: classpath:magic-git-sync-editor.js
```

引入依赖即自动装配生效（`spring.factories`），无需写任何代码。
关闭插件：`magic-api.git-sync.enabled: false`。

## 2. 编辑器操作

登录编辑器后，顶部工具栏右侧出现两个图标按钮（未登录不渲染；操作中图标变蓝，鼠标悬停显示文字说明）：

| 按钮 | 行为 |
| --- | --- |
| ⬆ 提交 | 弹出提交说明弹窗 → 把本地**全部**变更提交并推送；推送前自动先拉取合并远程变更，避免非快进被拒 |
| ⬇ 拉取 | 立即 `git pull`，检测到新提交时自动 `refresh()` 重新加载接口，页面直接可用 |

- 鉴权复用编辑器登录态：前端从浏览器本地存储取 `Magic-Token` 放入请求头，
  后端用 `AuthorizationInterceptor.getUserByToken()` 校验，**无需配置任何额外秘钥**。
- 操作人识别：以当前登录的编辑器用户名为匹配键查找该开发者的个人凭证，
  提交记录的 author 与推送认证都用对应个人账号。
- 接口（也可脱离页面手工调用）：

| 接口 | 说明 |
| --- | --- |
| `POST /magic/git-sync` | 拉取并刷新，需 `Magic-Token` 请求头 |
| `POST /magic/git-commit?message=xxx` | 提交推送，说明不能为空，需 `Magic-Token` 请求头 |

未登录或 token 过期时返回 `{code:401}`。

## 3. 配置说明

所有配置都在 `magic-api.git-sync` 下：

```yaml
magic-api:
  git-sync:
    enabled: true                     # 总开关，默认 true
    auto-commit: true                 # 保存/删除/重命名后是否自动提交推送，默认 true（与官方行为一致）
                                      # false = 保存只写本地文件，由编辑器"提交"按钮手动提交
    remote-url:                       # 可选：每次操作前自动把本地克隆的 origin 改写为该地址
                                      # （免手工改本地仓库；如 https 与 ssh 互切）
    # ---- 单人凭证（回退用） ----
    credential:
      type: none                      # none=回退全局账号 / ssh=个人私钥 / https=个人账号
      private-key: ~/.ssh/id_rsa      # ssh：私钥路径，支持 ~ 前缀，不配默认 ~/.ssh/id_rsa
      passphrase:                     # ssh：私钥口令，没有可不填
      username:                       # https：个人账号
      password:                       # https：密码或私人令牌
      remote-url:                     # 同顶层 remote-url（旧配置，顶层优先）
    # ---- 多人凭证（yml 方式），按编辑器登录用户名匹配 ----
    credentials:
      - user: admin                   # 编辑器登录用户名（匹配键）
        username: your-gitee-account  # 该成员自己的 Git 账号
        password: your-private-token  # 该成员的私人令牌
    # ---- 多人凭证（数据库方式），配置表名即启用，实时查表，新增成员无需重启 ----
    db:
      table: magic_git_sync_credential
      user-column: editor_username    # 编辑器用户名列（默认值，可按需改）
      username-column: git_username   # Git 账号列
      token-column: git_token         # 私人令牌列
```

**凭证查找顺序**（以触发操作的编辑器登录用户名为匹配键）：

```
数据库表（db.table，实时查） → yml 列表（credentials） → 单人配置（credential） → 全局账号（resource.git）
```

数据库建表参考：

```sql
CREATE TABLE magic_git_sync_credential (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  editor_username VARCHAR(64) NOT NULL COMMENT 'magic-api 编辑器登录用户名',
  git_username VARCHAR(64) NOT NULL COMMENT 'Gitee/GitHub 账号',
  git_token VARCHAR(128) NOT NULL COMMENT '私人令牌',
  UNIQUE KEY uk_editor (editor_username)
);
```

## 4. 工作原理

- **顶替官方 GitResource**：自动配置通过 `@AutoConfigureBefore` 抢在官方
  `MagicGitConfiguration` 之前注册 `GitSyncResource`，官方 Bean 带
  `@ConditionalOnMissingBean` 自动让位。由此获得两项增强：
  保存后是否自动提交推送由 `auto-commit` 控制；提交/推送按操作人的个人凭证执行。
- **启动时拉取一次**：与官方行为对齐；拉取失败只记日志，不阻断启动（用本地现有文件）。
- **config-js 禁缓存**：插件自带过滤器对 `/magic/web/config-js` 返回 `no-store`，
  升级插件后刷新页面即加载最新注入脚本，无需清浏览器缓存。

## 5. 注意事项 ⚠️

### 本地仓库目录

- git 存储模式下，官方 git 插件固定克隆到盘符根目录 `data/magic-api`
  （Windows 即 `D:\data\magic-api`），**`magic-api.location` 对 git 存储不生效**。
- 本插件定位仓库目录的规则：优先 `location`（仅当其下存在 `.git` 时），
  否则回退各盘符根目录下的 `data/magic-api`。

### 凭证与安全

- **远程地址格式必须与凭证方式一致**：`https://` 地址配账号/令牌，
  `git@` 地址配 SSH 私钥。不匹配时报 `Auth fail`，可用 `remote-url` 自动改写。
- **不要明文提交令牌到代码库**：yml 中的口令/令牌建议用环境变量占位，
  例如 `passphrase: ${GIT_SYNC_PASSPHRASE:}`；成员多时优先用数据库表方式。
- 提交记录的 author 使用匹配到的 Git 账号（邮箱为 `账号@magic-api` 占位），
  提交成功提示中的"提交人"显示的是编辑器登录用户名。

### SSH 私钥格式

JGit 5.x 内置 JSch 只认 **PEM 格式的 RSA/EC 私钥**，不支持 ed25519 和 OpenSSH 新格式：

```bash
ssh-keygen -m PEM -t rsa -b 4096 -C "your@email.com"
```

生成后把公钥（`~/.ssh/id_rsa.pub`）登记到 Gitee/GitHub 的 SSH 公钥设置即可。

### 提交行为

- "提交"按钮与 `auto-commit: true` 都是**提交本地全部变更**（`git add .` + 修改/删除），
  不是只提交当前正在编辑的脚本。
- 提交推送前会自动拉取合并一次；若合并产生冲突，接口会提示失败，
  需到本地克隆目录手动解决冲突后再操作。
- `auto-commit: true` 时，保存接口内部自动提交若失败会把异常抛回编辑器
  （提示"git更新失败, 请重试或尝试手动更新"），此时本地文件已写入，重试保存或用提交按钮补推即可。

### 版本与兼容

- 适配 magic-api **2.2.x**（编译基于 2.2.2）、Spring Boot 2.x、JDK 1.8+。
- 插件依赖全部 `provided`：接入项目必须自行引入
  `magic-api-spring-boot-starter` 与 `magic-api-plugin-git`，否则插件不生效。
- Maven Central 已发布版本不可覆盖；本地开发可用
  `mvnw.cmd -f magic-api-git-sync-starter/pom.xml clean install` 覆盖安装同版本到本地仓库，
  正式发布必须升版本号。

### 升级与生效方式

- 注入脚本（按钮、导出搜索框）打包在 jar 内，**升级/重新打包后必须重启应用**，
  再刷新编辑器页面即可，无需清浏览器缓存。
- 编辑器账号与凭证列表的匹配键是**登录用户名**（区分大小写），
  新增成员时 `credentials` 的 `user` 必须与编辑器登录名完全一致。

### 其它

- 导出搜索框为纯前端过滤（空格分隔多关键词、全部命中、不区分大小写），
  不会改动导出内容本身；弹窗关闭后自动清理。
- `enabled: false` 时整个插件不装配（按钮、接口、GitSyncResource 全部退回官方行为）。
