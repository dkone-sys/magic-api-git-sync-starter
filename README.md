# magic-api-git-sync-starter

> magic-api 的 Git 协作增强插件。在官方 Git 存储（`magic-api.resource.type=git`）之上，为团队提供可视化的拉取 / 提交、保存冲突解决、选择性提交、提交者归属、拉取前校验、代码历史与回退、接口文档导出和多人凭证管理。

- 适配版本：magic-api 2.2.2 / Java 8 / Spring Boot 2.3.x
- 开源协议：Apache License 2.0
- 项目地址：https://github.com/dkone-sys/magic-api-git-sync-starter

## 这个插件有什么用

| 能力 | 说明 |
| --- | --- |
| 一键拉取 / 提交 | 登录 Web 编辑器后，工具栏新增“提交、拉取、导出文档、历史”四个按钮，不用登录服务器敲 Git 命令。远端有新提交时，“拉取”按钮会自动变蓝并在悬停时提示新提交数与变更文件数。 |
| 保存冲突检测与解决 | 多人同时改同一个接口时，后保存的人不会被静默覆盖，而是弹出冲突面板：三栏对比（基线 / 我的修改 / 远端最新）+ 可编辑的合并结果。支持逐块选择“采用本地 / 采用远端 / 都保留 / 自由组合 / 采用基线”，也可以逐文件选择保留本地、放弃本地、应用合并结果。 |
| 选择性提交 | “提交”弹窗列出服务器本地未提交的变更文件（新增 / 修改 / 删除 / 冲突），可点击文件预览 diff，勾选要提交的文件后只提交并推送这些文件；未勾选的本地修改保留在工作区，不会丢失。 |
| 提交者身份归属 | 根据编辑器登录用户写入 Git 提交的 author，谁改的代码一目了然；提交说明只记录你填写的备注（自动提交无备注时默认“保存更新”），不再自动拼接接口路径、作者等信息。 |
| 拉取前校验 | 拉取到新提交后先做加载前校验（脚本语法、SQL 表/字段、入参校验、返回结构、SQL 拼接风险）。存在阻断级问题时拒绝加载并提示具体接口与原因，避免坏脚本上线；必要时可以“强制加载（跳过校验）”。 |
| 代码历史与回退 | “历史”面板按当前接口或全部提交查看 Git 提交记录与文件 diff；可把某个 `.ms` 文件回退到任意历史版本，或“全量回退”把整个仓库恢复到所选提交时的状态（两种回退都生成一条新提交并推送，不改写历史）。回退成功后服务端立即热加载，并询问是否立即刷新编辑器。 |
| 接口文档导出 | “导出文档”可选择分组 / 接口 / 路径前缀，一键导出 Markdown 接口文档；支持脚本注解 `@summary`、`@header`、`@param`、`@response`，密码、token、secret 等敏感字段自动脱敏。 |
| 多人凭证与 Web 登录 | 通过数据库凭证表按编辑器登录用户匹配个人 Git 账号和令牌，未命中时默认使用表中 `admin` 用户的 Git 配置（表中必须存在可用的 admin 配置，否则提示先去配置用户）；同一张表还可以维护 Web 编辑器登录密码，让登录账号、提交作者、推送凭证统一管理。 |
| 自动化与保护 | 支持服务器定时自动拉取（`auto-pull`）；拉取 / 提交 / 回退共用互斥锁；拉取前检测本地未提交修改，不覆盖本地代码；任何操作都不执行 `git reset`；可配合 `pre-push` 钩子在 push 前拦截坏脚本。 |

## 如何使用

### 1. 引入依赖

```xml
<dependency>
    <groupId>io.github.dkone-sys</groupId>
    <artifactId>magic-api-git-sync-starter</artifactId>
    <version>2.0.2</version>
</dependency>
```

### 2. 配置 `application.yml`

最少只需要三步：使用 Git 作为资源存储、引入编辑器注入脚本、开启插件；凭证默认使用数据库凭证表（需先建表并配置 `admin` 用户）。示例：

