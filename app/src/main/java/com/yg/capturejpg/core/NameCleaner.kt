package com.yg.capturejpg.core

/**
 * 文件名清洗：
 * - 去掉回车、换行、制表符、空格、逗号、顿号、全角空格等无意义符号
 * - 去掉文件系统非法字符 \ / : * ? " < > |
 * - 去掉末尾的点和空格（Windows 兼容）
 * 保留中英文、数字、连字符、下划线、括号、书名号、圆点。
 */
object NameCleaner {

    private val NOISE = setOf(
        '\r', '\n', '\t', ' ', '\u3000', '\u00A0',
        ',', '，', '、', ';', '；', '。', '.', '·',
        '。', '!', '！', '?', '？', '~', '～',
        '"', '\'', '“', '”', '‘', '’', '`',
        ':', '：', '/', '\\', '*', '<', '>', '|', '%', '$', '#', '&', '@', '+', '=', '^', '{', '}', '[', ']'
    )

    fun clean(raw: String, fallback: String = "抓图导出", maxLen: Int = 80): String {
        val sb = StringBuilder()
        for (c in raw) {
            if (c in NOISE) continue
            sb.append(c)
        }
        var s = sb.toString()
        // 连续下划线/连字符合并
        s = s.replace(Regex("[-_]{2,}"), "-")
        // 去掉首尾的连字符和点
        s = s.trim { it == '-' || it == '_' || it == '.' }
        if (s.length > maxLen) s = s.take(maxLen)
        return s.ifBlank { fallback }
    }

    /** 剪贴板内容是否值得直接填进输入框 */
    fun looksUsable(raw: String): Boolean = clean(raw, "").isNotBlank()
}
