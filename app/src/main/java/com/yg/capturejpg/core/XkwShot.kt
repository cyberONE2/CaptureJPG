package com.yg.capturejpg.core

import java.io.File

/** 一张抓到的试卷图片 */
data class XkwShot(
    val index: Int,
    val file: File,
    val host: String,
    val url: String,
    val bytes: Long,
    val width: Int,
    val height: Int,
    val millis: Long
) {
    val name: String get() = file.name
    val sizeLabel: String
        get() = when {
            bytes >= 1024 * 1024 -> String.format("%.2f MB", bytes / 1048576.0)
            bytes >= 1024 -> "${bytes / 1024} KB"
            else -> "$bytes B"
        }
    val dim: String get() = if (width > 0) "${width}×${height}" else "—"

    /** 抓包来源，日志/详情里显示 */
    val source: String get() = when {
        host.isBlank() -> "本地文件"
        url.startsWith("/") -> "https://$host$url"
        else -> url
    }
}