```yaml
magic-api:
  # 1) 注入工具栏按钮（提交 / 拉取 / 导出文档 / 历史），必配
  editor-config: classpath:magic-git-sync-editor.js

  # 2) 使用 Git 作为资源存储（插件基于官方 Git 存储增强，必配）
  resource:
    type: git
    git:
      url: https://gitee.com/your/repo.git
      branch: master
      # 凭证统一使用数据库凭证表（默认开启）：默认取表中 editor_username='admin' 的 Git 配置，
      # 表中必须存在可用的 admin 用户，否则插件提示“请先去配置用户”；
      # 仅当 credential.db.enabled=false 时才在此填写 username / password
      # username: global_git_user
      # password: global_password_or_token

  # 3) 插件配置（其余参数均有默认值，完整注释见下方“配置参数”）
  git-sync:
    enabled: true
    auto-commit: false   # 默认 true：保存即自动提交推送；false：保存只写本地，由“提交”按钮选择性提交
    credential:
      db:
        enabled: true
        default-user: admin  # 默认 Git 用户（凭证表中必须存在该用户的 Git 配置）
```

> 凭证表建表与 admin 用户初始化 SQL 见 [`sql/magic_git_sync_credential.sql`](sql/magic_git_sync_credential.sql)；未配置可用的 admin 用户时，拉取/提交/状态检测会提示“请先去配置用户”。

### 3. 启动并打开编辑器

启动应用后打开 magic-api Web 编辑器（地址通常为 `http://<host>:<port>/<context-path>/magic/web/index.html`），登录后工具栏右侧就会出现“提交、拉取、导出文档、历史”按钮。

### 4. 数据库凭证表（默认启用，必须配置 admin 用户）

多人协作时，执行 [`sql/magic_git_sync_credential.sql`](sql/magic_git_sync_credential.sql) 建表，并在凭证表中维护每位成员的 Web 登录密码（`web_password`）与个人 Git 账号 / 令牌（`git_username` / `git_token`）。

- 插件默认已开启 `credential.db.enabled`：表中必须存在 `editor_username='admin'` 且 `enabled=1`、`git_username/git_token` 非空的记录；未命中个人凭证、未登录、克隆仓库、启动拉取、定时拉取等场景都默认使用 admin 的 Git 配置。
- 若表中不存在可用的 admin 配置，插件在拉取 / 提交 / 状态检测等操作时提示“请先去配置用户”，不再读取 `magic-api.resource.git.username/password`。
- 默认用户可通过 `magic-api.git-sync.credential.db.default-user` 调整（默认 `admin`）；关闭 `credential.db.enabled=false` 后才改用 `magic-api.resource.git` 全局账号。

> `web_password` 需要由宿主登录拦截器通过插件的 `CredentialService.verifyWebPassword()` 校验，完整接入步骤与代码示例见下方“Web 编辑器登录接入（CustomAuthorizationInterceptor）”小节。硬编码账号可以保留（与凭证表账号并存，两者均可登录），生产环境建议不要保留默认密码。

## 使用说明

### 工具栏按钮

- **拉取**：从远端拉取最新代码并重新加载接口。远端有新提交时按钮变蓝；存在校验问题时弹窗列出具体接口与原因，可选择“强制加载（跳过校验）”；本地有未提交修改且远端也有新提交时会拒绝拉取，避免覆盖本地代码。
- **提交**：打开选择性提交弹窗，勾选要提交的文件、点击文件预览 diff、填写提交说明后提交并推送；未勾选的本地修改保持不变。弹窗内还提供“刷新凭证缓存”按钮。
- **导出文档**：面板为与编辑器原生导出弹窗一致的可折叠分组/接口树（根节点“接口”，分组可展开/折叠），支持空格分隔多关键词模糊搜索，勾选支持父子三态联动；不选则导出全部接口。
- **历史**：支持“当前接口 / 全部提交”两种视图，可按提交说明、作者、提交 ID 筛选并查看 diff；选中提交后可“全量回退到此版本”（整个仓库恢复到该提交状态），再选中某个 `.ms` 文件后可“回退到此版本”（仅该文件）。回退成功后会弹出确认框询问是否立即刷新编辑器：点“确定”立即刷新并恢复已打开的标签页（会丢失当前页面未保存的修改）；点“取消”不刷新并提示稍后手动刷新。

