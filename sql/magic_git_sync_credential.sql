-- ============================================================
-- magic-api-git-sync-starter 2.0.0
-- 数据库凭证表（编辑器登录用户 -> Git 个人账号 + magic-api Web 登录密码）
--
-- Git 凭证解析规则：
--   1. 优先查本表（按 editor_username 匹配），命中且 enabled=1 且账号/令牌有效时使用个人 Git 账号；
--   2. 未命中 / enabled=0 / 账号或令牌为空 / 解密失败 / 查询异常时，回退使用本表默认用户
--      （magic-api.git-sync.credential.db.default-user，默认 admin）的 Git 配置；
--   3. 本表必须存在可用的 admin 用户配置（editor_username='admin'、enabled=1、git_username/git_token 非空），
--      否则插件提示“请先去配置用户”并拒绝 Git 同步/提交/克隆；
--   4. 数据库凭证启用时不再读取 magic-api.resource.git.username/password；
--      仅 credential.db.enabled=false 时才回退全局账号 magic-api.resource.git；
--   5. 不再支持 yml 内嵌 credentials 列表。
--
-- Web 编辑器登录（CustomAuthorizationInterceptor，与内置硬编码账号并存）：
--   - 登录时先查本表：按 editor_username 匹配，enabled 为启用状态且 web_password 非空，
--     输入密码与 web_password（明文）一致则登录成功；
--   - 表未命中 / 密码为空 / enabled=0 / credential.db.enabled=false / 查询异常时，
--     继续按 CustomAuthorizationInterceptor 内置硬编码账号校验，两者记录的账号均可登录；
--   - web_password 为明文密码（不做加密/哈希，不支持 enc:v1: 前缀），默认 NULL；
--   - 登录校验不缓存，改表后下次登录立即生效（无需刷新凭证缓存/重启）；
--   - 仅需 Web 登录账号而无个人 Git 凭证时，git_username/git_token 可填空字符串 ''
--     （Git 凭证解析因值缺失回退默认用户 admin 的配置，不影响登录）。
--
-- 默认表名/列名可通过 magic-api.git-sync.credential.db.* 调整。
--
-- git_token 列的两种写法（同一张表内可混用，逐行按是否以 enc:v1: 开头自动识别）：
--   【明文】直接填 Git 私人令牌原文，不带任何前缀，例如 'abcdef0123456789...'
--          - 不需要配置 token-encrypt-key，未配置密钥时原样作为令牌使用
--            （首次使用会在日志中提示一次“未配置 token-encrypt-key，按明文处理”）；
--          - 即使配置了 token-encrypt-key 也不影响明文行（无前缀的值原样返回，不做解密）。
--   【密文】填 'enc:v1:...'，必须与 token-encrypt-key 配套使用：
--          - 必须配置 magic-api.git-sync.credential.db.token-encrypt-key，且与加密时使用的密钥一致；
--          - 必须由内置 TokenCipher encrypt 命令生成并整串写入，格式 'enc:v1:' + Base64(12字节IV+密文+16字节标签)，
--            长度至少 47 个字符；
--          - 未配置密钥或密钥不一致时该行解密失败，自动回退默认用户 admin 的配置并在日志中记录 WARN。
--
-- 配置本表时的注意事项：
--   1. 禁止手工写成 'enc:v1:' + 明文令牌：前缀是判定密文的唯一依据，
--      未配密钥时会报“令牌为加密存储但未配置解密密钥”，配了密钥会报“密文长度非法/解密失败”；
--   2. 明文令牌本身不能以 'enc:v1:' 开头（否则会被误当密文），前缀必须小写且完整；
--   3. 密钥是全局配置（只有一份），表内所有密文行必须用同一个密钥加密，不能按用户使用不同密钥；
--   4. 更换密钥后旧密文全部失效（AES-GCM 校验失败），需用新密钥对所有密文行重新加密并更新；
--   5. 密文写入前可用 TokenCipher decrypt 自检，能还原明文再入库；
--   6. 同一环境建议统一一种写法；混用时未配置密钥则密文行回退默认用户 admin 配置、明文行正常使用；
--   7. 新增/修改记录后，可在编辑器“提交”弹窗点击“刷新凭证缓存”（或等待 cache-ttl 过期、重启应用）生效；
--   8. 必须配置默认用户 admin（或 default-user 指定的用户）且 enabled=1、git_username/git_token 非空，
--      否则插件提示“请先去配置用户”（未配置前每次操作实时查库，配置后立即生效）。
-- ============================================================

