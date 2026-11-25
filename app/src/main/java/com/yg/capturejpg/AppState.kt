package com.yg.capturejpg

import android.content.Context
import com.yg.capturejpg.core.PrivilegeManager
import com.yg.capturejpg.core.PrivState
import com.yg.capturejpg.core.XkwShot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 全局状态：UI 只读这里，Service 写入这里。
 * 所有字段都是 StateFlow，界面用 collectAsState 订阅，天然和保存的设置保持一致。
 */
class AppState(ctx: Context) {

    private val _privilege = MutableStateFlow(PrivilegeManager.state)
    val privilege: StateFlow<PrivState> = _privilege.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _shots = MutableStateFlow<List<XkwShot>>(emptyList())
    val shots: StateFlow<List<XkwShot>> = _shots.asStateFlow()

    private val _stats = MutableStateFlow(GrabStats())
    val stats: StateFlow<GrabStats> = _stats.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    fun setPrivilege(s: PrivState) { _privilege.value = s }
    fun setRunning(v: Boolean) { _running.value = v }
    fun setShots(list: List<XkwShot>) { _shots.value = list }

    fun bumpCaptured(bytes: Long) {
        val cur = _stats.value
        _stats.value = cur.copy(
            captured = cur.captured + 1,
            dropped = _stats.value.dropped,
            bytes = cur.bytes + bytes
        )
    }

    fun bumpDropped(reason: String) {
        val cur = _stats.value
        _stats.value = cur.copy(dropped = cur.dropped + 1)
        appendLog("跳过：$reason")
    }

    fun resetStats() { _stats.value = GrabStats() }

    fun appendLog(line: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        _log.value = (listOf("[$t] $line") + _log.value).take(200)
    }

    fun clearLog() { _log.value = emptyList() }
}

data class GrabStats(
    val captured: Int = 0,
    val dropped: Int = 0,
    val bytes: Long = 0L
)