### 保存冲突检测

打开接口时编辑器会记录基线版本，保存时若发现远端已有他人提交，会拒绝本次保存并弹出冲突面板：

1. 左侧为冲突文件列表，多个文件先后冲突时会排队，可逐个切换处理；
2. 右侧上方是三栏对比（基线 / 我的修改 / 远端最新），下方是可手工编辑的合并结果区；两侧不重叠的改动会自动三方合并；
3. 每个文件有三种处理方式：**保留我的修改并覆盖**（二次确认）、**放弃我的修改，加载最新**（二次确认）、**应用合并结果并保存**；
4. 全部处理完成后自动刷新编辑器并恢复相关标签页。

### 数据库凭证表

建表 SQL 见 [`sql/magic_git_sync_credential.sql`](sql/magic_git_sync_credential.sql)，核心字段：`editor_username`（编辑器登录名）、`git_username`、`git_token`、`web_password`、`enabled`。

- **查找规则**：按编辑器登录用户名查表 → 命中且 `enabled=1` 且 Git 凭证有效时使用个人 Git 账号；未命中 / 禁用 / 无效时默认使用表中 `admin`（`default-user`）的 Git 配置；`admin` 也不可用时提示“请先去配置用户”。仅当 `credential.db.enabled=false` 时回退 `magic-api.resource.git` 全局账号。
- **令牌明文 / 密文**：`git_token` 不带前缀按明文使用；以 `enc:v1:` 开头按密文解密，同一张表可以混用。密文由命令生成，**一次命令的输出（自带 `enc:v1:` 前缀）整串粘贴入库即可**：

  ```bash
  java -cp magic-api-git-sync-starter-2.0.2.jar com.magicapi.gitsync.TokenCipher encrypt <明文令牌> <密钥>
  ```

  不要手工给明文令牌加 `enc:v1:` 前缀，也不要把命令输出再做一次加密。解密密钥配置在 `credential.db.token-encrypt-key`，建议用环境变量注入；未配置密钥时明文行照常可用，密文行会解密失败并回退默认用户 admin 的配置。
- **生效方式**：修改凭证表后无需重启，在“提交”弹窗点击“刷新凭证缓存”，或等待 `cache-ttl`（默认 5 分钟）过期。
- **Web 登录密码**：`web_password` 为明文存储，仅用于 Web 编辑器登录校验，请控制好数据库访问权限。

### Web 编辑器登录接入（CustomAuthorizationInterceptor）

凭证表的 `web_password` 列需要由宿主自己的 `AuthorizationInterceptor` 调用插件的 `CredentialService.verifyWebPassword(username, password)` 才会参与登录校验，插件不会自动替换宿主已有的登录拦截器。

**前提条件**

- 插件已启用（`magic-api.git-sync.enabled=true`，默认开启）：`CredentialService` 由插件自动装配（`@ConditionalOnMissingBean`），无需手动注册 Bean；`magic-api.git-sync.enabled=false` 时该 Bean 不存在，`ObjectProvider.getIfAvailable()` 返回 `null`。
- 数据库凭证表已启用（`credential.db.enabled=true`）且表中有 `web_password` 列（旧表升级执行 `sql/magic_git_sync_credential.sql` 里的 `ALTER TABLE` 语句）。
- 宿主项目中已配置 `DataSource`（`CredentialService` 通过它查询凭证表，未配置 DataSource 时登录校验直接返回 `false`）。

**接入步骤**