CREATE TABLE IF NOT EXISTS `magic_git_sync_credential` (
  `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
  `editor_username` VARCHAR(64) NOT NULL COMMENT 'magic-api 编辑器登录用户名（匹配键）',
  `git_username` VARCHAR(128) NOT NULL COMMENT 'Git 账号（如 Gitee/GitHub 用户名）',
  `git_token` VARCHAR(512) NOT NULL COMMENT 'Git 私人令牌：明文原文，或 enc:v1:<TokenCipher生成的Base64密文>；两种可混用，禁止手工拼 enc:v1: 前缀',
  `web_password` VARCHAR(255) DEFAULT NULL COMMENT 'magic-api Web 登录密码（明文；为空则不能通过表登录，与内置硬编码账号并存）',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用：1 启用，0 禁用（禁用时 Git 凭证回退默认用户 admin 的配置、不可通过表登录）',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_editor` (`editor_username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='MagicAPI Git 编辑器用户凭证表';

-- ------------------------------------------------------------
-- 已有表升级（增加 Web 登录密码列）：
-- ALTER TABLE `magic_git_sync_credential`
--   ADD COLUMN `web_password` VARCHAR(255) DEFAULT NULL COMMENT 'magic-api Web 登录密码（明文；为空则不能通过表登录，与内置硬编码账号并存）' AFTER `git_token`;
-- ------------------------------------------------------------

-- ------------------------------------------------------------
-- 令牌加密（可选，与明文并存）：
--   1) 配置 magic-api.git-sync.credential.db.token-encrypt-key（如环境变量注入）；
--   2) 执行内置 TokenCipher 加密明文令牌，把整串输出写入 git_token 列：
--        java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher encrypt <明文令牌> <密钥>
--   3) 可用 decrypt 子命令校验（能还原明文再入库）：
--        java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher decrypt <enc:v1:密文> <密钥>
-- 不配置密钥、也不使用 enc:v1: 前缀时，git_token 按明文直接使用。
-- 同一明文每次加密结果不同（随机 IV），均可用同一密钥解开，属于正常现象。
-- 注意：encrypt 一次输出就是最终完整密文（已自动带 enc:v1: 前缀），整串入库即可；
--       不要再手工加前缀，也不要对输出结果再做第二次 encrypt。
-- ------------------------------------------------------------

-- ------------------------------------------------------------
-- 完整示例：同一张表中混用明文与密文（假设应用已配置 token-encrypt-key: my-secret-key）
--
-- ⓪ 必需（默认用户 admin）：未命中个人凭证时默认使用 admin 行的 Git 配置（克隆/启动拉取也使用），
--    必须入库且 enabled=1、git_username/git_token 非空，否则插件提示“请先去配置用户”
--    INSERT INTO `magic_git_sync_credential` (`editor_username`, `git_username`, `git_token`, `web_password`, `enabled`)
--    VALUES ('admin', 'admin_gitee', 'a1b2c3d4e5f609182736455463728190', 'Admin@1234', 1)
--    ON DUPLICATE KEY UPDATE
--      `git_username` = VALUES(`git_username`),
--      `git_token` = VALUES(`git_token`),
--      `web_password` = VALUES(`web_password`),
--      `enabled` = VALUES(`enabled`);
--
-- ① 明文写法（用户 alice）：git_token 直接填私人令牌原文，不加任何前缀、不需要加密
--    INSERT INTO `magic_git_sync_credential` (`editor_username`, `git_username`, `git_token`, `enabled`)
--    VALUES ('alice', 'alice_gitee', 'a1b2c3d4e5f609182736455463728190', 1)
--    ON DUPLICATE KEY UPDATE
--      `git_username` = VALUES(`git_username`),
--      `git_token` = VALUES(`git_token`),
--      `enabled` = VALUES(`enabled`);
--
-- ② 加密写法（用户 bob）：命令行执行一次 encrypt，把输出的整串密文写入
--    命令：
--      java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher encrypt b0b0c1c2d3e4f5061728394051627384 my-secret-key
--    输出（示意值，每次随机 IV 结果不同，以实际命令输出为准；长度至少 47）：
--      enc:v1:9xQ2vK7pLm3sT8wZ1rY4uI6oP0aS5dF7gH2jK9lM3nB6vC8xZ1qW4eR7tY0uI2oP5aS8dF9gH
--    可选自检（应还原出 b0b0c1c2d3e4f5061728394051627384）：
--      java -cp magic-api-git-sync-starter-2.0.0.jar com.magicapi.gitsync.TokenCipher decrypt <上面整串密文> my-secret-key
--    入库（整串粘贴命令行输出，不要手工加前缀、不要对输出再次 encrypt）：
--    INSERT INTO `magic_git_sync_credential` (`editor_username`, `git_username`, `git_token`, `enabled`)
--    VALUES ('bob', 'bob_gitee', 'enc:v1:9xQ2vK7p...（整串粘贴命令行输出）', 1)
--    ON DUPLICATE KEY UPDATE
--      `git_username` = VALUES(`git_username`),
--      `git_token` = VALUES(`git_token`),
--      `enabled` = VALUES(`enabled`);
--
-- ③ 同表混用后的解析结果：
--    - alice 行无前缀       -> 原样作为令牌使用（不需要密钥；配了密钥也不影响）
--    - bob   行 enc:v1: 开头 -> 用 my-secret-key 解密后使用
--    - 若删除 token-encrypt-key：alice 仍正常，bob 解密失败回退默认用户 admin 配置并记录 WARN
--    - 若密钥不一致：bob 报“令牌解密失败”并回退默认用户 admin 配置
--
-- ④ 补充说明：
--    - 命令中的 jar 路径按实际部署路径替换，加密用的插件版本需与应用运行时版本一致；
--    - 令牌或密钥含 ! $ 等特殊字符时，在 PowerShell/bash 中用单引号包裹参数；
--    - 密文只包含 Base64 字符（A-Z a-z 0-9 + / =）和 enc:v1: 前缀，不会出现单引号；
--    - 修改记录后：编辑器“提交”弹窗点“刷新凭证缓存”，或等待 cache-ttl（默认 5 分钟）过期/重启。
-- ------------------------------------------------------------

-- 示例：把误写成 'enc:v1:' + 明文 的旧数据去掉前缀，改回明文写法
-- UPDATE `magic_git_sync_credential` SET `git_token` = SUBSTRING(`git_token`, 8) WHERE `git_token` LIKE 'enc:v1:%';

-- 示例：为已有用户设置 Web 登录密码（明文，直接写密码原文；登录校验不缓存，下次登录即生效）
-- UPDATE `magic_git_sync_credential` SET `web_password` = 'Abc@1234' WHERE `editor_username` = 'alice';

-- 示例：新增一个只有 Web 登录密码、没有个人 Git 凭证的账号（git_username/git_token 填空字符串，Git 凭证回退默认用户 admin 的配置）
-- INSERT INTO `magic_git_sync_credential` (`editor_username`, `git_username`, `git_token`, `web_password`, `enabled`)
-- VALUES ('bob', '', '', 'Bob@1234', 1)
-- ON DUPLICATE KEY UPDATE
--   `web_password` = VALUES(`web_password`),
--   `enabled` = VALUES(`enabled`);

-- 示例：禁用某成员（Git 凭证回退默认用户 admin 的配置，且不可通过表登录；内置硬编码账号仍可登录）
-- UPDATE `magic_git_sync_credential` SET `enabled` = 0 WHERE `editor_username` = 'alice';
