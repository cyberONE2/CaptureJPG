package com.yg.capturejpg.core

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把未捕获异常写到文件，下次启动时界面能读出来。
 * 手机上没有 adb 时，这是唯一能拿到闪退原因的办法。
 */
object CrashLogger {

    private lateinit var file: File
    private var externalFile: File? = null

    fun install(ctx: Context) {
        file = File(ctx.filesDir, "last_crash.txt")
        // 同时写一份到公共目录，方便用户直接取出来
        externalFile = runCatching {
            File(
                android.os.Environment.getExternalStorageDirectory(),
                "Download/JPGGrab/_crash.txt"
            )
        }.getOrNull()

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val content = "时间：$time\n线程：${t.name}\n\n$sw"
                runCatching { file.writeText(content) }
                runCatching {
                    externalFile?.let { f ->
                        f.parentFile?.mkdirs()
                        f.writeText(content)
                    }
                }
            }
            previous?.uncaughtException(t, e)
        }
    }

    /** 主动记录一次异常（界面兜底用） */
    fun record(e: Throwable, tag: String) {
        runCatching {
            val sw = StringWriter()
            e.printStackTrace(PrintWriter(sw))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.writeText("时间：$time\n来源：$tag\n\n$sw")
        }
    }

    /** 读取上次崩溃信息；没有则返回 null */
    fun lastCrash(): String? = runCatching {
        if (::file.isInitialized && file.exists()) {
            file.readText().takeIf { it.isNotBlank() }
        } else null
    }.getOrNull()

    fun clear() {
        runCatching { if (::file.isInitialized) file.delete() }
    }
}
