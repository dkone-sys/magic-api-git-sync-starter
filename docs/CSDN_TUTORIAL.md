@[TOC](文章目录)

# magic-api 使用 Git 存储做团队协作：magic-api-git-sync-starter 2.0 配置与使用笔记

> 记录一下给 magic-api 配置 Git 存储与协作插件的完整过程：引入依赖、建凭证表、改 `application.yml`，以及各个工具栏按钮的实际操作方式、配置项说明和常见问题。

- 适用版本：magic-api 2.2.2 / Java 8 / Spring Boot 2.3.x
- 插件坐标：`io.github.dkone-sys:magic-api-git-sync-starter:2.0.0`
- 项目地址：<https://github.com/dkone-sys/magic-api-git-sync-starter>（Apache License 2.0）

---

## 一、背景

magic-api 支持用 Git 仓库保存接口脚本（`magic-api.resource.type=git`），接口、函数、任务分别对应仓库里的 `.ms` 文件。但官方 Git 存储只实现了「启动拉取 + 保存自动提交」这一层基础能力，团队日常使用时还有不少操作要自己解决：

- **拉取代码**：远端有更新时，需要登录服务器到克隆目录执行 `git pull`，再重启应用或手动刷新；
- **多人改同一个接口**：保存时不会检查远端是否已经变更，后保存的人会直接覆盖前面的提交；
- **提交粒度**：保存即自动提交推送，本地调试的临时改动也会一起进提交记录；
- **提交作者**：多人共用一套 Git 凭证时，提交记录里的 author 都是同一个账号，看不出是谁改的；
- **查看历史与回退**：没有界面看提交记录和 diff，回退只能手工在服务器上操作 Git；
- **接口文档**：接口定义和交付文档分开维护，改完接口还要另外更新文档；
- **多人凭证**：每个人的 Git 令牌只能放在 yml 里，Web 编辑器登录也基本靠拦截器里的硬编码账号。

`magic-api-git-sync-starter` 在官方 Git 存储基础上补了对应的功能：编辑器工具栏按钮、保存冲突检测、选择性提交、拉取前校验、历史与回退、Markdown 文档导出、数据库凭证表等。下面按接入顺序把配置和用法整理一遍。

---

## 二、功能清单

引入插件后，编辑器工具栏会多出四个按钮：**提交、拉取、导出文档、历史**。各功能的行为如下：

| 功能 | 行为 |
| --- | --- |
| 拉取 | 在 Web 编辑器里直接拉取远端代码并重载接口；远端有新提交时按钮变蓝，悬停显示新提交数与变更文件数 |
| 提交 | 列出服务器本地未提交的变更文件，支持预览 diff、勾选后只提交选中的文件；弹窗内有“刷新凭证缓存”按钮 |
| 保存冲突检测 | 保存时发现远端有他人提交则拒绝保存，弹出冲突面板：三栏对比（基线 / 本地 / 远端）+ 可编辑的合并结果，支持逐块选择和自由组合 |
| 提交者归属 | 把编辑器登录用户写入 Git 提交的 author；提交说明只记录填写的备注 |
| 拉取前校验 | 拉取后、加载前校验脚本语法、SQL 表字段、入参、返回结构、SQL 拼接风险；有问题拒绝加载，可二次确认后强制加载 |
| 历史与回退 | 按当前接口或全部提交查看提交记录与 diff；支持单个 `.ms` 文件回退，也支持全量回退整个仓库，均生成新提交并推送 |
| 文档导出 | 按分组 / 接口 / 路径前缀导出 Markdown 文档，支持 `@summary`、`@header`、`@param`、`@response` 注解，敏感字段自动脱敏 |
| 多人凭证与登录 | 数据库凭证表按编辑器登录用户匹配个人 Git 账号/令牌，未命中回退默认用户 `admin`；同一张表可维护 Web 登录密码 |
| 其它 | 定时自动拉取（默认关闭）、操作互斥锁、远端变更轮询、可选的 pre-push 校验钩子 |

---

## 三、环境要求与准备

### 3.1 环境要求

| 组件 | 要求 |
| --- | --- |
| JDK | 1.8 及以上（插件以 Java 8 编译） |
| Spring Boot | 2.3.x（插件参考版本 2.3.4.RELEASE） |
| magic-api | 2.2.2 |
| 数据库 | MySQL（存放凭证表，表名/列名可通过配置调整） |
| Git 仓库 | Gitee / GitHub / GitLab 等，HTTPS 地址 |

### 3.2 准备 Git 仓库与私人令牌

Gitee、GitHub 通过 HTTPS 推送代码时不能再用账号密码，需要使用私人令牌（Personal Access Token）：

- **Gitee**：头像 → 设置 → 安全设置 → 私人令牌 → 生成新令牌，至少勾选 `projects` 权限；
- **GitHub**：Settings → Developer settings → Personal access tokens，Fine-grained token 需将目标仓库的 **Contents** 设为 `Read and write`；Classic token 至少勾选 `repo`。

> 令牌只在生成时显示一次，生成后直接保存；不要写进代码或配置文件提交到仓库。`git_username` 填 Git 平台的账号名（如 `https://gitee.com/<用户名>` 里的 `<用户名>`），不是昵称或邮箱，且该账号需要是仓库成员/协作者并有推送权限。

---

## 四、接入配置

### 4.1 引入 Maven 依赖

```xml
<dependency>
    <groupId>io.github.dkone-sys</groupId>
    <artifactId>magic-api-git-sync-starter</artifactId>
    <version>2.0.0</version>
</dependency>
```

插件通过 `spring.factories` 自动装配，不需要额外加 `@Enable*` 注解。

### 4.2 创建凭证表并初始化 admin 用户

插件 2.0.0 默认启用数据库凭证表（`credential.db.enabled=true`）。建表 SQL 完整版在仓库 `sql/magic_git_sync_credential.sql`，核心结构如下：

```sql
CREATE TABLE IF NOT EXISTS `magic_git_sync_credential` (
  `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
  `editor_username` VARCHAR(64) NOT NULL COMMENT 'magic-api 编辑器登录用户名（匹配键）',
  `git_username` VARCHAR(128) NOT NULL COMMENT 'Git 账号',
  `git_token` VARCHAR(512) NOT NULL COMMENT 'Git 私人令牌：明文原文，或 enc:v1: 开头的密文',
  `web_password` VARCHAR(255) DEFAULT NULL COMMENT 'magic-api Web 登录密码（明文）',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用，0 禁用',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_editor` (`editor_username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='MagicAPI Git 编辑器用户凭证表';
