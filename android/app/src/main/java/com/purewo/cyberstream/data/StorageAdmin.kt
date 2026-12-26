package com.purewo.cyberstream.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** 挂载点的登录方式。Form 直接填写连接信息，其余由后端托管网盘登录。 */
enum class StorageLogin { Form, Qr, OAuth, Sms, Password }

enum class StorageKind(val type: String, val label: String, val login: StorageLogin, val app: String? = null) {
    Quark("quarktv", "夸克网盘 TV 版", StorageLogin.Qr, "夸克"),
    Uc("uctv", "UC 网盘 TV 版", StorageLogin.Qr, "UC"),
    Aliyun("aliyundrive", "阿里云盘", StorageLogin.Qr, "阿里云盘"),
    Baidu("baidunetdisk", "百度网盘", StorageLogin.OAuth),
    Pan115("115cloud", "115 网盘", StorageLogin.Qr, "115"),
    Tianyi("tianyicloud", "天翼云盘", StorageLogin.Qr, "天翼云盘"),
    Pan123("123pan", "123 网盘", StorageLogin.Password),
    Guangya("guangyapan", "光鸭云盘", StorageLogin.Sms),
    WebDav("webdav", "WebDAV", StorageLogin.Form),
    Smb("smb", "SMB 共享", StorageLogin.Form),
    AList("alist", "AList", StorageLogin.Form),
    OpenList("openlist", "OpenList", StorageLogin.Form),
    Ftp("ftp", "FTP", StorageLogin.Form),
    Local("local", "服务器本地目录", StorageLogin.Form);

    val managed get() = login != StorageLogin.Form

    companion object {
        fun of(type: String?) = entries.firstOrNull { it.type == type }
    }
}

enum class StorageField(
    val label: String, val hint: String? = null, val required: Boolean = false, val secret: Boolean = false, val number: Boolean = false,
) {
    Url("访问地址", "http://192.168.1.10:5005/dav", required = true),
    SiteUrl("访问地址", "http://192.168.1.10:5244", required = true),
    Host("主机名或 IP", "192.168.1.10", required = true),
    Share("共享名称", "例如 Media", required = true),
    Username("用户名"),
    Password("密码", secret = true),
    Token("令牌（可代替账号密码）", secret = true),
    Port("端口（可选）", "留空使用默认端口", number = true),
    LocalPath("服务器上的目录", "/mnt/media", required = true),
}

val StorageKind.fields: List<StorageField>
    get() = when (this) {
        StorageKind.WebDav -> listOf(StorageField.Url, StorageField.Username, StorageField.Password)
        StorageKind.Smb -> listOf(
            StorageField.Host, StorageField.Share, StorageField.Username, StorageField.Password, StorageField.Port,
        )
        StorageKind.AList, StorageKind.OpenList ->
            listOf(StorageField.SiteUrl, StorageField.Username, StorageField.Password, StorageField.Token)
        StorageKind.Ftp ->
            listOf(StorageField.Host, StorageField.Username, StorageField.Password, StorageField.Port)
        StorageKind.Local -> listOf(StorageField.LocalPath)
        else -> emptyList()
    }

/** 表单内容转为后端配置。problem 不为 null 时不能提交。 */
class StorageForm(val config: JSONObject? = null, val problem: String? = null)

fun StorageKind.form(values: Map<StorageField, String>): StorageForm {
    fields.firstOrNull { it.required && values[it].isNullOrBlank() }?.let { return StorageForm(problem = "请填写${it.label}") }
    val config = JSONObject()
    fields.forEach { field ->
        val value = values[field]?.let { if (field.secret) it else it.trim() }?.ifEmpty { null } ?: return@forEach
        when (field) {
            StorageField.Url -> {
                val url = value.toHttpUrlOrNull() ?: return StorageForm(problem = INVALID_URL)
                config.put("host", url.host).put("port", url.port).put("secure", url.isHttps)
                    .put("root", "/" + url.pathSegments.joinToString("/").trim('/'))
            }
            StorageField.SiteUrl -> {
                if (value.toHttpUrlOrNull() == null) return StorageForm(problem = INVALID_URL)
                config.put("base_url", value.trimEnd('/'))
            }
            StorageField.Port -> {
                val port = value.toIntOrNull()?.takeIf { it in 1..65535 } ?: return StorageForm(problem = "端口应为 1 到 65535 的数字")
                config.put("port", port)
            }
            StorageField.Host -> config.put("host", value)
            StorageField.Share -> config.put("share", value.trim('/', '\\'))
            StorageField.Username -> config.put("username", value)
            StorageField.Password -> config.put("password", value)
            StorageField.Token -> config.put("token", value)
            StorageField.LocalPath -> config.put("root_path", value)
        }
    }
    return StorageForm(config)
}

/** 把根目录下移到预览时选中的目录。预览返回的路径相对于原来的根目录。 */
fun StorageKind.rootedAt(config: JSONObject, path: String): JSONObject {
    val key = if (this == StorageKind.Local) "root_path" else "root"
    val child = path.trim('/')
    if (child.isEmpty()) return config
    return JSONObject(config.toString()).put(key, config.optString(key).trimEnd('/', '\\') + "/" + child)
}

private const val INVALID_URL = "访问地址需要以 http:// 或 https:// 开头"

/** 网盘登录的一次应答。start、restart、poll、verify 的结构一致。 */
data class StorageAuth(
    val sourceId: String?,
    val state: String?,
    val pending: String? = null,
    val qrImage: String? = null,
    val authorizationUrl: String? = null,
    /** 授权页显示授权码，需要用户填回。 */
    val needsCode: Boolean = false,
    val error: String? = null,
) {
    val ready get() = state == "ready"
}

object StorageAdminParsers {
    fun sources(items: JSONArray): List<StorageSource> = items.objects().mapNotNull { json ->
        val id = json.text("id") ?: return@mapNotNull null
        val kind = StorageKind.of(json.text("type"))
        val guards = json.obj("guards")
        StorageSource(
            id = id,
            name = json.text("name") ?: "资源库 $id",
            type = kind?.label ?: json.text("display_name") ?: json.text("type"),
            kind = kind,
            rootPath = json.text("root_path"),
            needsLogin = kind?.managed == true && json.obj("config")?.text("auth_state").let { it != null && it != "ready" },
            resources = json.obj("usage")?.int("resource_count") ?: 0,
            removable = guards?.flag("can_delete_directly") == true,
        )
    }

    /** 只列出服务器支持、并且本机知道如何填写的类型。 */
    fun kinds(items: JSONArray): List<StorageKind> {
        val supported = items.objects().mapNotNull { it.text("type") }.toSet()
        return StorageKind.entries.filter { it.type in supported }
    }

    fun auth(json: JSONObject) = StorageAuth(
        sourceId = json.obj("source")?.text("id"),
        state = json.text("auth_state"),
        pending = json.text("pending_reason"),
        qrImage = json.text("qr_code_data_url"),
        authorizationUrl = json.text("authorization_url"),
        needsCode = json.flag("requires_authorization_code") == true || json.text("callback_mode") == "oob",
        error = json.text("error_message"),
    )
}

fun ApiResult.Fail.describeStorage(fallback: String): String = when (code) {
    40015 -> "目录打不开，请检查地址、账号和目录"
    40060 -> "服务器没有启用网盘托管服务"
    40310 -> "服务器没有向当前账号开放这项操作"
    40402 -> "资源库不存在，可能已被移除"
    42900 -> "服务器正在扫描，请稍后再试"
    else -> describe(fallback)
}
