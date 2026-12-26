# 个人 MCP 密钥权限

`GET /api/v1/mcp/me` 返回 `scope_version: 1`、当前账号可选的 `available_scopes`，以及已有密钥的 `token.scopes` 和 `token.legacy`。未签发时 `token` 为 `null`。前端可用 `scope_version` 判断服务端是否支持按密钥限权。

`POST /api/v1/mcp/me/token` 传入 `scopes` 时，在一次请求中启用个人 MCP、签发密钥并保存所选权限。已有密钥调用此接口会轮换密钥并关闭旧连接。空数组签发无工具权限的密钥。重复、未知权限或错误字段类型返回 400，申请当前账号无权选择的权限返回 403。

```json
{"scopes":["catalog_read","history_sync"]}
```

| 权限 | 可调用的能力 |
| --- | --- |
| `catalog_read` | 按账号片库可见性浏览影片、剧集、资源和播放信息。 |
| `history_sync` | 读取、更新、删除或清空本人观看记录与进度。浏览结果中的个人进度也需要此权限。 |
| `subtitle_access` | 搜索和预览在线字幕，读取与修改本人字幕偏好。播放器返回的个人字幕偏好也需要此权限。 |
| `private_favorites` | 浏览和维护本人的私密收藏。授予时须先在当前浏览器会话解锁保险库。更换 PIN 后可先保存移除此权限，再解锁并重新授予。 |
| `resource_cleanup` | 多用户模式下可显式授予普通账号或管理员。通过 `resources_delete` 隐藏本人可见的资源索引。 |
| `resource_path_migrate` | 可显式授予账号。两个路径迁移工具逐资源检查源、目标和目录管理权。 |
| `library_manage` | 管理员显式授权。扫描片库、把影片加入或移出专辑、编辑和刮削元数据、管理共享字幕。新建和删除专辑、绑定目录不在此范围。 |
| `user_manage` | 多用户模式下由管理员显式授权。查询账号与片库可见性、更新其他账号的片库规则。 |

两个管理员权限分别授予。服务端在每次请求校验当前角色。账号模式下，管理员密钥的个人工具也按当前账号或本次目标账号的片库规则执行。单用户模式沿用本地观看和字幕设置，其中 `user_manage` 不可用。

管理员要跨账号管理观看记录或字幕偏好，密钥须同时具有 `user_manage` 和对应的 `history_sync` 或 `subtitle_access`。每次调用在 `arguments` 顶层传入一个启用账号的 `target_user_id`。跨账号请求写入审计，私密收藏始终只按密钥所属账号访问。

```json
{"name":"history_list","arguments":{"target_user_id":42}}
```

工具列表和调用使用同一套权限校验。个人密钥仅能调用所选范围内已登记的工具。停用个人 MCP 会关闭密钥的现有会话，再启用后需要重新初始化会话。站点关闭 MCP、关闭个人自助或停用账号仍会阻止个人密钥的相应请求。

## 旧密钥

升级前已签发的个人密钥可继续使用，状态标记为 `token.legacy: true`。兼容范围为片库浏览、本人历史和字幕功能。有旧保险库授权的密钥还保留本人私密收藏权限。首次保存有变动的权限时，将兼容范围转为明确授权。服务器原有的共享管理员 API 凭证继续使用其原有工具权限。

老客户端仍可先 `PATCH /api/v1/mcp/me` 启用，再以空请求或 `allow_vault` 签发。以旧格式轮换已明确授权的密钥时，沿用当前权限，传入 `allow_vault: false` 可移除私密收藏权限。增加权限须使用 `scopes`。

## 修改已有密钥权限

`GET /api/v1/mcp/me` 的 `token_scope_edit_supported` 为 `true` 时，账号面板可通过 `GET /api/v1/mcp/me/token/scopes` 读取当前密钥的可编辑权限。读取和保存均须本人登录 Cookie，禁用全站 MCP 或个人自助时返回 403。两种请求均不接受查询参数、共享管理员凭据或 MCP Bearer 密钥。