```

建表后需要插入一条可用的 `admin` 记录。未命中个人凭证、未登录、克隆仓库、启动拉取、定时拉取等场景都会使用 admin 的 Git 配置：

```sql
INSERT INTO `magic_git_sync_credential`
  (`editor_username`, `git_username`, `git_token`, `web_password`, `enabled`)
VALUES
  ('admin', 'your_git_username', 'your_private_token', 'Admin@1234', 1)
ON DUPLICATE KEY UPDATE
  `git_username` = VALUES(`git_username`),
  `git_token` = VALUES(`git_token`),
  `web_password` = VALUES(`web_password`),
  `enabled` = VALUES(`enabled`);
```

> 把上面的 `your_git_username`、`your_private_token`、`Admin@1234` 换成实际值。表中不存在可用的 admin 记录（`editor_username='admin'`、`enabled=1`、`git_username` 与 `git_token` 非空）时，插件会提示“请先去配置用户”，并拒绝克隆 / 拉取 / 提交等操作。

### 4.3 配置 `application.yml`

最小配置包括三部分：注入编辑器脚本、使用 Git 存储、开启插件：

```yaml
magic-api:
  # 1) 注入工具栏按钮（提交 / 拉取 / 导出文档 / 历史），必配
  editor-config: classpath:magic-git-sync-editor.js

  # 2) 使用 Git 作为资源存储，必配
  resource:
    type: git
    git:
      url: https://gitee.com/your/repo.git
      branch: master
      # 凭证默认使用数据库凭证表（credential.db.enabled=true 时此处不生效）：
      # 默认取表中 editor_username='admin' 的 Git 配置；
      # 仅当 credential.db.enabled=false 时才在此填写全局 username / password
      # username: global_git_user
      # password: global_password_or_token

  # 3) 插件配置（其余参数都有默认值）
  git-sync:
    enabled: true
    auto-commit: false   # 默认 true：保存即自动提交推送；false：保存只写本地，由“提交”按钮选择性提交
    credential:
      db:
        enabled: true
        default-user: admin   # 默认 Git 用户（凭证表中必须存在该用户的可用 Git 配置）