1. 在 `AuthorizationInterceptor` 实现类中通过 `ObjectProvider<CredentialService>` 注入（不要直接注入 `CredentialService`，这样插件未启用或未装配时不会影响应用启动）；
2. `login(username, password)`：先调用 `credentialService.verifyWebPassword(username, password)`，返回 `true` 时创建 `MagicUser` 并保存登录令牌（token -> user 映射）；返回 `false` 时继续校验内置硬编码账号（两者并存，均可登录）或其它原有登录方式；
3. `requireLogin()` 返回 `true` 开启编辑器登录校验；`getUserByToken(token)` 按 token 返回用户，找不到抛 `MagicLoginException`；`logout(token)` 清理 token 映射，避免已失效 token 长期占用内存；
4. 登录返回的 `MagicUser.username` 要与凭证表的 `editor_username` 一致：后续 Git 凭证查找（`editor_username` 匹配）与提交 author 注入都取这个用户名。

**代码示例**（`CustomAuthorizationInterceptor`，已做脱敏处理）：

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
- `web_password` 为明文存储、不做加密/哈希，请控制好数据库访问权限；
- 只需要 Web 登录账号、不需要个人 Git 凭证时，`git_username` / `git_token` 填空字符串 `''` 即可（Git 凭证回退默认用户 admin 的配置）。

**硬编码账号说明**：可以继续使用硬编码账号，它与凭证表账号并存、均可登录；不需要时删掉示例里的 `hardcodedUsers`、静态块和 `login()` 第 2 步，统一由凭证表管理 Web 登录密码、Git 推送凭证与提交作者即可；生产环境建议不要保留默认密码。

### pre-push 校验钩子（可选）

[`hooks/pre-push`](hooks/pre-push) 会在 `git push` 前把本次推送中 `api/*.ms` 的新增 / 修改文件发送到服务端校验，存在 error 时拒绝 push；服务端不可达时默认允许推送（fail-open）。安装到本地克隆仓库：

```bash
cp hooks/pre-push <本地克隆仓库>/.git/hooks/pre-push
chmod +x <本地克隆仓库>/.git/hooks/pre-push
```

在钩子顶部或环境变量中配置校验接口地址与令牌（令牌需与 `magic-api.git-sync.pre-push.token` 一致；服务端未配置令牌时回退编辑器登录态校验）：

```bash
MAGIC_GIT_SYNC_URL=http://127.0.0.1:9980/demo01/magic/git-sync/validate
MAGIC_GIT_SYNC_TOKEN=<与 magic-api.git-sync.pre-push.token 一致>
```

## 隐藏用法：用 Trae / Qoder 写 magic-api 代码，刷新 Web 直接使用

Git 存储模式下，magic-api 里的每个接口、函数、任务本质上就是 Git 仓库里的一个 `.ms` 文件（分别放在 `api/`、`function/`、`task/` 目录下，一个接口一个文件）。也就是说，**浏览器编辑器里编辑的代码和 Git 仓库里的文件是同一份代码**，你完全可以把写代码的工作搬到 Trae、Qoder 这类 AI IDE 里，不需要再在网页里复制粘贴。

### 操作流程