`PATCH /api/v1/mcp/me/token/scopes` 须带 `Content-Type: application/json`、`X-Cyber-MCP-Scopes: 1` 和可信浏览器 Origin。可信来源包括服务端同源、配置的公开服务源和明确列出的 CORS 源。请求体传入当前全部勾选项及读取时的版本。

```json
{"scopes":["catalog_read","library_manage","resource_path_migrate"],"revision":"<GET 返回的 revision>"}
```

读取和保存均返回 `data.scopes`、`data.available_scopes`、不透明的 `data.revision` 和 `data.personal_status`。响应使用 `Cache-Control: no-store`，仅提供权限和掩码状态。保存保留密钥、加密副本、签发时间和已有 MCP 会话。当前不可选的已存权限和历史未知权限由服务端保留，客户端只提交可选项。新增私密收藏必须先解锁保险库。撤去收藏会清除该密钥的保险库授权。

HTTP 409 / `40983` 表示编辑期间权限、当前密钥或可选范围已变化。重新 GET 后由用户确认保存。HTTP 403 / `40310` 表示权限超出当前角色范围，`40342` 表示须解锁保险库，`40385` 表示来源或请求头校验失败。本人无已签发密钥时返回 HTTP 404 / `40481`。

## 清理资源索引

`resources_delete` 接受单个 `resource_id` 或包含 1–100 个 UUID 的 `resource_ids`。两个参数只能传一个，账号和操作范围由服务器决定。缺少写权限的密钥在工具列表看不到此工具，直接调用会被拒绝。现有密钥可在权限面板勾选并保存 `resource_cleanup`。

## 小云资源路径迁移

资源路径迁移权限默认关闭。本人在 MCP 服务面板为原密钥勾选并保存 `resource_path_migrate` 后，用同一密钥对 CyberStream MCP 上游发起 `tools/list`，可看到 `resources_path_migrate` 和 `resources_path_prefix_migrate`。现有协议会话可继续使用，服务端在每次请求读取当前授权。撤权提交后的新调用即时被拒绝。

如果小云经服务中心接入，先确认小云配置指向同一 CyberStream 上游和原密钥。上游直接返回工具时，服务中心独立的工具白名单或发现缓存仍可能影响小云展示。先在服务中心刷新工具列表。客户端仅在初始化时发现工具，或既有会话已过期时，用原密钥重连。仓库只实现 CyberStream 上游，服务中心当前的配置、缓存行为和小云界面未在隔离环境中核实。

单条工具 `resources_path_migrate` 对应 `POST /api/v1/resources/path-migrate`。小云的调用参数如下，实际执行时可省略 `dry_run` 或传 `false`。

```json
{
  "name": "resources_path_migrate",
  "arguments": {
    "body": {
      "resource_id": "00000000-0000-4000-8000-000000000001",
      "new_path": "Films/示例影片.mkv",
      "dry_run": true
    }
  }
}
```

批量工具 `resources_path_prefix_migrate` 对应 `POST /api/v1/resources/path-prefix-migrate`。省略 `dry_run` 时预览。确认结果后，如需迁移，将同一请求的 `dry_run` 改为 `false`。

```json
{
  "name": "resources_path_prefix_migrate",
  "arguments": {
    "body": {
      "old_storage_source_id": 3,
      "old_prefix": "Incoming",
      "new_prefix": "Films",
      "storage_source_id": 7
    }
  }
}
```

REST 请求体与示例的 `arguments.body` 相同。路径相对各自的存储根目录。此例将源 3 的 `Incoming/Series/E01.mkv` 指向源 7 的 `Films/Series/E01.mkv`。省略 `storage_source_id` 时沿用原源。两端必须由同一账号所有，或同为无账号归属的全局源。普通账号只能在其已启用的自有片库授权目录内操作。管理员可管理自己的源和无账号归属的全局源。迁移必须保持动态片库归属集合一致。