```

> Git 存储模式下，服务端本地克隆目录由 `magic-api.resource.location` 决定，默认 Linux 为 `/data/magic-api/`、Windows 为当前盘符根目录 `\data\magic-api`（如 `D:\data\magic-api\`）。同一台机器部署多个服务时，要分别配置不同的 `magic-api.resource.location`，不要共用同一个目录。

### 4.4 启动并确认

启动 Spring Boot 应用后，打开 Web 编辑器：

```text
http://<host>:<port>/<context-path>/magic/web/index.html
```

登录后工具栏右侧能看到 **提交、拉取、导出文档、历史** 四个按钮，说明编辑器脚本已注入成功。下面逐项说明每个功能怎么用。

---

## 五、功能说明与操作步骤

### 5.1 拉取与远端变更提示

**场景**：同事推送了新提交，想在 Web 编辑器里直接看到。

1. 编辑器前端会定时请求远端状态（默认 20 秒一次，间隔由 `status-check.interval` 控制）。检测到远端有新提交时，**“拉取”按钮变蓝**，悬停提示新提交数和变更文件数；
2. 点击 **拉取**，服务端执行 Git 拉取、校验并重新加载接口；
3. 接口返回状态含义：

| 状态 | 含义 |
| --- | --- |
| `UPDATED` | 拉取成功并已重新加载 |
| `NOT_CHANGED` | 远端没有新提交 |
| `VALIDATION_FAILED`（HTTP 422） | 拉取到新代码，但加载前校验不通过，弹窗列出接口与原因 |
| `LOCKED`（HTTP 429） | 已有同步操作在进行，等待超过 `pull.lock-timeout`（默认 30 秒） |
| `DIRTY_LOCAL`（HTTP 409） | 本地有未提交修改且远端有新提交，拒绝拉取 |

> 遇到 `DIRTY_LOCAL`：先打开“提交”弹窗提交本地修改，再点“拉取”。拉取流程不会执行 `git reset`，本地未提交的修改不会被直接覆盖。

### 5.2 选择性提交

**场景**：本地改了 5 个接口，这次只想提交其中 2 个。

把 `magic-api.git-sync.auto-commit` 设为 `false` 后，编辑器里的保存 / 删除 / 重命名只写服务器本地工作区，不会自动推送：

1. 点击工具栏 **提交**，打开选择性提交弹窗；
2. 弹窗列出本地未提交的变更文件，带 **新增 / 修改 / 删除 / 冲突** 标签；
3. 点击文件可预览相对 HEAD 的 diff；
4. 勾选要提交的文件，填写提交说明，点击提交并推送；
5. 未勾选的文件保留在服务器本地工作区，下次可以继续提交。

`auto-commit=true`（默认值，与官方 Git 存储行为一致）时，保存即自动提交推送；此时仍可以打开“提交”弹窗查看本地残留修改，或使用里面的 **刷新凭证缓存** 按钮。

### 5.3 保存冲突检测与合并

**场景**：A、B 同时编辑同一个接口，B 先保存提交，A 后保存时不能直接覆盖 B 的修改。

1. 打开接口时编辑器会记录**基线版本**；
2. A 保存时插件发现远端已有新提交，**拒绝保存**并弹出冲突面板；
3. 冲突面板布局：
   - **左侧**：冲突文件列表。多个文件先后冲突时会排队，可以逐个切换处理；
   - **右上**：三栏对比（**基线 / 我的修改 / 远端最新**），两边不重叠的改动会自动三方合并；
   - **右下**：可手工编辑的**合并结果**区；
   - **逐块选择**：每个冲突块可以选择“**采用本地 / 采用远端 / 都保留 / 自由组合 / 采用基线**”；其中“自由组合”会打开弹窗，可以按行挑选本地或远端的代码行拼出结果；
4. 每个文件有三种处理方式：
   - **保留我的修改并覆盖**（二次确认）：用本地版本覆盖并提交；
   - **放弃我的修改，加载最新**（二次确认）：丢弃本地修改，采用远端版本；
   - **应用合并结果并保存**：把三栏对比 / 手工编辑的结果作为最终内容保存；
5. 全部冲突处理完后，编辑器自动刷新并恢复相关标签页。

> 冲突处理模式当前仅支持 `reject-with-diff`（拒绝保存 + 返回差异供三栏对比），由 `conflict-check.enabled` 控制开关。

### 5.4 提交者身份归属

- 编辑器登录用户会写入 Git 提交的 author，由 `author-inject.enabled` 控制（默认开启）；
- 取不到登录用户时使用 `author-inject.default-author`（默认 `unknown`），不阻断保存；
- 提交说明只记录填写的备注：自动提交没有备注时默认为“保存更新”，回退时默认为“回退到提交 <短ID>”，不自动拼接接口路径、作者等信息。

### 5.5 拉取前校验与强制加载

**场景**：通过 AI IDE 或他人推送了新脚本，希望在加载前拦下有问题的代码。

拉取到新提交后、加载到内存前，插件会做一轮校验，项目包括：

- 脚本语法（magic-script 解析）；
- SQL 引用的表、字段是否存在；
- 入参校验、返回结构；
- SQL 拼接风险等。

存在阻断级问题时：

1. 拉取返回 `VALIDATION_FAILED`（HTTP 422），弹窗列出具体接口与原因；
2. 新代码不会加载，也不执行 `git reset`；
3. 如果确认问题可以接受，且 `preload-check.force-load-enabled=true`（默认），可点击弹窗中的 **强制加载（跳过校验）**，二次确认后生效（对应接口 `POST /magic/git-sync?force=true`）。确认框提示：跳过校验强制加载后，问题脚本会直接生效且不会自动回滚。

### 5.6 代码历史与回退

点击 **历史** 打开历史面板：

1. **视图切换**：支持“当前接口 / 全部提交”两种视图；
2. **搜索**：按提交说明、提交人、提交 ID 搜索（回车触发）；
3. **提交详情**：
   - 选中提交后查看变更文件和行级 diff；
   - “全部提交”视图下，一个提交包含多个文件时，右侧用纵向滚动列表展示“变更文件（N）”，每项带 **A（新增）/ M（修改）/ D（删除）/ R（重命名）/ C（复制）** 徽标和路径，重命名会显示旧路径，不支持回退的文件标注“不可回退”，点击文件加载对应 diff；
4. **单文件回退**：选中某个 `.ms` 文件后点“回退到此版本”，只恢复该文件到所选提交时的内容。仅支持 `api/`、`function/`、`task/` 目录下的 `.ms` 文件；
5. **全量回退**：不选文件，点“全量回退到此版本”，把整个仓库恢复到所选提交时的状态（该提交之后新增的文件会被删除，之后删除的文件会被恢复）。全量回退要求本地工作区干净（无未提交修改），否则拒绝执行；
6. **确认与刷新**：
   - 回退前确认框会显示目标提交短 ID、影响范围，并说明将生成新提交并推送（不改写历史）；
   - 回退成功后询问：**立即刷新编辑器？未保存的修改会丢失。**
   - 点 **确定**：立即刷新页面并恢复已打开的标签页（当前页面未保存的修改会丢失）；
   - 点 **取消**：服务端接口已经是最新内容，稍后手动刷新页面即可。

> 两种回退都会生成一条新的回退提交并推送，不改写已有提交历史。接口重命名后，旧路径的历史可以切到“全部提交”视图查看。

### 5.7 Markdown 接口文档导出

点击 **导出文档**：

1. 面板展示分组树（父分组 / 子分组 / 接口），勾选分组或接口；**什么都不选则导出全部接口**；
2. 支持搜索：输入接口 / 函数 / 分组名筛选（空格分隔多个关键词），分组与接口父子联动勾选；
3. 校验未通过的接口以红色标记提示；
4. 可填写路径前缀，然后导出 Markdown 文档；
5. 支持脚本注解 `@summary`、`@header`、`@param`、`@response`；名称包含密码、token、secret 等敏感信息的字段会自动脱敏。

导出的 Markdown 可以放进项目 Wiki、文档平台，或随仓库一起提交；接口改动后重新导出即可。

### 5.8 多人凭证与 Web 编辑器登录

#### 5.8.1 凭证查找规则

插件默认启用数据库凭证表（`credential.db.enabled=true`）：

1. 按**编辑器登录用户名**查 `magic_git_sync_credential`：
   - 命中且 `enabled=1`、`git_username` / `git_token` 有效 → 使用个人 Git 账号；
2. 未命中 / `enabled=0` / 账号或令牌为空 / 密文解密失败 / 查询异常 → 回退使用表中**默认用户 `admin`**（可由 `credential.db.default-user` 调整）的 Git 配置；
3. `admin` 也不可用 → 提示“请先去配置用户”，不再读取 `magic-api.resource.git.username/password`；
4. 仅当 `credential.db.enabled=false` 时才全面回退到 `magic-api.resource.git` 的全局账号。

#### 5.8.2 新增成员记录

```sql
-- 个人凭证（明文令牌写法）
INSERT INTO `magic_git_sync_credential`
  (`editor_username`, `git_username`, `git_token`, `web_password`, `enabled`)
VALUES
  ('alice', 'alice_gitee', '<alice_private_token>', 'Alice@1234', 1)
ON DUPLICATE KEY UPDATE
  `git_username` = VALUES(`git_username`),
  `git_token` = VALUES(`git_token`),
  `web_password` = VALUES(`web_password`),
  `enabled` = VALUES(`enabled`);
```

- `git_username` / `git_token`：成员个人的 Git 账号与私人令牌；
- `web_password`：Web 编辑器登录密码（明文）；
- `enabled`：1 启用，0 禁用（禁用后该用户的 Git 操作回退默认用户 admin，且不能通过凭证表登录）；
- 只需要 Web 登录账号、不需要个人 Git 凭证时，`git_username` / `git_token` 填空字符串 `''` 即可（Git 凭证回退 admin）。

#### 5.8.3 令牌明文与密文（`enc:v1:`）

`git_token` 支持两种写法，同一张表可以混用，逐行按是否以 `enc:v1:` 开头识别：

- **明文**：直接填令牌原文，不带任何前缀；
- **密文**：配置解密密钥 `magic-api.git-sync.credential.db.token-encrypt-key`（建议用环境变量注入），再用插件内置 `TokenCipher` 命令生成密文：

```bash
# 加密：一次命令的输出就是最终完整密文（自带 enc:v1: 前缀），整串粘贴入库
java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher encrypt '<私人令牌>' '<密钥>'

