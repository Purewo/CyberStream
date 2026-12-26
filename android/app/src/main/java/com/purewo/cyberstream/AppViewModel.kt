package com.purewo.cyberstream

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.AuthStatus
import com.purewo.cyberstream.data.ServerAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface Gate {
    data object Checking : Gate
    data class Failed(val message: String) : Gate
    data object Login : Gate

    /** sessionKey 变化时主界面重建，避免残留上一个账号的数据。 */
    data class Ready(val auth: AuthStatus, val sessionKey: String) : Gate
}

data class LoginState(val busy: Boolean = false, val error: String? = null, val retryAfterSec: Int = 0)

class AppViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableGate = MutableStateFlow<Gate>(Gate.Checking)
    val gate = mutableGate.asStateFlow()
    private val mutableLogin = MutableStateFlow(LoginState())
    val login = mutableLogin.asStateFlow()
    private var epoch = 0
    private var probe = 0
    private var rechecking = false

    val ticketRequired get() = (gate.value as? Gate.Ready)?.auth?.userManagementEnabled != false

    init {
        viewModelScope.launch {
            container.settings.load()
            container.restoreDownloads()
            check()
        }
        viewModelScope.launch { container.unauthorized.collect { recheck() } }
    }

    fun retry() {
        viewModelScope.launch { check() }
    }

    private suspend fun check() {
        val current = ++probe
        mutableGate.value = Gate.Checking
        val result = container.api.authStatus()
        if (current != probe) return
        when (result) {
            is ApiResult.Ok -> admit(result.data, resumed = true)
            is ApiResult.Fail -> mutableGate.value = Gate.Failed(result.describe("无法确认登录状态"))
        }
    }

    private fun admit(auth: AuthStatus, resumed: Boolean) {
        if (auth.needsLogin) {
            mutableGate.value = Gate.Login
            return
        }
        mutableLogin.value = LoginState()
        mutableGate.value = Gate.Ready(auth, "${++epoch}:${auth.userId}")
        container.signedIn(auth, resumed)
        viewModelScope.launch { container.history.refresh() }
    }

    /** 某个接口返回 401 时确认会话是否真的失效，期间不打断当前界面。 */
    fun recheck() {
        if (rechecking || gate.value !is Gate.Ready) return
        rechecking = true
        viewModelScope.launch {
            try {
                val auth = (container.api.authStatus() as? ApiResult.Ok)?.data
                if (auth?.needsLogin == true && gate.value is Gate.Ready) {
                    container.resetPersonalData(clearCookies = true)
                    container.messages.tryEmit("登录已失效，请重新登录")
                    mutableGate.value = Gate.Login
                }
            } finally {
                rechecking = false
            }
        }
    }

    fun submitLogin(username: String, password: String) {
        val state = mutableLogin.value
        if (state.busy || state.retryAfterSec > 0) return
        if (username.isBlank() || password.isEmpty()) {
            mutableLogin.value = LoginState(error = "请输入用户名和密码")
            return
        }
        mutableLogin.value = LoginState(busy = true)
        viewModelScope.launch {
            when (val result = container.api.login(username.trim(), password)) {
                is ApiResult.Ok -> {
                    container.resetPersonalData(clearCookies = false)
                    mutableLogin.value = LoginState()
                    admit(result.data, resumed = false)
                }
                is ApiResult.Fail -> when (result.status) {
                    401 -> mutableLogin.value = LoginState(error = "用户名或密码错误")
                    429 -> countdown(result.retryAfterSec ?: 30)
                    else -> mutableLogin.value = LoginState(error = result.describe("登录失败"))
                }
            }
        }
    }

    private suspend fun countdown(seconds: Int) {
        for (left in seconds downTo 1) {
            mutableLogin.value = LoginState(error = "登录尝试过多，请 $left 秒后重试", retryAfterSec = left)
            delay(1_000)
        }
        mutableLogin.value = LoginState()
    }

    fun logout() {
        viewModelScope.launch {
            val result = container.api.logout()
            container.resetPersonalData(clearCookies = true)
            if (result is ApiResult.Fail && result.status != 401) container.messages.tryEmit("已清除本机登录，服务器未确认退出")
            check()
        }
    }

    /** 返回错误文案，成功时返回 null 并重新连接。 */
    fun changeServer(input: String): String? {
        val address = try {
            ServerAddress.normalize(input)
        } catch (error: IllegalArgumentException) {
            return error.message
        }
        viewModelScope.launch {
            if (address != container.settings.state.value.apiBase) {
                // Cookie 不区分端口，换服务器时必须清空。
                container.resetPersonalData(clearCookies = true)
                container.settings.setApiBase(address)
            }
            check()
        }
        return null
    }

    fun setSkin(id: String) {
        viewModelScope.launch { container.settings.setSkin(id) }
    }
}