1. 用 Trae / Qoder 打开（克隆）magic-api 使用的 Git 仓库，地址与 `magic-api.resource.git.url` 相同。
2. 直接修改已有的 `.ms` 文件，或在对应目录下新增 `.ms` 文件，让 AI 帮你编写 / 优化脚本。
3. 在 AI IDE 中正常 `git add`、`git commit`、`git push` 推送到远端。
4. 回到 magic-api Web 编辑器触发重新加载：
   - 点击工具栏的“拉取”按钮（远端有新提交时按钮变蓝），服务端会拉取、校验并重新加载接口；
   - 或者开启 `magic-api.git-sync.auto-pull.enabled=true`，服务端会按间隔自动拉取并重新加载；
   - 如果 AI IDE 打开的就是服务器上的本地克隆目录（Linux 默认 `/data/magic-api/`，Windows 默认 `D:\data\magic-api\`），提交推送后同样在 Web 点一次“拉取”或等待自动拉取，让服务端内存刷新到最新提交。
5. 刷新浏览器页面，新接口 / 修改后的接口直接可用，全程无需在 Web 编辑器里复制粘贴代码。

### `.ms` 文件格式

`.ms` 文件由两部分组成：前面是接口元数据的 JSON，中间是一行至少 8 个 `=` 的分隔线，后面是 magic-script 脚本正文。例如：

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

### 小提示

- **只改脚本更省心**：已有接口只需改分隔线以下的脚本正文；新增接口建议先在 Web 编辑器里创建“骨架”（自动生成正确的 `id`、`groupId` 等元数据），再交给 Trae / Qoder 完善脚本，避免手写元数据出错。
- **提交前先拉取**：AI IDE 与 Web 编辑器可能同时在改同一个仓库，推送前先 `git pull`，遇到冲突按 Git 常规方式解决。
- **避免两端同时改同一接口**：Web 编辑器保存的修改最终也会写入同一套 Git 文件（`auto-commit=false` 时暂存在服务器本地工作区），两边同时改同一接口容易产生冲突。
- **坏脚本会被拦下**：通过 AI IDE 推送的代码同样会经过“拉取前校验”（以及可选的 pre-push 钩子），脚本有语法错误或引用了不存在的表 / 字段时，Web 拉取会提示具体原因且不会加载。

## 配置参数

所有插件配置统一使用前缀 `magic-api.git-sync`。下面是带注释的完整配置示例（括号内为默认值，按需保留 / 删除即可）：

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
      mode: reject-with-diff                          # 冲突处理模式，仅支持 reject-with-diff（默认，拒绝保存并返回差异供三栏对比）

    author-inject:                                    # 提交者身份归属
      enabled: true                                   # 是否将编辑器登录用户写入提交 author（默认 true；提交说明只记录填写的备注，不自动拼接署名）
      default-author: unknown                         # 未登录 / 取不到用户时的默认作者标识（默认 unknown）

    preload-check:                                    # 拉取后、加载前校验
      enabled: true                                   # 是否校验语法 / SQL 表字段 / 入参 / 返回结构（默认 true）
      force-load-enabled: true                        # 校验不通过时是否允许“强制加载（跳过校验）”（默认 true）

    pull:
      lock-timeout: 30s                               # 拉取 / 提交 / 回退互斥锁最长等待时间，超时提示“正在同步中”（默认 30s）

    export:
      format: md                                      # 导出文档格式，当前仅支持 md（默认 md）

    auto-pull:                                        # 服务器侧定时自动拉取
      enabled: false                                  # 是否开启（默认 false）
      interval: 5m                                    # 自动拉取间隔，支持 s / m / h（默认 5m）

    status-check:                                     # 远端变更检测（有新提交时“拉取”按钮变蓝）
      enabled: true                                   # 是否开启（默认 true）
      interval: 20s                                   # 前端轮询间隔，后端限制在 5s ~ 300s（默认 20s）
      fetch-cache: 5s                                 # 后端 git fetch 结果短缓存，避免多标签页重复探测（默认 5s）

    credential:                                       # 多人凭证
      db:
        enabled: true                                 # 是否启用数据库凭证表（默认 true；关闭后统一使用全局 resource.git 账号）
        table: magic_git_sync_credential              # 凭证表名（默认 magic_git_sync_credential）
        default-user: admin                           # 默认 Git 用户（默认 admin；未命中/禁用/无效时回退该用户在表中的 Git 配置；表中必须存在可用配置，否则提示“请先去配置用户”）
        user-column: editor_username                  # 编辑器登录用户名列（查表匹配键）
        username-column: git_username                 # Git 账号列
        token-column: git_token                       # Git 令牌列（支持 enc:v1: 密文；无前缀按明文处理）
        password-column: web_password                 # Web 登录密码列（明文；为空则不启用数据库登录校验）
        enabled-column: enabled                       # 启用列（1 启用，0 禁用并回退默认用户 admin 配置）
        cache-ttl: 5m                                 # 凭证缓存有效期（默认 5m）
        # token-encrypt-key: ${GIT_SYNC_TOKEN_KEY:}   # 令牌解密密钥，建议用环境变量注入；未配置时密文行解密失败并回退默认用户 admin 配置

    pre-push:                                         # 与 hooks/pre-push 钩子对接
      token: ${GIT_SYNC_PREPUSH_TOKEN:}               # 校验接口共享令牌（可选）；配置后钩子需在 X-Git-Sync-Token 请求头携带相同值
```

