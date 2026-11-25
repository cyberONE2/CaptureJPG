package com.yg.capturejpg.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.Deflater
import kotlin.math.min

/**
 * 图片 → PDF，**直接嵌入原始图片字节**，不重新编码、不经过 Canvas 光栅化。
 *
 * 两种嵌入方式：
 * - JPEG：用 `/DCTDecode` 把原始 JPEG 字节原样塞进 PDF（字节级完全一致，零损失）
 * - PNG / WebP / 其他：解码成 RGB → `/FlateDecode` 无损压缩写入
 *
 * 相比早先用 `android.graphics.pdf.PdfDocument` + `Canvas.drawBitmap` 的做法，
 * 这里不会把整页重新编码成一张大图，所以：
 * - 文件体积 ≈ 原图总和（JPEG 甚至只比原图多几百字节的 PDF 结构开销）
 * - 图片像素不会被二次压缩，清晰度和原图一致
 *
 * 页面尺寸按 A4（595×842 pt）等比放置，居中，页边距可调。
 * 三种排版对应不同的缩放/居中策略，但都不改变图片本身。
 */
object PdfBuilder {

    data class Progress(val current: Int, val total: Int)

    private const val A4_W = 595f
    private const val A4_H = 842f

    /**
     * @param shots 已按用户设定顺序排好的图片（顺序即 PDF 页序）
     * @param name  PDF 名（已清洗过非法字符）
     */
    fun build(
        shots: List<XkwShot>,
        name: String,
        mode: PdfPageMode,
        marginMm: Int,
        outDir: File,
        onProgress: (Progress) -> Unit = {}
    ): File? {
        if (shots.isEmpty()) return null

        // 页边距 mm → pt（1mm = 2.8346pt）
        val margin = (marginMm * 2.83465f).coerceIn(0f, 60f)

        val objs = mutableListOf<Pair<Int, ByteArray>>()
        val pageIds = mutableListOf<Int>()

        val images = mutableListOf<Embedded>()
        shots.forEachIndexed { i, shot ->
            val e = embedImage(shot.file)
            if (e != null) images.add(e)
            onProgress(Progress(i + 1, shots.size))
        }
        if (images.isEmpty()) return null

        // 对象编号：1=Catalog，2=Pages，之后每个图片 3 个对象
        var nextId = 3
        val pageRefs = mutableListOf<Int>()

        images.forEach { img ->
            val l = layout(img, mode, margin)
            val pageW = l.pageW
            val pageH = l.pageH
            val drawW = l.drawW
            val drawH = l.drawH
            val x = l.x
            val y = l.y

            val content = buildString {
                append("q\n")
                append(fmt(drawW)).append(" 0 0 ").append(fmt(drawH)).append(' ')
                append(fmt(x)).append(' ').append(fmt(y)).append(" cm\n")
                append("/Im0 Do\n")
                append("Q\n")
            }.toByteArray(Charsets.US_ASCII)

            val pageId = nextId
            val contentId = nextId + 1
            val imgId = nextId + 2
            nextId += 3
            pageRefs.add(pageId)

            objs.add(
                pageId to (
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${fmt(pageW)} ${fmt(pageH)}] " +
                        "/Resources << /XObject << /Im0 $imgId 0 R >> /ProcSet [/PDF /ImageC] >> " +
                        "/Contents $contentId 0 R >>"
                    ).toByteArray(Charsets.US_ASCII)
            )
            objs.add(
                contentId to streamObject(
                    dict = "<< /Length ${content.size} >>",
                    data = content
                )
            )
            objs.add(
                imgId to imageObject(img)
            )
        }

