package com.yg.capturejpg.core

import android.content.Context
import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动断点记录。
 *
 * 闪退发生在 ContentProvider / Application 初始化阶段时，常规崩溃回调还没装上，
 * 拿不到堆栈。所以在每个关键节点先写一行到磁盘，
 * 下次打开能看到「最后成功的是哪一步」。
 *
 * 注意两点：
 * 1. **每次进程启动清空一次**，否则多进程 + 多次启动会让日志不断累积，
 *    看起来像"打了很多遍"。
 * 2. 记录**进程名**，这样能区分是主进程还是 :remote 之类的子进程。
 */
object StartupLog {

    private var logFile: File? = null
    private var externalFile: File? = null
    private var cleared = false

    /** 当前进程名，用来区分是哪个进程在写日志 */
    private var processName: String = ""

    fun init(ctx: Context) {
        runCatching {
            logFile = File(ctx.filesDir, "startup.log")
            externalFile = runCatching {
                File(
                    android.os.Environment.getExternalStorageDirectory(),
                    "Download/JPGGrab/_startup.log"
                )
            }.getOrNull()
            processName = currentProcessName()
        }

        // 只有主进程写公共日志。
        // 子进程（进程名含 :）不写公共日志，避免和主进程互相覆盖。
        val isMain = processName.isEmpty() ||
                processName == ctx.packageName ||
                !processName.contains(":")

        if (!isMain) {
            // 子进程：只写自己的私有文件，不碰公共日志
            externalFile = null
            cleared = true
            return
        }

        // 主进程：每次启动清空一次，避免日志无限累积
        if (!cleared) {
            cleared = true
            runCatching { logFile?.let { if (it.exists()) it.writeText("") } }
            runCatching { externalFile?.let { if (it.exists()) it.writeText("") } }
            rawWrite("===== 进程启动 pid=${Process.myPid()} proc=${processName.ifBlank { "?" }} =====")
        }
    }

    fun mark(stage: String) {
        rawWrite(stage)
    }

    private fun rawWrite(stage: String) {
        runCatching {
            val now = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val line = "$now  [$processName]  $stage\n"
            logFile?.let { f ->
                runCatching {
                    f.parentFile?.mkdirs()
                    if (f.length() > 64 * 1024) f.writeText("")
                    f.appendText(line)
                }
            }
            externalFile?.let { f ->
                runCatching {
                    f.parentFile?.mkdirs()
                    if (f.length() > 64 * 1024) f.writeText("")
                    f.appendText(line)
                }
            }
        }
    }

    /** 取当前进程名；取不到就返回空 */
    private fun currentProcessName(): String = runCatching {
        // API 28+ 有公开 API
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.app.Application.getProcessName()
        } else {
            // 低版本读 /proc/self/cmdline
            File("/proc/self/cmdline").readText().trimEnd('\u0000').trim()
        }
    }.getOrDefault("")

    fun clear() {
        runCatching { logFile?.delete() }
        runCatching { externalFile?.delete() }
    }

    fun read(ctx: Context): String = runCatching {
        val f = logFile ?: File(ctx.filesDir, "startup.log")
        if (f.exists()) f.readText() else ""
    }.getOrDefault("")
}
