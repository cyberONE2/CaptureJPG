package com.yg.capturejpg.core

import android.content.Context
import android.os.Build
import android.os.Environment
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** save 的返回：保存成功，或判定为重复（附带首次文件名） */
sealed class SaveResult {
    data class Saved(val shot: XkwShot) : SaveResult()
    data class Duplicate(val firstFile: String) : SaveResult()
}

/**
 * 抓图保存与索引 —— **直接存到设置里指定的目录**，不再走应用私有目录。
 *
 * 目录解析顺序：
 * 1. `设置 → 保存路径`（默认 `Download/JPGGrab`）→ `/storage/emulated/0/Download/JPGGrab`
 * 2. 没有「所有文件访问权限」时降级到 `/storage/emulated/0/Android/data/<包名>/files/<路径>`
 *    （同样是真实可见路径，界面上会提示去授权）
 *
 * 图片和 PDF 都落在同一个目录。索引 `meta.json` 也放在该目录里，跟着文件一起走。
 */
object Storage {

    private const val META = "grab-meta.json"
    private const val DEFAULT_DIR = "Download/JPGGrab"

    private lateinit var ctx: Context

    private val entries = Collections.synchronizedList(mutableListOf<Entry>())
    private val seenUrls = Collections.synchronizedSet(mutableSetOf<String>())
    private val seenHashes = Collections.synchronizedSet(mutableSetOf<String>())
    private val hashToName = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 文件名 -> (指纹, 大小, mtime)，避免每次启动重算全部哈希 */
    private val cachedHashes = java.util.concurrent.ConcurrentHashMap<String, Triple<String, Long, Long>>()

    /** 当前实际使用的目录，切换设置时用来判断要不要搬文件 */
    private var activeDirPath: String = ""
    /** 是否因为缺少权限而降级 */
    private var fallback = false

    private data class Entry(
        var fileName: String,
        var short: String,
        var host: String,
        var url: String,
        var bytes: Long,
        var width: Int,
        var height: Int,
        var millis: Long,
        var manualOrder: Boolean = false
    )

    /**
     * 轻量初始化：只解析目录、读 meta.json，**不扫文件、不算哈希**。
     * 真正的目录扫描由 scanDirectory() 在后台线程做。
     */
    fun init(context: Context) {
        ctx = context.applicationContext
        resolveDir()
        loadMeta()
        exportConfigForModule()
    }

    /**
     * 把 LSPosed 模块要用的配置导出成一个简单的 key=value 文件。
     *
     * 模块跑在目标 App 的进程里，读不到本 App 的 SharedPreferences，
     * 也不该为了读配置去执行 su（会弹授权、而且异步拿不到）。
     * 所以由主 App 主动写到公共目录，模块直接读文件。
     *
     * 文件：<保存目录>/_lsp_config.txt
     */
    fun exportConfigForModule() {
        runCatching {
            val s = Prefs.settings.value
            val lines = listOf(
                // saveDir 让模块知道实际保存到哪里（它读不到 SharedPreferences）
                "saveDir=${effectivePath()}",
                "maxBytes=${s.maxBytes}",
                "minBytes=${s.minBytes}",
                "skipThumbs=${s.skipThumbs}",
                "format=${s.format.name}",
                "captureEnabled=${s.captureEnabled}",
                // 要抓的图片类型（逗号分隔）
                "imageTypes=${s.enabledTypes.joinToString(",") { it.name }}",
                "captureMode=${s.captureMode.name}",
                "hostFilter=${s.hostFilter.name}",
                "customHosts=${s.customHosts.replace("\n", ",")}"
            )
            File(currentDir(), "_lsp_config.txt").writeText(lines.joinToString("\n"))
        }
    }

    /** 只解析目录路径，不触发搬迁或重扫 */
    private fun resolveDir() {
        val preferred = File(Environment.getExternalStorageDirectory(), configuredRelative())
        fallback = false
        val resolved = if (canWrite(preferred)) preferred else {
            fallback = true
            fallbackDir()
        }
        resolved.mkdirs()
        if (activeDirPath.isBlank()) activeDirPath = resolved.absolutePath
    }

