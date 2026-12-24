package com.purewo.cyberstream.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** 专辑绑定的一个存储目录。 */
data class LibraryBinding(val id: String, val sourceName: String, val rootPath: String)

data class LibraryConfig(val name: String, val description: String, val bindings: List<LibraryBinding>)

data class StorageSource(val id: String, val name: String, val type: String?)

data class StorageFolder(val name: String, val path: String)

/** 专辑被修改后通知仍在返回栈中的页面刷新。 */
class LibraryChanges {
    private val mutableRevision = MutableStateFlow(0)
    val revision = mutableRevision.asStateFlow()
    private val mutableNames = MutableStateFlow(emptyMap<String, String>())

    /** 改名后的专辑，导航参数里仍是旧名称。 */
    val names = mutableNames.asStateFlow()

    fun changed() = mutableRevision.update { it + 1 }

    fun renamed(id: String, name: String) {
        mutableNames.update { it + (id to name) }
        changed()
    }

    fun clear() {
        mutableNames.value = emptyMap()
    }
}

object LibraryAdminParsers {
    fun config(json: JSONObject) = LibraryConfig(
        name = json.text("name").orEmpty(),
        description = json.text("description").orEmpty(),
        bindings = json.array("sources").objects().mapNotNull { item ->
            LibraryBinding(
                id = item.text("id") ?: return@mapNotNull null,
                sourceName = item.obj("source")?.text("name") ?: "挂载点 ${item.text("source_id").orEmpty()}",
                rootPath = displayPath(item.text("root_path")),
            )
        },
    )

    fun sources(items: JSONArray): List<StorageSource> = items.objects().mapNotNull { json ->
        val id = json.text("id") ?: return@mapNotNull null
        StorageSource(id, json.text("name") ?: "挂载点 $id", json.text("display_name") ?: json.text("type"))
    }

    fun folders(json: JSONObject): List<StorageFolder> = json.array("items").objects()
        .filter { it.text("type") == "dir" }
        .mapNotNull { item ->
            // 目录名可能带首尾空格，不能用会去空白的 text()。
            val path = item.value("path") as? String ?: return@mapNotNull null
            StorageFolder(item.value("name") as? String ?: path.substringAfterLast('/'), path)
        }

    /** 根目录显示为 /，其他目录统一以 / 开头。 */
    fun displayPath(path: String?): String = "/" + path.orEmpty().trim('/')
}

/** 后端管理接口的提示是英文，常见情况换成中文。 */
fun ApiResult.Fail.describeLibrary(fallback: String): String = when (code) {
    40003, 40006, 40008 -> "已有同名专辑，请换一个名称"
    40011 -> "这个目录已经添加过了"
    40012 -> "请先添加目录再扫描"
    40015, 50002 -> "目录读取失败，请检查挂载点是否可用"
    40310 -> "只有管理员可以管理专辑"
    40410 -> "专辑不存在，可能已被删除"
    42900 -> "正在进行其他扫描，请稍后再试"
    else -> describe(fallback)
}