        // Catalog 与 Pages
        objs.add(1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.US_ASCII))
        val kids = pageRefs.joinToString(" ") { "$it 0 R" }
        objs.add(
            2 to "<< /Type /Pages /Count ${pageRefs.size} /Kids [$kids] >>"
                .toByteArray(Charsets.US_ASCII)
        )

        objs.sortBy { it.first }

        val safe = name.ifBlank { "抓图导出" }
        var out = File(outDir, "$safe.pdf")
        var n = 1
        while (out.exists()) { out = File(outDir, "$safe(${n++}).pdf") }

        return try {
            writePdf(out, objs)
            out
        } catch (t: Throwable) {
            null
        }
    }

    private data class Layout(
        val pageW: Float,
        val pageH: Float,
        val drawW: Float,
        val drawH: Float,
        val x: Float,
        val y: Float
    )

    /**
     * 单页布局。
     * - IMAGE_SIZE：页面尺寸 = 图片像素尺寸（1px = 1pt），无留白、无缩放
     * - 其余：A4 页面内等比缩放后居中 / 贴顶
     */
    private fun layout(img: Embedded, mode: PdfPageMode, margin: Float): Layout {
        if (mode == PdfPageMode.IMAGE_SIZE) {
            val w = img.width.toFloat()
            val h = img.height.toFloat()
            return Layout(w, h, w, h, 0f, 0f)
        }
        val availW = (A4_W - margin * 2).coerceAtLeast(50f)
        val availH = (A4_H - margin * 2).coerceAtLeast(50f)
        val scale = min(availW / img.width, availH / img.height)
        val drawW = img.width * scale
        val drawH = img.height * scale
        val x = (A4_W - drawW) / 2f
        val y = if (mode == PdfPageMode.COMPACT) A4_H - margin - drawH
        else (A4_H - drawH) / 2f
        return Layout(A4_W, A4_H, drawW, drawH, x, y)
    }

    // ---------------- 图片嵌入 ----------------

    private class Embedded(
        val width: Int,
        val height: Int,
        val colorSpace: String,
        val filter: String,
        val data: ByteArray
    )

    /** 读图片并按最省事的方式嵌入 */
    private fun embedImage(file: File): Embedded? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size < 64) return null

        // 1) JPEG：原样嵌入，零损失
        val jpegInfo = runCatching { parseJpeg(bytes) }.getOrNull()
        if (jpegInfo != null) {
            return Embedded(
                width = jpegInfo.width,
                height = jpegInfo.height,
                colorSpace = when (jpegInfo.components) {
                    1 -> "DeviceGray"
                    4 -> "DeviceCMYK"
                    else -> "DeviceRGB"
                },
                filter = "DCTDecode",
                data = bytes
            )
        }

        // 2) 其它格式：解码成 RGB，Flate 无损压缩
        val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            ?: return null
        val rgb = bitmapToRgb(bmp)
        bmp.recycle()
        val deflated = deflate(rgb)
        return Embedded(
            width = bmp.width,
            height = bmp.height,
            colorSpace = "DeviceRGB",
            filter = "FlateDecode",
            data = deflated
        )
    }

    private class JpegInfo(val width: Int, val height: Int, val components: Int)

    /** 解析 JPEG 的 SOF 段拿到宽高与分量数 */
    private fun parseJpeg(data: ByteArray): JpegInfo? {
        if (data.size < 4 || data[0] != 0xFF.toByte() || data[1] != 0xD8.toByte()) return null
        var i = 2
        while (i + 9 < data.size) {
            if (data[i] != 0xFF.toByte()) { i++; continue }
            val marker = data[i + 1].toInt() and 0xFF
            // 无长度的标记
            if (marker == 0xD8 || marker == 0xD9 || marker in 0xD0..0xD7 ||
                marker == 0x01 || marker == 0xFF
            ) {
                i += 2
                continue
            }
            if (i + 3 >= data.size) return null
            val len = ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
            val isSof = marker in listOf(
                0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
                0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF
            )
            if (isSof) {
                if (i + 9 >= data.size) return null
                val h = ((data[i + 5].toInt() and 0xFF) shl 8) or (data[i + 6].toInt() and 0xFF)
                val w = ((data[i + 7].toInt() and 0xFF) shl 8) or (data[i + 8].toInt() and 0xFF)
                val nc = data[i + 9].toInt() and 0xFF
                if (w <= 0 || h <= 0) return null
                return JpegInfo(w, h, nc)
            }
            i += 2 + len
        }
        return null
    }

    private fun bitmapToRgb(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h * 3)
        var p = 0
        for (c in pixels) {
            out[p++] = ((c shr 16) and 0xFF).toByte()
            out[p++] = ((c shr 8) and 0xFF).toByte()
            out[p++] = (c and 0xFF).toByte()
        }
        return out
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, false)
        deflater.setInput(data)
        deflater.finish()
        val bos = ByteArrayOutputStream(data.size / 3 + 1024)
        val buf = ByteArray(64 * 1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) bos.write(buf, 0, n)
        }
        deflater.end()
        return bos.toByteArray()
    }

    // ---------------- PDF 结构 ----------------

    private fun imageObject(img: Embedded): ByteArray {
        val dict = buildString {
            append("<< /Type /XObject /Subtype /Image ")
            append("/Width ${img.width} /Height ${img.height} ")
            append("/ColorSpace /${img.colorSpace} /BitsPerComponent 8 ")
            append("/Filter /${img.filter} /Length ${img.data.size} ")
            append(">>")
        }
        return streamObject(dict, img.data)
    }

    private fun streamObject(dict: String, data: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream(data.size + 128)
        bos.write(dict.toByteArray(Charsets.US_ASCII))
        bos.write("\nstream\n".toByteArray(Charsets.US_ASCII))
        bos.write(data)
        bos.write("\nendstream".toByteArray(Charsets.US_ASCII))
        return bos.toByteArray()
    }

    /** 写 xref + trailer，得到结构合法的 PDF */
    private fun writePdf(file: File, objs: List<Pair<Int, ByteArray>>) {
        FileOutputStream(file).use { fos ->
            val offsets = HashMap<Int, Long>()
            var pos = 0L

            fun write(data: ByteArray) {
                fos.write(data)
                pos += data.size
            }

            fun writeText(s: String) = write(s.toByteArray(Charsets.US_ASCII))

            writeText("%PDF-1.4\n")
            // 二进制标记，提示查看器这是二进制文件
            write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

            for ((id, body) in objs) {
                offsets[id] = pos
                writeText("$id 0 obj\n")
                write(body)
                writeText("\nendobj\n")
            }

            val maxId = objs.maxOf { it.first }
            val xrefAt = pos
            writeText("xref\n0 ${maxId + 1}\n")
            writeText("0000000000 65535 f \n")
            for (i in 1..maxId) {
                val off = offsets[i]
                if (off != null) writeText("%010d 00000 n \n".format(off))
                else writeText("0000000000 65535 f \n")
            }
            writeText("trailer\n<< /Size ${maxId + 1} /Root 1 0 R >>\n")
            writeText("startxref\n$xrefAt\n%%EOF\n")
        }
    }

    private fun fmt(v: Float): String {
        val r = (v * 1000).toInt() / 1000.0
        return String.format("%.3f", r)
    }
}