# 可选：自检能还原出明文再入库
java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher decrypt '<上一步整串密文>' '<密钥>'
```

输出示例（示意值，每次加密随机 IV，结果不同）：

```text
enc:v1:9xQ2vK7pLm3sT8wZ1rY4uI6oP0aS5dF7gH2jK9lM3nB6vC8xZ1qW4eR7tY0uI2oP5aS8dF9gH
```

使用时注意这几点：

- 不要手工写 `'enc:v1:' + 明文令牌`：前缀是判定密文的唯一依据，会被当成“密文长度非法/解密失败”；
- 不要在 `encrypt` 输出上再做一次 `encrypt`：得到的是密文的密文，无法解密；
- 正确做法：执行一次 `encrypt`，把整串输出原样写入 `git_token` 列；
- 密钥是全局唯一配置，表内所有密文行共用同一个密钥；更换密钥后旧密文全部失效，需要用新密钥重新加密所有密文行；
- 未配置密钥时，明文行照常可用；密文行解密失败并回退默认用户 admin 配置（日志记录 WARN）。

#### 5.8.4 Web 编辑器登录接入（CustomAuthorizationInterceptor）

凭证表的 `web_password` 列不会自动生效，需要宿主自己的 `AuthorizationInterceptor` 调用插件的 `CredentialService.verifyWebPassword(username, password)` 参与登录校验；插件不会替换宿主已有的登录拦截器。

**前提条件**

- 插件已启用（`magic-api.git-sync.enabled=true`，默认开启）：`CredentialService` 由插件自动装配（`@ConditionalOnMissingBean`），不需要手动注册 Bean；插件关闭时该 Bean 不存在，`ObjectProvider.getIfAvailable()` 返回 `null`；
- 数据库凭证表已启用（`credential.db.enabled=true`）且表中有 `web_password` 列（旧表升级执行 `sql/magic_git_sync_credential.sql` 里的 `ALTER TABLE` 语句）；
- 宿主项目已配置 `DataSource`（`CredentialService` 通过它查询凭证表，未配置时登录校验直接返回 `false`）。

**接入步骤**

1. 在 `AuthorizationInterceptor` 实现类中通过 `ObjectProvider<CredentialService>` 注入（不要直接注入 `CredentialService`，这样插件未启用或未装配时不会影响应用启动）；
2. `login(username, password)`：先调用 `credentialService.verifyWebPassword(username, password)`，返回 `true` 时创建 `MagicUser` 并保存登录令牌（token -> user 映射）；返回 `false` 时继续校验内置硬编码账号（两者并存，均可登录）或其它原有登录方式；
3. `requireLogin()` 返回 `true` 开启编辑器登录校验；`getUserByToken(token)` 按 token 返回用户，找不到抛 `MagicLoginException`；`logout(token)` 清理 token 映射，避免已失效 token 长期占用内存；
4. 登录返回的 `MagicUser.username` 要与凭证表 `editor_username` 一致：后续 Git 凭证查找（`editor_username` 匹配）与提交 author 注入都取这个用户名。

完整示例（`CustomAuthorizationInterceptor`，已脱敏）：

```java
package com.example.config;