`check_exists` 默认启用。目标文件缺失或存储驱动无法验证时，该条记为失败。显式传 `false` 仍会验证管理权、路径边界、片库归属和位置冲突。执行会重新检查计划，避免写入规划期间已发生变化的记录。批量结果包含 `matched`、`migratable`、`succeeded`、`failed` 和 `skipped`，逐条返回原位置、新位置、`status` 和 `reason`。可执行记录在同一事务提交。重复请求中已处于目标位置的条目会跳过，资源 ID 与绑定数据继续用于播放和进度同步。

```json
{"name":"resources_delete","arguments":{"resource_id":"00000000-0000-4000-8000-000000000001"}}
```

个人模式返回 `data.mode: "personal"`，成功项为 `hidden`，并计入 `data.hidden`。过滤按账号和资源 ID 持久保存。本人片库的资源、剧集及播放候选会同步更新，其他账号、后续新增资源、源文件、字幕和观看历史保留。不可见、已隐藏或不存在的资源统一返回 `not_found`。

管理员密钥具备 `library_manage` 时保留全站模式。保留原有共享管理员 API 凭证的全站能力。全站模式返回 `data.mode: "global"`，成功项为 `deleted`，并计入 `data.deleted`。全站清理移除共享资源索引及其字幕绑定，并解除历史记录对已删除索引的引用。两种模式都保留源文件和影片条目。

客户端应逐项检查 `data.results`。结果按输入顺序返回，单项失败保留其他成功项。同一批内的重复项返回 `duplicate`，格式无效返回 `invalid_id`。

SQLite 启动时会增量创建 `user_hidden_resources`。该表以账号 ID 和资源 ID 为联合主键，旧库初始没有个人隐藏记录。

## 重复复制密钥

账号模式下，`GET /api/v1/mcp/me` 的 `token_copy_supported` 表明服务端支持复制，`token.can_copy` 表明当前密钥可尝试复制。用户点击复制时，向 `POST /api/v1/mcp/me/token/copy` 发送本人登录 Cookie、`X-Cyber-MCP-Copy: 1` 和 JSON 空对象 `{}`。成功返回 `data.bearer_token` 和 `data.client_config`。复制保持原密钥、权限、启用状态和现有连接，响应禁止缓存。共享管理令牌、MCP 密钥和未登录的本地模式均无法取回。

跨源 PC/Web 客户端须把自身完整 Origin 配为 `CYBER_CORS_ORIGINS` 的字面值。复制请求允许服务端同源、配置的公开服务源以及明确列出的 CORS 源。通配符、正则来源或 MCP 客户端来源列表均不能授予复制权限。

停用后暂时无法复制，重新启用可继续复制同一把密钥。撤销会清除摘要和加密副本。升级会在 SQLite 中补充 `mcp_access.token_ciphertext`。原来只有摘要的密钥可继续连接，想启用复制时需由本人主动重新签发一次。旧密钥是否可复制以 `token.can_copy` 为准。

### 生产持久密钥

账号密钥在签发时用独立的 AES-GCM 密钥保存加密副本，MCP 连接仍按原摘要校验。生产部署设置 `CYBER_MCP_TOKEN_KEY_FILE` 指向服务可读、独立于数据库与发布目录的持久文件。通过现有安全配置流程生成 32 字节随机二进制内容。本配置值填写文件路径。POSIX 文件由服务账号持有并且仅该账号可访问，例如权限 `0600`。Windows 使用限制为服务账号的文件访问控制。多个后端进程或实例使用同一份密钥材料。

未配置时，首次签发账号密钥会在服务账号的持久配置目录生成密钥文件。默认位置在 Windows 的 `%LOCALAPPDATA%/CyberStream/mcp-token.key` 和 Linux 的 `~/.config/CyberStream/mcp-token.key`。Linux 默认目录须归服务账号所有，权限为 `0700`。将密钥文件与数据库分别保管和备份，升级或迁移后继续使用原密钥材料。

配置的文件不可读或格式错误时，签发返回 HTTP 503，现有密钥仍可连接。密钥文件丢失、更换或加密副本损坏后，经复制接口返回 HTTP 409 和业务码 `40982`。恢复原密钥文件可以恢复对应副本的可复制性。无法恢复时，用户可选择重新签发一次。