    /** 只读 meta.json，补齐尺寸信息不做哈希 */
    private fun loadMeta() {
        entries.clear()
        seenHashes.clear()
        hashToName.clear()
        seenUrls.clear()
        val dir = currentDir()
        val loaded = runCatching { JSONObject(File(dir, META).readText()) }.getOrNull() ?: run {
            // 没有索引文件：目录里有多少图先记多少，尺寸延迟到需要时再算
            dir.listFiles { f -> f.isFile && isImage(f.name) }
                ?.sortedBy { seqOf(it.name) }
                ?.forEach { f ->
                    entries.add(
                        Entry(
                            fileName = f.name,
                            short = shortFromName(f.name),
                            host = "",
                            url = f.name,
                            bytes = f.length(),
                            width = 0,
                            height = 0,
                            millis = f.lastModified()
                        )
                    )
                }
            return
        }
        val arr = loaded.optJSONArray("entries") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("file")
            val f = File(dir, name)
            if (!f.exists()) continue
            val h = o.optString("hash")
            val mt = o.optLong("mtime", 0L)
            if (h.isNotBlank() && mt > 0L) {
                cachedHashes[name] = Triple(h, o.optLong("bytes", f.length()), mt)
            }
            entries.add(
                Entry(
                    fileName = name,
                    short = o.optString("short").ifBlank { shortFromName(name) },
                    host = o.optString("host"),
                    url = o.optString("url"),
                    bytes = if (o.has("bytes")) o.optLong("bytes") else f.length(),
                    width = o.optInt("w"),
                    height = o.optInt("h"),
                    millis = if (o.has("t")) o.optLong("t") else f.lastModified(),
                    manualOrder = o.optBoolean("manual")
                )
            )
        }
    }

    // ---------------- 目录解析 ----------------

    /** 设置里的相对路径 */
    fun configuredRelative(): String =
        Prefs.settings.value.saveDir.trim().trim('/').ifBlank { DEFAULT_DIR }

    /** 设置对应的绝对路径（即使没权限也返回"应该"在哪） */
    fun fullPath(): String =
        File(Environment.getExternalStorageDirectory(), configuredRelative()).absolutePath

    /** 降级后的实际路径 */
    private fun fallbackDir(): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, configuredRelative())

    /** 是否已拿到「所有文件访问」权限（决定能不能真写 Download 这类目录） */
    fun hasDirectAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT == 29 -> true   // requestLegacyExternalStorage 下可直接写
        else -> true                          // 8/9 有 WRITE_EXTERNAL_STORAGE 即可
    }

    /** 当前实际目录 */
    fun currentDir(): File = File(activeDirPath.ifBlank { fullPath() })

    /** 当前是否处于降级状态（写不进指定目录） */
    fun isFallback(): Boolean = fallback

    /** 实际生效的路径，界面上显示这个 */
    fun effectivePath(): String = currentDir().absolutePath

    /**
     * 按设置重新解析目录；路径变了就把已有文件搬过去。
     * @param relocate 是否搬迁已有文件
     */
    fun switchToConfiguredDir(relocate: Boolean) {
        val preferred = File(Environment.getExternalStorageDirectory(), configuredRelative())
        val resolved: File
        fallback = false
        resolved = if (canWrite(preferred)) {
            preferred
        } else {
            fallback = true
            fallbackDir()
        }
        resolved.mkdirs()

        val old = activeDirPath
        val changed = old.isBlank() || old != resolved.absolutePath
        activeDirPath = resolved.absolutePath

        if (relocate && changed && old.isNotBlank()) {
            runCatching { moveFiles(File(old), resolved) }
        }
        // 老版本把图存在 /data/user/0/<包名>/files/captures/，第一次跑新版时搬出来
        if (changed) {
            runCatching { migrateLegacy(resolved) }
            reload()
        }
    }

    private fun canWrite(dir: File): Boolean {
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            if (!dir.isDirectory) return false
            val probe = File(dir, ".write_test_${System.nanoTime()}")
            val ok = probe.createNewFile()
            if (ok) probe.delete()
            ok
        }.getOrDefault(false)
    }

    /**
     * 迁移老版本的私有目录文件（/data/user/0/<包>/files/captures 与 files/docs）。
     * 搬成功后删掉源文件，避免重复占用空间。
     */
    private fun migrateLegacy(target: File) {
        val legacyDirs = listOf(File(ctx.filesDir, "captures"), File(ctx.filesDir, "docs"))
        for (src in legacyDirs) {
            if (!src.isDirectory) continue
            src.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                if (f.name.endsWith(".json") && f.name.contains("meta")) return@forEach
                val dst = File(target, f.name)
                if (dst.exists()) return@forEach
                if (f.renameTo(dst)) {
                    // 搬成功
                } else {
                    runCatching {
                        f.inputStream().use { ins -> dst.outputStream().use { ins.copyTo(it) } }
                        f.delete()
                    }
                }
            }
            // 空目录清掉
            if (src.listFiles()?.isEmpty() == true) runCatching { src.delete() }
        }
    }

    /** 目录切换时把图片和 PDF 一起搬过去 */
    private fun moveFiles(from: File, to: File) {
        from.listFiles()?.forEach { f ->
            if (f.isFile) {
                val dst = File(to, f.name)
                if (!dst.exists()) f.renameTo(dst)
            }
        }
    }

    /** PDF 输出目录：和图片同目录 */
    fun pdfDir(): File = currentDir()

    fun sizeOnDisk(): Long = currentDir().listFiles()
        ?.filter { it.isFile && it.name != META }
        ?.sumOf { it.length() } ?: 0L

    fun freeSpaceMb(): Long = try {
        android.os.StatFs(currentDir().absolutePath).availableBytes / 1048576L
    } catch (t: Throwable) {
        -1L
    }

    // ---------------- 索引 ----------------

    fun reload() {
        entries.clear()
        seenHashes.clear()
        hashToName.clear()
        seenUrls.clear()

        val dir = currentDir()
        val metaFile = File(dir, META)

        val loaded = runCatching { JSONObject(metaFile.readText()) }.getOrNull()
        if (loaded != null) {
            val arr = loaded.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("file")
                val f = File(dir, name)
                if (!f.exists()) continue
                val h = o.optString("hash")
                val mt = o.optLong("mtime", 0L)
                if (h.isNotBlank() && mt > 0L) {
                    cachedHashes[name] = Triple(h, o.optLong("bytes", f.length()), mt)
                }
                entries.add(
                    Entry(
                        fileName = name,
                        short = o.optString("short").ifBlank { shortFromName(name) },
                        host = o.optString("host"),
                        url = o.optString("url"),
                        bytes = if (o.has("bytes")) o.optLong("bytes") else f.length(),
                        width = o.optInt("w"),
                        height = o.optInt("h"),
                        millis = if (o.has("t")) o.optLong("t") else f.lastModified(),
                        manualOrder = o.optBoolean("manual")
                    )
                )
            }
        }

        // 目录里多出来的图片（老版本、手工拷进来的）补进索引
        val known = entries.map { it.fileName }.toMutableSet()
        dir.listFiles { f -> f.isFile && isImage(f.name) }
            ?.sortedBy { seqOf(it.name) }
            ?.forEach { f ->
                if (!known.contains(f.name)) {
                    val dim = probeDim(f)
                    entries.add(
                        Entry(
                            fileName = f.name,
                            short = shortFromName(f.name),
                            host = "",
                            url = f.name,
                            bytes = f.length(),
                            width = dim.first,
                            height = dim.second,
                            millis = f.lastModified()
                        )
                    )
                }
            }

        for (e in entries) {
            val f = File(dir, e.fileName)
            if (e.width <= 0) {
                val dim = probeDim(f)
                e.width = dim.first
                e.height = dim.second
            }
            // 只有文件真的变了才重算哈希
            val cached = cachedHashes[e.fileName]
            val fp = if (cached != null && cached.second == f.length() && cached.third == f.lastModified()) {
                cached.first
            } else {
                fingerprint(f)
            }
            if (fp != null) {
                seenHashes.add(fp)
                hashToName.putIfAbsent(fp, e.fileName)
                cachedHashes[e.fileName] = Triple(fp, f.length(), f.lastModified())
            }
            val key = "${e.host}${e.url}"
            if (key.isNotBlank()) seenUrls.add(key)
        }
        persist()
    }

    private fun persist() {
        runCatching {
            val dir = currentDir()
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(
                    JSONObject().apply {
                        put("file", e.fileName)
                        put("short", e.short)
                        put("host", e.host)
                        put("url", e.url)
                        put("bytes", e.bytes)
                        put("w", e.width)
                        put("h", e.height)
                        put("t", e.millis)
                        put("manual", e.manualOrder)
                        cachedHashes[e.fileName]?.let { c ->
                            put("hash", c.first)
                            put("mtime", c.third)
                        }
                    }
                )
            }
            File(dir, META).writeText(JSONObject().put("entries", arr).toString())
        }
    }

    /** 按当前顺序返回全部图片 */
    /**
     * 扫描当前目录：把新出现的图片追加到末尾，把已删除的从索引移除。
     * 保留用户已有的顺序（manualOrder 不被清掉）。
     */
    fun scanDirectory(): List<XkwShot> {
        // 路径可能被用户改过，这里再解析一次（轻量）
        resolveDir()
        return synchronized(entries) {
            val dir = currentDir()
            val onDisk = dir.listFiles { f -> f.isFile && isImage(f.name) }
                ?.map { it.name }?.toSet() ?: emptySet()

            // 移除已不存在的
            val removed = entries.filter { it.fileName !in onDisk }
            removed.forEach { entries.remove(it) }
            removed.forEach { e ->
                hashToName.entries.removeAll { it.value == e.fileName }
            }

            // 追加新文件（按序号自然序）
            val known = entries.map { it.fileName }.toMutableSet()
            dir.listFiles { f -> f.isFile && isImage(f.name) }
                ?.filter { it.name !in known }
                ?.sortedBy { seqOf(it.name) }
                ?.forEach { f ->
                    val dim = probeDim(f)
                    entries.add(
                        Entry(
                            fileName = f.name,
                            short = shortFromName(f.name),
                            host = "",
                            url = f.name,
                            bytes = f.length(),
                            width = dim.first,
                            height = dim.second,
                            millis = f.lastModified()
                        )
                    )
                }

            // 补尺寸（只读图片头部，很快）
            entries.forEach { e ->
                if (e.width <= 0) {
                    val dim = probeDim(File(dir, e.fileName))
                    e.width = dim.first
                    e.height = dim.second
                }
            }

            if (removed.isNotEmpty() || entries.size != known.size) persist()
            return all()
        }
    }

    fun all(): List<XkwShot> = synchronized(entries) {
        val dir = currentDir()
        entries.mapIndexed { i, e ->
            XkwShot(
                index = i + 1,
                file = File(dir, e.fileName),
                host = e.host,
                url = e.url,
                bytes = e.bytes,
                width = e.width,
                height = e.height,
                millis = e.millis
            )
        }
    }

    // ---------------- 顺序 ----------------

    fun sortByUrl(): Boolean = synchronized(entries) {
        if (entries.any { it.manualOrder }) return false
        val sorted = entries.sortedBy { naturalKey(it.url) }
        if (sorted == entries.toList()) return false
        entries.clear()
        entries.addAll(sorted)
        renumber()
        persist()
        true
    }

    fun setOrder(fileNames: List<String>): Boolean = synchronized(entries) {
        val map = entries.associateBy { it.fileName }
        val reordered = fileNames.mapNotNull { map[it] }
        if (reordered.size != entries.size) return false
        entries.clear()
        entries.addAll(reordered)
        entries.forEach { it.manualOrder = true }
        renumber()
        persist()
        true
    }

    fun move(from: Int, to: Int): Boolean = synchronized(entries) {
        if (from !in entries.indices || to !in entries.indices || from == to) return false
        val item = entries.removeAt(from)
        entries.add(to, item)
        entries.forEach { it.manualOrder = true }
        renumber()
        persist()
        true
    }

    /** 让序号 == 顺序；两阶段改名避免互相覆盖 */
    private fun renumber() {
        val dir = currentDir()
        val staged = mutableListOf<Pair<Entry, File>>()
        entries.forEachIndexed { i, e ->
            val src = File(dir, e.fileName)
            if (!src.exists()) return@forEachIndexed
            val tmp = File(dir, "__tmp_${i}_${System.nanoTime()}")
            if (src.renameTo(tmp)) staged.add(e to tmp)
        }
        staged.forEachIndexed { i, (e, tmp) ->
            val ext = e.fileName.substringAfterLast('.', "jpg")
            val short = e.short.ifBlank { shortFromUrl(e.url) }
            val target = String.format("%04d_%s.%s", i + 1, short, ext)
            val dst = File(dir, target)
            if (tmp.renameTo(dst)) e.fileName = target else e.fileName = tmp.name
        }
    }

    // ---------------- 保存 / 删除 ----------------

    fun save(raw: ByteArray, host: String, url: String, settings: Settings): SaveResult {
        val urlKey = "$host$url"
        if (!seenUrls.add(urlKey)) return SaveResult.Duplicate("同一地址")

        val fp = fingerprint(raw)
        if (fp != null && !seenHashes.add(fp)) {
            return SaveResult.Duplicate(hashToName[fp] ?: "已有文件")
        }

        val dir = currentDir()
        dir.mkdirs()

        val stamp = System.currentTimeMillis()
        val ext = when (settings.format) {
            SaveFormat.JPG -> "jpg"
            SaveFormat.PNG -> "png"
            SaveFormat.WEBP -> "webp"
        }
        val short = shortFromUrl(url).ifBlank { "img" }
        val outFile = uniqueFile(dir, String.format("9999_%s.%s", short, ext))

        val rawIsJpeg = raw.size > 3 && raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()
        val passThrough = settings.format == SaveFormat.JPG && rawIsJpeg && raw.size <= settings.maxBytes

        val written: ByteArray = if (passThrough) {
            outFile.writeBytes(raw)
            raw
        } else {
            val bmp = runCatching { BitmapFactory.decodeByteArray(raw, 0, raw.size) }.getOrNull()
            if (bmp == null) {
                outFile.writeBytes(raw)
                raw
            } else {
                val data = shrink(bmp, settings)
                outFile.writeBytes(data)
                bmp.recycle()
                data
            }
        }

        val dim = probeDim(outFile)
        val entry = Entry(
            fileName = outFile.name,
            short = short,
            host = host,
            url = url,
            bytes = written.size.toLong(),
            width = dim.first,
            height = dim.second,
            millis = stamp
        )
        entries.add(entry)
        if (fp != null) hashToName[fp] = outFile.name

        sortByUrl()
        if (entries.any { it.manualOrder }) {
            synchronized(entries) { renumber(); persist() }
        }

        val seq = synchronized(entries) { entries.indexOf(entry) + 1 }.coerceAtLeast(1)
        if (fp != null) hashToName[fp] = entry.fileName
        return SaveResult.Saved(
            XkwShot(
                index = seq,
                file = File(dir, entry.fileName),
                host = host,
                url = url,
                bytes = written.size.toLong(),
                width = dim.first,
                height = dim.second,
                millis = stamp
            )
        )
    }

    /**
     * 复制一张图片，插入到原图后面（紧邻）。
     * 内容完全相同，所以复制品要绕过去重索引。
     */
    fun duplicate(shot: XkwShot): XkwShot? = synchronized(entries) {
        val dir = currentDir()
        val e = entries.firstOrNull { File(dir, it.fileName).absolutePath == shot.file.absolutePath }
            ?: return null
        val src = File(dir, e.fileName)
        if (!src.exists()) return null
        val ext = e.fileName.substringAfterLast('.', "jpg")
        val base = e.fileName.substringBeforeLast('.')
        val copy = uniqueFile(dir, "${base}_copy.$ext")
        if (!runCatching { src.copyTo(copy, overwrite = false) }.isSuccess) return null

        val dim = probeDim(copy)
        val ne = Entry(
            fileName = copy.name,
            short = e.short,
            host = e.host,
            url = e.url,
            bytes = copy.length(),
            width = dim.first,
            height = dim.second,
            millis = System.currentTimeMillis()
        )
        val at = entries.indexOf(e)
        entries.add(at + 1, ne)
        entries.forEach { it.manualOrder = true }
        renumber()
        persist()
        val idx = entries.indexOf(ne)
        XkwShot(
            index = idx + 1,
            file = File(dir, ne.fileName),
            host = ne.host,
            url = ne.url,
            bytes = ne.bytes,
            width = ne.width,
            height = ne.height,
            millis = ne.millis
        )
    }

    /**
     * 用编辑后的新文件替换原图（保持位置）。
     * 去重索引按新内容重建，避免之后无法再抓到同样的图。
     */
    fun replaceContent(shot: XkwShot, newFile: File): Boolean = synchronized(entries) {
        val dir = currentDir()
        val e = entries.firstOrNull { File(dir, it.fileName).absolutePath == shot.file.absolutePath }
            ?: return false
        val target = File(dir, e.fileName)
        val oldFp = fingerprint(target)
        if (!runCatching { newFile.copyTo(target, overwrite = true) }.isSuccess) return false
        if (oldFp != null) {
            seenHashes.remove(oldFp)
            if (hashToName[oldFp] == e.fileName) hashToName.remove(oldFp)
        }
        fingerprint(target)?.let { fp ->
            seenHashes.add(fp)
            hashToName[fp] = e.fileName
        }
        val dim = probeDim(target)
        e.width = dim.first
        e.height = dim.second
        e.bytes = target.length()
        e.millis = System.currentTimeMillis()
        persist()
        true
    }

    fun delete(shot: XkwShot): Boolean = synchronized(entries) {
        val dir = currentDir()
        val e = entries.firstOrNull { File(dir, it.fileName).absolutePath == shot.file.absolutePath }
            ?: return false
        val f = File(dir, e.fileName)
        val fp = fingerprint(f)
        val ok = runCatching { f.delete() }.getOrDefault(false)
        entries.remove(e)
        if (fp != null) {
            seenHashes.remove(fp)
            if (hashToName[fp] == e.fileName) hashToName.remove(fp)
        }
        seenUrls.remove("${e.host}${e.url}")
        renumber()
        persist()
        ok
    }

    fun deleteMany(names: Collection<String>): Int = synchronized(entries) {
        val dir = currentDir()
        var n = 0
        val set = names.toSet()
        entries.filter { it.fileName in set }.forEach { e ->
            val f = File(dir, e.fileName)
            val fp = fingerprint(f)
            if (runCatching { f.delete() }.getOrDefault(false)) n++
            if (fp != null) {
                seenHashes.remove(fp)
                if (hashToName[fp] == e.fileName) hashToName.remove(fp)
            }
            seenUrls.remove("${e.host}${e.url}")
            entries.remove(e)
        }
        renumber()
        persist()
        n
    }

    /**
     * 删除当前保存目录下的**所有**文件（图片、PDF、索引文件都算）。
     * 子目录不递归删除，只清文件。
     * @return 实际删除的文件数
     */
    fun clearDirectoryAll(): Int {
        val dir = currentDir()
        if (!dir.isDirectory) return 0
        var n = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) n++
        }
        synchronized(entries) {
            entries.clear()
            seenHashes.clear()
            seenUrls.clear()
            hashToName.clear()
            cachedHashes.clear()
        }
        return n
    }

    /** 目录里现有的文件清单（给确认框展示） */
    fun listDirectoryFiles(): List<File> {
        val dir = currentDir()
        return dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()
    }

    fun clearAll(): Int = synchronized(entries) {
        val dir = currentDir()
        var n = 0
        entries.forEach { e ->
            if (File(dir, e.fileName).delete()) n++
        }
        entries.clear()
        seenHashes.clear()
        seenUrls.clear()
        hashToName.clear()
        cachedHashes.clear()
        persist()
        n
    }

    // ---------------- 辅助 ----------------

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        var i = 1
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        while (f.exists()) f = File(dir, "${base}_${i++}.$ext")
        return f
    }

    private fun shortFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        var seg = path.substringAfterLast('/', "")
        seg = seg.substringBeforeLast('.', seg)
        return seg.replace(Regex("[^A-Za-z0-9\\u4e00-\\u9fa5_-]"), "").take(28).ifBlank { "" }
    }

    private fun shortFromName(name: String): String {
        val core = name.substringBeforeLast('.')
        return core.substringAfter('_', core).take(28)
    }

    private fun naturalKey(url: String): String =
        Regex("\\d+").replace(url) { m -> m.value.padStart(12, '0') }

    private fun fingerprint(data: ByteArray): String? {
        if (data.isEmpty()) return null
        return runCatching {
            val d = java.security.MessageDigest.getInstance("SHA-256").digest(data)
            buildString {
                for (i in 0 until 8) append(String.format("%02x", d[i]))
                append('-')
                append(data.size)
            }
        }.getOrNull()
    }

    /**
     * 流式算指纹：8KB 缓冲喂给 MessageDigest，内存占用恒定。
     * 之前的实现是 f.readBytes() 整个读进来，目录里几十张大图会把堆撑爆。
     */
    private fun fingerprint(f: File): String? = runCatching {
        if (!f.exists() || f.length() == 0L) return@runCatching null
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(8192)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val d = md.digest()
        val head = StringBuilder()
        for (i in 0 until 8) head.append(String.format("%02x", d[i]))
        "$head-${f.length()}"
    }.getOrNull()

    private fun shrink(src: Bitmap, settings: Settings): ByteArray {
        val fmt = when (settings.format) {
            SaveFormat.JPG -> Bitmap.CompressFormat.JPEG
            SaveFormat.PNG -> Bitmap.CompressFormat.PNG
            SaveFormat.WEBP -> if (Build.VERSION.SDK_INT >= 30)
                Bitmap.CompressFormat.WEBP_LOSSY
            else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
        }
        var working = src
        var quality = 92
        var out = encode(working, fmt, quality)
        while (out.size > settings.maxBytes && quality > 35) {
            quality -= 8
            out = encode(working, fmt, quality)
        }
        var scale = 0.92f
        while (out.size > settings.maxBytes && scale > 0.35f) {
            val w = (working.width * scale).toInt().coerceAtLeast(160)
            val h = (working.height * scale).toInt().coerceAtLeast(160)
            val scaled = Bitmap.createScaledBitmap(working, w, h, true)
            if (scaled !== working && working !== src) working.recycle()
            working = scaled
            out = encode(working, fmt, if (quality < 60) 72 else quality)
            scale -= 0.12f
        }
        if (working !== src) working.recycle()
        return out
    }

    private fun encode(bmp: Bitmap, fmt: Bitmap.CompressFormat, quality: Int): ByteArray =
        java.io.ByteArrayOutputStream().use { bos ->
            bmp.compress(fmt, quality, bos)
            bos.toByteArray()
        }

    private fun probeDim(f: File): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(f.absolutePath, o) }
        return o.outWidth to o.outHeight
    }

    private fun isImage(n: String): Boolean {
        if (n == META || n.startsWith("__tmp_")) return false
        val l = n.lowercase()
        return l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".png") || l.endsWith(".webp")
    }

    private fun seqOf(n: String): Int = n.substringBefore('_').toIntOrNull() ?: 0

    /**
     * LSP 模块写进来的文件名是 `<毫秒时间戳>_lsp_xxx.jpg`，没有 4 位序号。
     * 这里把它们按时间顺序排进去，并统一重编号成 `0001_xxx.jpg`，
     * 和代理方式抓的图放在同一条时间线上。
     */
    fun normalizeOrder() {
        synchronized(entries) {
            if (entries.isEmpty()) return
            val needs = entries.any { seqOf(it.fileName) == 0 || it.fileName.contains("_lsp_") }
            if (!needs) return

            // 按毫秒时间戳排序（LSP 的命名里带时间戳）
            val sorted = entries.sortedBy { e ->
                e.fileName.substringBefore('_').toLongOrNull()
                    ?: e.millis.takeIf { it > 0 }
                    ?: 0L
            }
            entries.clear()
            entries.addAll(sorted)
            renumber()
            persist()
        }
    }
}