import com.magicapi.gitsync.CredentialService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.exception.MagicLoginException;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class CustomAuthorizationInterceptor implements AuthorizationInterceptor {

    /**
     * 数据库凭证表（magic_git_sync_credential.web_password）登录校验；
     * 插件未启用/未装配时为空，不影响应用启动与宿主原有账号登录
     */
    private final ObjectProvider<CredentialService> credentialServiceProvider;

    /** 已登录用户令牌存储（并发安全）：token -> MagicUser */
    private final Map<String, MagicUser> tokens = new ConcurrentHashMap<>();

    /**
     * 内置硬编码账号（可选）：与数据库凭证表账号并存，两者记录的账号均可登录；
     * 不使用硬编码账号时，删掉此 Map、静态块以及 login() 中的第 2 步即可
     */
    private static final Map<String, MagicUser> hardcodedUsers;

    static {
        // getToken() 字段用来存放密码（仅用于登录校验，不会作为登录后的 token 下发）
        Map<String, MagicUser> users = new HashMap<>();
        users.put("admin", new MagicUser("1", "admin", "your_hardcoded_password"));
        hardcodedUsers = Collections.unmodifiableMap(users);
    }

    public CustomAuthorizationInterceptor(ObjectProvider<CredentialService> credentialServiceProvider) {
        this.credentialServiceProvider = credentialServiceProvider;
    }

    @Override
    public boolean requireLogin() {
        return true;
    }

    @Override
    public MagicUser getUserByToken(String token) throws MagicLoginException {
        MagicUser user = token == null ? null : tokens.get(token);
        if (user != null) {
            return user;
        }
        throw new MagicLoginException("token无效");
    }

    @Override
    public MagicUser login(String username, String password) throws MagicLoginException {
        if (username == null || password == null) {
            throw new MagicLoginException("用户名或密码不正确");
        }
        // 1) 先校验数据库凭证表 magic_git_sync_credential.web_password
        CredentialService credentialService = credentialServiceProvider.getIfAvailable();
        if (credentialService != null && credentialService.verifyWebPassword(username, password)) {
            MagicUser user = new MagicUser(username, username,
                    UUID.randomUUID().toString().replaceAll("-", ""));
            tokens.put(user.getToken(), user);
            return user;
        }
        // 2) 内置硬编码账号（可选，与凭证表账号并存）
        MagicUser hardcoded = hardcodedUsers.get(username);
        if (hardcoded != null && hardcoded.getUsername().equals(username)
                && hardcoded.getToken().equals(password)) {
            MagicUser user = new MagicUser(hardcoded.getId(), hardcoded.getUsername(),
                    UUID.randomUUID().toString().replaceAll("-", ""));
            tokens.put(user.getToken(), user);
            return user;
        }
        throw new MagicLoginException("用户名或密码不正确");
    }

    @Override
    public void logout(String token) {
        if (token != null) {
            tokens.remove(token);
        }
    }
}
```

**校验规则**

- `verifyWebPassword()` 仅在数据库凭证启用、表/列配置合法、按 `editor_username` 命中记录、`enabled` 为启用状态、`web_password` 非空且与输入密码一致（常量时间比对）时返回 `true`；
- 未命中 / 密码为空 / `enabled=0` / 查询异常（例如旧表没有 `web_password` 列）/ `credential.db.enabled=false` 时返回 `false`，由拦截器继续原有校验，不会因为数据库问题把内置账号锁死；
- 登录校验不缓存，改表后下次登录立即生效（无需“刷新凭证缓存”或重启应用）；日志只记录用户名，不打印密码；
- `web_password` 明文存储、不做加密/哈希，请控制好数据库访问权限；
- 只需要 Web 登录账号、不需要个人 Git 凭证时，`git_username` / `git_token` 填空字符串 `''` 即可（Git 凭证回退默认用户 admin 的配置）；
- 硬编码账号可以继续保留：它与凭证表账号并存、均可登录；不需要时删掉示例里的 `hardcodedUsers`、静态块和 `login()` 第 2 步，统一由凭证表管理 Web 登录密码、Git 推送凭证与提交作者即可；生产环境建议不要保留默认密码。

#### 5.8.5 修改凭证后如何生效

Git 凭证查询有缓存（`credential.db.cache-ttl`，默认 5 分钟）。修改凭证表后不需要重启：

- 在编辑器“提交”弹窗中点击 **刷新凭证缓存**（调用 `POST /magic/git-sync/credential/refresh`）；
- 或等待缓存过期。

> admin 默认用户未配置时结果不缓存；把 admin 配置入库后，下次操作立即生效。

### 5.9 定时自动拉取与互斥锁

- `auto-pull.enabled=true` 后，服务端按 `auto-pull.interval`（默认 `5m`，支持 `s/m/h`）定时拉取并热加载，适合配合其它往仓库推送代码的流程使用；
- 默认关闭，按需开启；
- 拉取、提交、回退共用同一把互斥锁；并发时后到的请求会等待，超过 `pull.lock-timeout`（默认 30s）返回“正在同步中，请稍候重试”。

### 5.10 pre-push 校验钩子（可选）

仓库里的 `hooks/pre-push` 脚本会在 `git push` 前，把本次推送中 `api/*.ms` 的新增/修改文件发送到服务端校验，存在 error 时拒绝 push。

安装到本地克隆仓库：

```bash
cp hooks/pre-push <本地克隆仓库>/.git/hooks/pre-push
chmod +x <本地克隆仓库>/.git/hooks/pre-push
```

配置校验地址与令牌（写在钩子顶部或通过环境变量注入）：

```bash
MAGIC_GIT_SYNC_URL=http://127.0.0.1:9980/demo01/magic/git-sync/validate
MAGIC_GIT_SYNC_TOKEN=<与 magic-api.git-sync.pre-push.token 一致>
```

服务端对应配置：

```yaml
magic-api:
  git-sync:
    pre-push:
      token: ${GIT_SYNC_PREPUSH_TOKEN:}
```

钩子行为：

- 只校验分支推送中 `api/*.ms` 的新增/修改文件；
- 存在 **error** 时拒绝 push 并打印具体接口与原因；**warning** 不拦截；
- 服务端不可达时输出警告并允许推送（fail-open）；
- 配置了 `pre-push.token` 后，钩子必须携带一致的 `X-Git-Sync-Token` 请求头。

---

## 六、配合 AI IDE（Trae / Qoder）编辑 `.ms` 的工作流

Git 存储模式下，magic-api 里的每个接口、函数、任务就是仓库里的一个 `.ms` 文件（分别在 `api/`、`function/`、`task/` 目录下）。浏览器里的编辑器和 Git 仓库操作的是同一份文件，因此也可以直接在 Trae、Qoder 这类 IDE 里改脚本，再通过 Git 流程同步回 magic-api。

### 操作步骤

1. 用 Trae / Qoder 打开（克隆）magic-api 使用的 Git 仓库，地址与 `magic-api.resource.git.url` 相同；
2. 修改已有的 `.ms` 文件，或在对应目录下新增 `.ms` 文件；
3. 在 IDE 里正常 `git add`、`git commit`、`git push` 推送到远端；
4. 回到 magic-api Web 编辑器触发重新加载：
   - 点击工具栏 **拉取**（远端有新提交时按钮变蓝），服务端拉取、校验并重新加载；
   - 或开启 `magic-api.git-sync.auto-pull.enabled=true`，服务端定时自动拉取并重载；
   - 如果 IDE 打开的就是服务器上的本地克隆目录（Linux `/data/magic-api/`、Windows `D:\data\magic-api\`），推送后同样在 Web 点一次“拉取”或等待自动拉取，让服务端内存刷新到最新提交；
5. 刷新浏览器页面，新接口或修改后的接口即可使用。

### `.ms` 文件格式

`.ms` 文件由两部分组成：前面是接口元数据的 JSON，中间是一行至少 8 个 `=` 的分隔线，后面是 magic-script 脚本正文：

```text
{
  "properties" : { },
  "id" : "644c09b07e774bb1915899fa76e4e746",
  "groupId" : "84ea665a1d2e4ca880b22457833a88e5",
  "name" : "测试接口",
  "path" : "/test/hello",
  "method" : "GET",
  "parameters" : [ ],
  "options" : [ ],
  "headers" : [ ],
  "paths" : [ ]
}
================================
return 'Hello magic-api'
```

### 使用时注意

- 已有接口只改分隔线以下的脚本正文即可；新增接口建议先在 Web 编辑器里创建好接口骨架（自动生成正确的 `id`、`groupId` 等元数据），再在 IDE 里完善脚本；
- 推送前先 `git pull`，避免与 Web 编辑器或同事的提交产生冲突；
- 尽量避免 Web 编辑器与 IDE 同时修改同一个接口：Web 编辑器保存的修改最终也会写入同一套 Git 文件（`auto-commit=false` 时暂存在服务器本地工作区）；
- IDE 推送的代码同样会经过拉取前校验（以及可选的 pre-push 钩子），脚本有语法错误或引用了不存在的表 / 字段时，Web 拉取会提示原因且不会加载。

---

## 七、配置参数说明

所有插件配置统一使用前缀 `magic-api.git-sync`。2.0.0 全部配置项与默认值：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `magic-api.editor-config` | —（必配） | 固定为 `classpath:magic-git-sync-editor.js`，注入工具栏按钮 |
| `magic-api.resource.type` | —（必配） | 必须为 `git`，插件基于官方 Git 存储增强 |
| `magic-api.resource.git.url` / `branch` | —（必配） | Git 远程仓库地址与分支 |
| `magic-api.resource.git.username` / `password` | 无 | 全局 Git 账号，仅在 `credential.db.enabled=false` 时生效 |
| `magic-api.resource.location` | `/data/magic-api/` | 服务端本地克隆目录（Windows 解析为当前盘符根目录下 `data\magic-api`）；同机多服务需各自配置不同目录 |
| `git-sync.enabled` | `true` | 插件总开关 |
| `git-sync.auto-commit` | `true` | 保存/删除/重命名后是否自动提交推送；`false` 时只写本地，由“提交”按钮选择性提交 |
| `git-sync.remote-url` | 无 | 可选：同步前把本地仓库 `origin` 远端地址校准为该值（只校准远端地址，与本地代码目录无关） |
| `git-sync.conflict-check.enabled` | `true` | 保存时冲突检测开关 |
| `git-sync.conflict-check.mode` | `reject-with-diff` | 冲突处理模式，当前仅支持 `reject-with-diff` |
| `git-sync.author-inject.enabled` | `true` | 是否将编辑器登录用户写入 Git 提交 author |
| `git-sync.author-inject.default-author` | `unknown` | 未登录 / 取不到用户时的默认作者标识 |
| `git-sync.preload-check.enabled` | `true` | 拉取后、加载前校验开关 |
| `git-sync.preload-check.force-load-enabled` | `true` | 校验不通过时是否允许“强制加载（跳过校验）” |
| `git-sync.pull.lock-timeout` | `30s` | 拉取 / 提交 / 回退互斥锁最长等待时间 |
| `git-sync.export.format` | `md` | 导出文档格式，当前仅支持 `md` |
| `git-sync.auto-pull.enabled` | `false` | 服务器侧定时自动拉取开关 |
| `git-sync.auto-pull.interval` | `5m` | 自动拉取间隔，支持 `s` / `m` / `h` |
| `git-sync.status-check.enabled` | `true` | 远端变更检测开关 |
| `git-sync.status-check.interval` | `20s` | 前端轮询间隔，后端限制在 5s ~ 300s |
| `git-sync.status-check.fetch-cache` | `5s` | 后端 git fetch 结果短缓存 |
| `git-sync.credential.db.enabled` | `true` | 是否启用数据库凭证表；关闭后统一使用全局 `resource.git` 账号 |
| `git-sync.credential.db.table` | `magic_git_sync_credential` | 凭证表名 |
| `git-sync.credential.db.default-user` | `admin` | 默认 Git 用户；未命中/禁用/无效时回退该用户在表中的 Git 配置 |
| `git-sync.credential.db.user-column` | `editor_username` | 编辑器登录用户名列（查表匹配键） |
| `git-sync.credential.db.username-column` | `git_username` | Git 账号列 |
| `git-sync.credential.db.token-column` | `git_token` | Git 令牌列（支持 `enc:v1:` 密文；无前缀按明文处理） |
| `git-sync.credential.db.password-column` | `web_password` | Web 登录密码列（明文） |
| `git-sync.credential.db.enabled-column` | `enabled` | 启用列（1 启用，0 禁用） |
| `git-sync.credential.db.cache-ttl` | `5m` | 凭证缓存有效期 |
| `git-sync.credential.db.token-encrypt-key` | 无 | 令牌解密密钥，建议用环境变量注入 |
| `git-sync.pre-push.token` | 无 | 与 `hooks/pre-push` 钩子对接的共享令牌 |

**完整配置示例：**

```yaml
magic-api:
  editor-config: classpath:magic-git-sync-editor.js   # 编辑器注入脚本（必配），提供工具栏按钮

  resource:
    type: git                                         # 必须使用 git 存储
    # location: /data/magic-api                       # 本地克隆目录（默认 /data/magic-api/，Windows 为当前盘符根目录下 data\magic-api）；同机多服务需各自配置不同目录
    git:
      url: https://gitee.com/your/repo.git            # Git 远程仓库地址
      # 凭证默认使用数据库凭证表（credential.db.enabled=true 时此处不生效）：
      # username / password 仅在 credential.db.enabled=false 时作为全局回退账号使用
      # username: global_git_user
      # password: global_password_or_token
      branch: master                                  # 分支名

  git-sync:
    enabled: true                                     # 插件总开关（默认 true）
    auto-commit: true                                 # 保存 / 删除 / 重命名后是否自动提交推送（默认 true；false 时由“提交”按钮选择性提交）
    # remote-url: https://gitee.com/your/repo.git     # 可选：同步前把本地仓库 origin 远端地址校准为该值（与本地代码目录无关）

    conflict-check:                                   # 保存时冲突检测
      enabled: true                                   # 是否开启冲突检测（默认 true）
      mode: reject-with-diff                          # 冲突处理模式，仅支持 reject-with-diff（默认）

    author-inject:                                    # 提交者身份归属
      enabled: true                                   # 是否将编辑器登录用户写入提交 author（默认 true）
      default-author: unknown                         # 未登录 / 取不到用户时的默认作者标识（默认 unknown）

    preload-check:                                    # 拉取后、加载前校验
      enabled: true                                   # 是否校验语法 / SQL 表字段 / 入参 / 返回结构（默认 true）
      force-load-enabled: true                        # 校验不通过时是否允许“强制加载（跳过校验）”（默认 true）

    pull:
      lock-timeout: 30s                               # 拉取 / 提交 / 回退互斥锁最长等待时间（默认 30s）

    export:
      format: md                                      # 导出文档格式，当前仅支持 md（默认 md）

    auto-pull:                                        # 服务器侧定时自动拉取
      enabled: false                                  # 是否开启（默认 false）
      interval: 5m                                    # 自动拉取间隔，支持 s / m / h（默认 5m）

    status-check:                                     # 远端变更检测（有新提交时“拉取”按钮变蓝）
      enabled: true                                   # 是否开启（默认 true）
      interval: 20s                                   # 前端轮询间隔，后端限制在 5s ~ 300s（默认 20s）
      fetch-cache: 5s                                 # 后端 git fetch 结果短缓存（默认 5s）

    credential:                                       # 多人凭证
      db:
        enabled: true                                 # 是否启用数据库凭证表（默认 true）
        table: magic_git_sync_credential              # 凭证表名（默认 magic_git_sync_credential）
        default-user: admin                           # 默认 Git 用户（默认 admin；表中必须存在可用配置）
        user-column: editor_username                  # 编辑器登录用户名列（查表匹配键）
        username-column: git_username                 # Git 账号列
        token-column: git_token                       # Git 令牌列（支持 enc:v1: 密文；无前缀按明文处理）
        password-column: web_password                 # Web 登录密码列（明文；为空则不启用数据库登录校验）
        enabled-column: enabled                       # 启用列（1 启用，0 禁用并回退默认用户 admin 配置）
        cache-ttl: 5m                                 # 凭证缓存有效期（默认 5m）
        # token-encrypt-key: ${GIT_SYNC_TOKEN_KEY:}   # 令牌解密密钥，建议用环境变量注入

    pre-push:                                         # 与 hooks/pre-push 钩子对接
      token: ${GIT_SYNC_PREPUSH_TOKEN:}               # 校验接口共享令牌（可选）
```

---

## 八、HTTP 接口一览

除 `/magic/git-sync/validate`（共享令牌或编辑器登录态）外，其余接口均复用编辑器登录态 `Magic-Token` 请求头。

| 接口 | 方法 | 说明 |
| --- | --- | --- |
| `/magic/git-sync` | POST | 拉取并重载；`?force=true` 强制加载跳过校验；状态：`UPDATED` / `NOT_CHANGED` / `VALIDATION_FAILED`(422) / `LOCKED`(429) / `DIRTY_LOCAL`(409) |
| `/magic/git-sync/status` | GET | 远端变更状态检测（前端轮询）；`?refresh=true` 跳过缓存 |
| `/magic/git-commit` | POST | 全量提交本地变更并推送（兼容旧版） |
| `/magic/git-sync/local-changes` | GET | 读取本地未提交的变更文件列表 |
| `/magic/git-sync/local-diff` | GET | 读取本地某变更文件相对 HEAD 的差异（参数 `path`） |
| `/magic/git-sync/commit-selected` | POST | 选择性提交（body：`{message, files}`） |
| `/magic/git-sync/credential/refresh` | POST | 刷新凭证缓存 |
| `/magic/git-sync/doc/tree` | GET | 导出文档可选接口树（含轻量校验标记） |
| `/magic/git-sync/doc/export` | POST | 导出 Markdown（body：`{ids, groupIds, prefix}`） |
| `/magic/git-sync/validate` | POST | pre-push 校验（body：`{files:[{path, script}]}`） |
| `/magic/git-sync/history` | GET | 提交历史列表（参数：`apiId` / `file` / `keyword` / `page` / `size`） |
| `/magic/git-sync/history/commit` | GET | 提交详情（参数：`id`，可选 `file`） |
| `/magic/git-sync/rollback` | POST | 代码回退（body：`{commitId, file?, message?}`）：带 `file` 回退单个 `.ms` 文件；省略 `file` 全量回退整个仓库 |

---

## 九、使用注意事项

1. **先拿测试仓库验证**：插件会执行真实的 commit / push / pull，建议先在独立测试仓库上走一遍流程，操作前确认分支与远端地址。
2. **本地克隆目录**：Git 存储模式下，服务端本地克隆目录由 `magic-api.resource.location` 决定，默认 Linux `/data/magic-api/`、Windows 当前盘符根目录 `\data\magic-api`（如 `D:\data\magic-api\`）。同一台机器部署多个服务时，必须为每个服务配置不同的 `magic-api.resource.location`（例如 `/data/magic-api-service-a`、`/data/magic-api-service-b`），并避免使用默认的 `data/magic-api` 目录，否则会共用或误用同一个本地克隆仓库；`magic-api.location` 不是有效配置键。`magic-api.git-sync.remote-url` 只校准本地仓库的 `origin` 远端地址，与本地目录无关。
3. **未提交修改的保护**：`auto-commit=false` 时保存只写服务器本地工作区；本地有未提交修改且远端有新提交时拉取会被拒绝（`DIRTY_LOCAL`），先提交或处理本地修改。多实例部署时各节点本地仓库相互独立。
4. **不执行 `git reset`**：拉取校验失败、冲突检测、历史回退等流程都不会执行 `git reset`，也不会直接覆盖本地或远端内容；历史回退通过生成新提交并推送实现，不改写已有历史。
5. **单文件回退与全量回退**：单文件回退只改写选中的 `.ms` 文件；全量回退会把整个仓库恢复到所选提交时的状态（之后新增的文件被删除、之后删除的文件被恢复），要求本地工作区干净，否则会被拒绝。
6. **回退后的刷新确认框**：选“立即刷新”会丢失当前页面未保存的修改；选“取消”后服务端接口已经是最新内容，稍后手动刷新页面即可。
7. **令牌安全**：私人令牌不要提交到 Git 仓库或发到群聊；建议用环境变量注入密钥 + 数据库凭证表 + `enc:v1:` 密文。密文必须由 `TokenCipher encrypt` 一次生成并整串入库，不能手工拼 `enc:v1:` 前缀，也不能对输出再次加密；更换密钥后旧密文全部失效，需要用新密钥重新加密。
8. **凭证缓存与 admin 默认用户**：修改凭证表后在“提交”弹窗点击“刷新凭证缓存”，或等待 `cache-ttl` 过期；数据库凭证启用时表中必须存在可用的 `admin` 配置，否则拉取/提交/状态检测提示“请先去配置用户”；admin 未配置的结果不缓存，配置入库后下次操作立即生效。
9. **硬编码账号与数据库凭证并存**：宿主登录拦截器里的硬编码账号可以保留（与凭证表 `web_password` 账号并存，均可登录），生产环境建议去掉默认密码或统一由凭证表管理 Web 登录密码与 Git 凭证（接入方式见 5.8.4）；`web_password` 为明文存储，注意数据库权限控制。
10. **pre-push 钩子为 fail-open**：服务端不可达时钩子只输出警告并允许推送；配置了 `pre-push.token` 时，钩子必须携带一致的 `X-Git-Sync-Token`。
11. **自动拉取默认关闭**：`auto-pull.enabled=true` 后与手动拉取共用互斥锁，合理设置 `interval`；`pull.lock-timeout` 超时返回“正在同步中，请稍候重试”。
12. **AI IDE 与 Web 协作**：用 Trae / Qoder 编辑仓库时，推送前先 `git pull`，尽量不要与 Web 编辑器同时修改同一个接口。

---

## 十、常见问题

### Q1：启动或操作时提示“请先去配置用户”

数据库凭证表 `magic_git_sync_credential` 中没有可用的默认用户 `admin` 配置。确认同时满足：

- `editor_username = 'admin'`（或 `credential.db.default-user` 指定的用户名）；
- `enabled = 1`；
- `git_username` 和 `git_token` 非空且有效（密文行需用正确的 `token-encrypt-key` 解密）。

按第 4.2 节 SQL 补齐记录后重启或直接重试（未命中 admin 的结果不缓存，配置后立即生效）。这是数据库凭证默认启用下的预期行为。

### Q2：点击“拉取”返回 409（DIRTY_LOCAL）

本地工作区有未提交修改，同时远端有新提交。为避免覆盖本地代码，插件拒绝拉取。先打开“提交”弹窗提交本地修改，或处理掉不需要的本地修改后再拉取。

### Q3：拉取失败并提示校验不通过（422）

弹窗会列出具体接口和原因（如语法错误、SQL 引用了不存在的表/字段）。修复脚本后重新拉取；如果确认问题可以接受且需要紧急生效，可点击“强制加载（跳过校验）”并二次确认。强制加载的脚本会直接生效且不会自动回滚。

### Q4：修改了凭证表但没生效

凭证查询默认缓存 5 分钟（`credential.db.cache-ttl`）。在“提交”弹窗点击“刷新凭证缓存”或等待缓存过期；Web 登录密码（`web_password`）校验不缓存，改表后下次登录立即生效。

### Q5：日志提示“令牌解密失败/回退默认用户 admin”

常见原因：

- `git_token` 写成了 `enc:v1:` 前缀 + 明文令牌；
- 对 `TokenCipher encrypt` 输出又做了一次加密；
- `token-encrypt-key` 未配置、与应用不一致或更换过密钥；
- 密文复制不完整。

处理方式：用 `TokenCipher encrypt` 重新生成一次，把整串输出完整写入 `git_token`，确认密钥一致，然后“刷新凭证缓存”。修复之前该用户会回退使用 admin 的 Git 配置。

### Q6：历史面板里为什么没有某个接口的回退按钮

单文件回退仅支持 `api/`、`function/`、`task/` 目录下的 `.ms` 文件；非脚本文件显示“不可回退”。另外接口重命名后，旧路径的历史需要切到“全部提交”视图查看。

### Q7：全量回退被拒绝

全量回退要求服务器本地工作区干净（无未提交修改）。先提交或处理掉本地修改后重试。全量回退会还原该提交之后的文件增删，影响范围较大，操作前仔细核对确认框内容。

### Q8：推送时 `Authentication failed` / `403` / `404`

- 核对 `git_username` 是否填了 Git 平台账号名、`git_token` 是否有效且未过期；
- Gitee 令牌至少勾选 `projects`；GitHub Fine-grained token 需要目标仓库的 Contents 为 `Read and write`；
- 确认该账号是仓库成员/协作者且分支未受保护；
- 私有仓库 404 通常是账号没有仓库权限，或令牌未授权该仓库。

### Q9：pre-push 钩子没有拦截

检查：

- 钩子是否放在正确仓库的 `.git/hooks/pre-push` 并加了可执行权限；
- `MAGIC_GIT_SYNC_URL` 从本地是否可访问；服务端不可达时钩子 fail-open，只警告不拦截；
- 服务端是否配置了 `pre-push.token`，钩子的 `MAGIC_GIT_SYNC_TOKEN` 是否一致；
- 钩子只校验分支推送中 `api/*.ms` 的新增/修改文件，且只有 error 会拦截、warning 放行。

### Q10：`auto-commit=true` 时提交弹窗里为什么还有文件

自动提交失败的残留修改，或之前以 `auto-commit=false` 运行时留下的本地修改，仍会出现在变更列表里，可以手动提交或选择性提交。

### Q11：Windows 上本地仓库在哪里？可以改目录吗

本地克隆目录由 `magic-api.resource.location` 决定，默认是 Linux `/data/magic-api/`、Windows 当前盘符根目录下的 `\data\magic-api`（如 `D:\data\magic-api\`）。

- 想改目录：配置 `magic-api.resource.location`（注意必须写在 `magic-api.resource` 下，`magic-api.location` 不是有效配置键）；
- 同一台机器部署多个 magic-api 服务时，每个服务要配置不同的 `magic-api.resource.location`，并且避免使用默认的 `data/magic-api` 目录，否则会共用或误用同一个本地克隆仓库；
- `magic-api.git-sync.remote-url` 是远端仓库地址校准项，不是本地目录，不会影响代码存在哪里。

### Q12：可以多实例部署吗

可以，但各节点的本地 Git 仓库相互独立，拉取/提交/互斥锁都只在单节点内生效；多实例场景需要共享同一个远端仓库，并了解各节点本地工作区状态互不同步。

---

## 十一、版本说明

### 2.0.0（当前版本）

- 统一配置前缀 `magic-api.git-sync.*`，引入依赖并配置 `resource.type=git` 后自动装配；
- 在官方 Git 存储基础上增加：保存冲突检测与三栏合并面板、选择性提交（含 diff 预览）、提交者身份归属（author 注入）、拉取前校验与强制加载、远端变更检测（拉取按钮变蓝）、定时自动拉取与互斥锁、Markdown 接口文档导出、基于 Git 提交的代码历史与回退（单文件 + 全量）、pre-push 校验钩子；
- 多人凭证统一为“数据库凭证表（个人用户 → 默认用户 admin）+ 关闭数据库凭证时回退全局账号”，`git_token` 支持明文与 `enc:v1:` 密文混用，同一张表支持维护 Web 登录密码 `web_password`；
- 提交说明只记录填写的备注（自动提交默认为“保存更新”，回退默认为“回退到提交 <短ID>”），不再拼接 `[magic-api]` 前缀、接口路径与作者信息；
- 历史回退支持单文件与全量两种模式，回退成功后弹出确认框询问是否立即刷新编辑器；
- 移除 yml 内嵌 `credentials` 列表配置。

### 1.x

- 初代 Git 同步版本：提供工具栏“拉取 / 提交”按钮、保存自动提交、yml 内嵌 `credentials` 列表等基础能力，相关能力在 2.0.0 中已由上述方案替代。

---

## 十二、参考资料

- 项目仓库：<https://github.com/dkone-sys/magic-api-git-sync-starter>
- magic-api 文档：<https://ssssssss.org/>
- 数据库凭证表建表与示例 SQL：仓库 `sql/magic_git_sync_credential.sql`
- Git 私人令牌获取说明：仓库 `docs/GIT_PRIVATE_TOKEN_GUIDE.md`
- pre-push 校验钩子：仓库 `hooks/pre-push`
- 测试说明：仓库 `docs/TESTING_GUIDE.md`

---

以上是接入和使用 `magic-api-git-sync-starter` 2.0 的完整记录，配置项较多时建议先按最小配置跑通，再按需打开冲突检测、自动拉取、pre-push 钩子等功能。文中的版本号、默认值和接口状态以 2.0.0 版本代码为准，后续升级请以仓库 README 为准。
