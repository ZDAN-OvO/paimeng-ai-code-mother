# 使用 Argon2id 并逐步迁移旧密码哈希

现有账号使用 MD5 保存密码哈希。注册和改密改用 Argon2id，提高数据库泄露后批量猜测密码的成本。旧账号仍可用原密码登录，后端验证成功后用该次输入生成 Argon2id 哈希。用户再次登录时即可迁移，无需集中重置密码。

迁移期间登录端支持两种格式，旧哈希会保留到账号下次成功登录或改密。登录时升级哈希须确保当前凭据仍与验证时一致，避免并发改密后被旧密码覆盖。首次写入新格式后，回退版本仍须能验证 Argon2id，否则已迁移用户无法登录。

[OWASP 密码存储指南](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html#upgrading-legacy-hashes)
