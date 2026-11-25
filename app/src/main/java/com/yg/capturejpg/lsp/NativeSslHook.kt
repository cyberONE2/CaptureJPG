package com.yg.capturejpg.lsp

import android.util.Log
import java.io.File

/**
 * Native SSL 层抓包（方案 B）。
 *
 * 原理：hook libssl.so 的 SSL_read / SSL_write。
 * 这两个函数是所有 HTTPS 流量的必经之路 —— 不管上层是 OkHttp、Cronent、
 * WebView 还是原生 C++ 库，明文都要经过这里：
 *
 *   SSL_write(buf, len)  ← buf 里是还没加密的明文（请求）
 *   SSL_read(buf, len)   ← 返回时 buf 里是已解密的明文（响应）
 *
 * 因此：
 * - **HTTP/2 天然支持**：h2 只是明文报文的二进制帧封装，在这一层拿到的是帧，
 *   我们的解析器会跳过 h2 前言并按帧结构取 DATA 段
 * - **证书固定无效**：pinning 是握手后校验证书，而 SSL_read 在握手完成后才调用，
 *   我们只是旁观 App 自己解密好的数据，不参与校验
 * - **不需要 CA、不需要设代理**
 *
 * 这和算法助手Pro 的做法一致（它是 libfrida.so + libcore.so 里的
 * SSL_set_fd / SSL_get_rbio / BIO_get_fd 一套，我们在等价位置 hook）。
 */
object NativeSslHook {

    private const val TAG = "NativeSslHook"

    @Volatile
    private var loaded = false

    @Volatile
    var lastError: String = ""
        private set

    /** 图片落盘回调，由模块侧设置 */
    private var onSaved: ((Long) -> Unit)? = null

    fun isLoaded(): Boolean = loaded

    /**
     * 加载并启动 native hook。
     * @param saveDir 图片保存目录
     * @param minBytes 最小体积（小于丢弃）
     * @param maxBytes 最大体积（大于丢弃，0 = 不限）
     */
    fun start(
        saveDir: String,
        minBytes: Long,
        maxBytes: Long,
        enabled: Boolean,
        onSaved: (Long) -> Unit
    ): Boolean {
        this.onSaved = onSaved
        return runCatching {
            if (!loaded) {
                System.loadLibrary("capturejpg")
                loaded = true
                Log.i(TAG, "libcapturejpg.so 已加载")
            }
            File(saveDir).mkdirs()
            Log.i(TAG, "nativeSetConfig 入参: min=$minBytes max=$maxBytes enabled=$enabled dir=$saveDir")
            nativeSetConfig(saveDir, minBytes, maxBytes, enabled)
            val ok = nativeStart(SavedCallback())
            if (!ok) lastError = "nativeStart 返回 false（可能找不到 SSL_read/SSL_write 符号）"
            Log.i(TAG, "nativeStart = $ok")
            ok
        }.onFailure {
            lastError = "${it.javaClass.simpleName}: ${it.message}"
            Log.w(TAG, "启动失败", it)
        }.getOrDefault(false)
    }

    /** 运行期更新配置（用户改了体积范围后调用） */
    fun updateConfig(saveDir: String, minBytes: Long, maxBytes: Long, enabled: Boolean) {
        if (!loaded) return
        runCatching {
            Log.i(TAG, "updateConfig: min=$minBytes max=$maxBytes enabled=$enabled")
            nativeSetConfig(saveDir, minBytes, maxBytes, enabled)
        }
    }

    fun status(): String = runCatching { nativeStatus() }.getOrElse { "native 未加载：${it.message}" }

    /** 给 native 回调用的对象，方法名必须是 onImage */
    private class SavedCallback {
        @Suppress("unused")
        fun onImage(bytes: Long) {
            runCatching { onSaved?.invoke(bytes) }
        }
    }

    private external fun nativeSetConfig(
        saveDir: String,
        minBytes: Long,
        maxBytes: Long,
        enabled: Boolean
    )

    private external fun nativeStart(callback: Any): Boolean

    private external fun nativeStatus(): String
}
