package com.purewo.cyberstream.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.util.UUID

private val Context.settingsStore by preferencesDataStore(
    name = "cyber_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

data class SettingsState(
    val apiBase: String = ServerAddress.DEFAULT,
    val skinId: String = "",
    val deviceId: String = "",
    /** 最近使用的下载归属，离线启动时据此显示下载。旧版本没有记录，为 null。 */
    val downloadOwner: String? = null,
)

/** 偏好持久化到 DataStore，内存快照供网络层同步读取。 */
class AppSettings(private val context: Context) {
    private val mutableState = MutableStateFlow(SettingsState())
    val state = mutableState.asStateFlow()

    suspend fun load() {
        val stored = context.settingsStore.data.first()
        val deviceId = stored[DEVICE_ID] ?: UUID.randomUUID().toString().also { save(DEVICE_ID, it) }
        mutableState.value = SettingsState(
            apiBase = stored[API_BASE]?.let { runCatching { ServerAddress.normalize(it) }.getOrNull() } ?: ServerAddress.DEFAULT,
            skinId = stored[SKIN].orEmpty(),
            deviceId = deviceId,
            downloadOwner = stored[DOWNLOAD_OWNER],
        )
    }

    suspend fun setApiBase(value: String) {
        mutableState.value = mutableState.value.copy(apiBase = value)
        save(API_BASE, value)
    }

    suspend fun setSkin(id: String) {
        mutableState.value = mutableState.value.copy(skinId = id)
        save(SKIN, id)
    }

    suspend fun setDownloadOwner(value: String) {
        mutableState.value = mutableState.value.copy(downloadOwner = value)
        save(DOWNLOAD_OWNER, value)
    }

    private suspend fun save(key: Preferences.Key<String>, value: String) {
        context.settingsStore.edit { it[key] = value }
    }

    private companion object {
        val API_BASE = stringPreferencesKey("api_base")
        val SKIN = stringPreferencesKey("skin")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val DOWNLOAD_OWNER = stringPreferencesKey("download_owner")
    }
}