## 注意事项

1. **不要在重要仓库上直接试玩**：插件会执行真实的 commit / push / pull，请先使用独立的测试仓库验证；建议每次操作前确认分支与远端地址。
2. **本地克隆目录**：Git 存储模式下，服务端本地克隆目录由 `magic-api.resource.location` 决定，默认 Linux `/data/magic-api/`、Windows 当前盘符根目录 `\data\magic-api`（如 `D:\data\magic-api\`）。同一台机器部署多个服务时，必须为每个服务配置不同的 `magic-api.resource.location`（例如 `/data/magic-api-service-a`、`/data/magic-api-service-b`），并避免使用默认的 `data/magic-api` 目录，否则会共用或误用同一个本地克隆仓库；`magic-api.location` 不是有效配置键。`magic-api.git-sync.remote-url` 只校准本地仓库的 `origin` 远端地址，与本地目录无关。
3. **未提交修改的保护**：`auto-commit=false` 时保存只写服务器本地工作区；本地有未提交修改且远端有新提交时拉取会被拒绝（`DIRTY_LOCAL`），请先提交或处理本地修改。多实例部署时各节点本地仓库相互独立。
4. **不自动回滚**：拉取校验失败、冲突检测、历史回退等流程都不会执行 `git reset`，也不会静默覆盖本地或远端内容；历史回退通过生成新提交并推送实现，不改写已有历史。
5. **全量回退与单文件回退**：单文件回退只改写选中的 `.ms` 文件；全量回退会把整个仓库恢复到所选提交时的状态（该提交之后新增的文件被删除、之后删除的文件被恢复），要求本地工作区干净（无未提交修改），否则会被拒绝。
6. **回退后的刷新确认框**：选择“立即刷新”会丢失当前页面中未保存的修改；选择“取消”后服务端接口已经是最新内容，稍后手动刷新页面即可。
7. **令牌安全**：私人令牌不要提交到 Git 仓库或发到群聊；优先使用环境变量注入密钥 + 数据库凭证表 + `enc:v1:` 密文存储。密文必须由 `TokenCipher encrypt` 一次生成并整串入库，**不能手工拼 `enc:v1:` 前缀，也不能对输出再次加密**；更换密钥后旧密文会全部失效，需要用新密钥重新加密。
8. **凭证缓存与 admin 默认用户**：修改凭证表数据后记得在“提交”弹窗点击“刷新凭证缓存”，或等待 `cache-ttl` 过期，否则可能仍使用旧凭证。数据库凭证启用时表中必须存在可用的 `admin` 用户配置（`editor_username='admin'`、`enabled=1`、`git_username/git_token` 非空），否则拉取/提交/状态检测会提示“请先去配置用户”；admin 未配置的结果不缓存，配置入库后下次操作立即生效。
9. **硬编码账号与数据库凭证并存**：宿主 `CustomAuthorizationInterceptor` 中的硬编码账号可以保留（与凭证表 `web_password` 账号并存，均可登录），生产环境建议去掉默认密码或统一由凭证表管理 Web 登录密码与 Git 凭证（接入方式见“Web 编辑器登录接入（CustomAuthorizationInterceptor）”小节）；`web_password` 为明文存储，请做好数据库权限控制。
10. **pre-push 钩子是 fail-open 的**：服务端不可达时钩子只会输出警告并允许推送，不会阻断；如果配置了 `pre-push.token`，钩子必须携带一致的 `X-Git-Sync-Token`，否则校验不通过。
11. **自动拉取默认关闭**：`auto-pull.enabled=true` 后会与手动拉取共用互斥锁，请合理设置 `interval`；`pull.lock-timeout` 超时会返回“正在同步中，请稍候重试”。
12. **AI IDE 与 Web 协作**：使用 Trae / Qoder 编辑仓库时，推送前先 `git pull`，并尽量避免与 Web 编辑器同时修改同一个接口。

## 版本说明

### 2.0.2（当前版本）

- 提交弹窗改为平铺列表并显示类型徽标（接口 / 函数 / 任务 / 分组 / 其他），默认勾选当前账号修改的文件（按 `updateBy` 归属，为空回退 `createBy`）；
- 提交与导出弹窗支持按时间范围自动勾选默认 7 天内修改的文件，时间范围可调整；
- 多文件冲突时，双边修改被自动合并的文件也会进入冲突面板要求确认，后端强制校验全部冲突与待确认文件都已给出解决方案，避免只处理一个冲突就提交；
- 解决冲突后的提交行为对齐 IDEA 推送被拒时的更新方式：本地仅比远端多一个未推送提交时，将其重放到远端之上（保留原提交作者、作者时间与提交说明）只生成一条提交；本地存在多条未推送提交时生成标准合并提交 `Merge remote-tracking branch 'origin/<branch>'`；
- 修复保存冲突误报（版本哈希 EOL 归一化、函数实体字段一致性）及同一文件远端更新 + 本地未提交修改时冲突无法解决的问题。

### 2.0.0

- 统一配置前缀为 `magic-api.git-sync.*`，引入依赖并配置 `resource.type=git` 后自动装配；
- 在官方 Git 存储基础上新增：保存冲突检测与三栏合并面板、选择性提交（含 diff 预览）、提交者身份归属（author 注入）、拉取前校验与强制加载、远端变更检测（拉取按钮变蓝）、定时自动拉取与互斥锁、Markdown 接口文档导出、基于 Git 提交的代码历史与回退（支持单文件回退与全量回退）、pre-push 校验钩子；
- 多人凭证统一为“数据库凭证表（个人用户 → 默认用户 admin）+ 关闭数据库凭证时回退全局账号”，`git_token` 支持明文与 `enc:v1:` 密文混用，同一张表支持维护 Web 登录密码 `web_password`（宿主 `AuthorizationInterceptor` 调用 `CredentialService.verifyWebPassword()` 接入校验）；
- 提交说明只记录用户填写的备注（自动提交默认为“保存更新”，回退默认为“回退到提交 <短ID>”），不再自动拼接 `[magic-api]` 前缀、接口路径与作者信息；提交者身份只写入 Git author；
- 历史回退支持单文件回退与全量回退（整个仓库恢复到所选提交状态），回退成功后弹出确认框询问是否立即刷新编辑器（确定即刷新并恢复标签页，取消则提示稍后手动刷新）；
- 移除 yml 内嵌 `credentials` 列表配置。

### 1.x

- 初代 Git 同步版本：提供工具栏“拉取 / 提交”按钮、保存自动提交、yml 内嵌 `credentials` 列表等基础能力，相关能力在 2.0.0 中已由上述方案替代。

## 相关文档

- [测试说明与测试物料清单](docs/TESTING_GUIDE.md)（测试范围、物料准备、全部用例与准出标准）
- [Git 私人令牌（Personal Access Token）获取教程](docs/GIT_PRIVATE_TOKEN_GUIDE.md)（Gitee / GitHub 令牌获取、使用与常见问题）
- [数据库凭证表建表 SQL](sql/magic_git_sync_credential.sql)
- [pre-push 校验钩子](hooks/pre-push)

<details>
<summary>附录：HTTP 接口一览（供调试 / 集成）</summary>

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
| `/magic/git-sync/doc/tree` | GET | 导出文档可选接口树（仅接口与分组，不做脚本校验） |
| `/magic/git-sync/doc/export` | POST | 导出 Markdown（body：`{ids, groupIds, prefix}`） |
| `/magic/git-sync/validate` | POST | pre-push 校验（body：`{files:[{path, script}]}`） |
| `/magic/git-sync/history` | GET | 提交历史列表（参数：`apiId` / `file` / `keyword` / `page` / `size`） |
| `/magic/git-sync/history/commit` | GET | 提交详情（参数：`id`，可选 `file`） |
| `/magic/git-sync/rollback` | POST | 代码回退（body：`{commitId, file?, message?}`）：带 `file` 回退单个 `.ms` 文件；省略 `file` 全量回退整个仓库；均生成新回退提交并推送 |

</details>
