package com.yg.capturejpg.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.io.File

/**
 * 图片编辑：裁剪、白色遮罩、手绘涂鸦。
 * 全部在原始像素上操作，输出新文件，原图由调用方决定是否删除。
 */
object ImageEditor {

    /** 一次编辑操作 */
    sealed class Op {
        /** 矩形裁剪（比例 0~1，相对图片尺寸） */
        data class Crop(val left: Float, val top: Float, val right: Float, val bottom: Float) : Op()
        /** 画白色矩形（比例 0~1） */
        data class WhiteRect(val left: Float, val top: Float, val right: Float, val bottom: Float) : Op()
        /** 手绘涂鸦，坐标是比例 0~1，避免不同分辨率问题 */
        data class Doodle(val strokes: List<List<Pair<Float, Float>>>, val widthRatio: Float = 0.03f) : Op()
    }

    /**
     * 应用编辑并写到新文件。
     * @param out 目标文件
     * @return 是否成功
     */
    fun apply(src: File, out: File, ops: List<Op>): Boolean {
        // 大图可能直接 OOM，这里解不出来就返回 false，由界面提示，不让进程崩掉
        var bmp = runCatching { BitmapFactory.decodeFile(src.absolutePath) }.getOrNull() ?: return false
        try {
            for (op in ops) {
                bmp = when (op) {
                    is Op.Crop -> crop(bmp, op)
                    is Op.WhiteRect -> whiteRect(bmp, op)
                    is Op.Doodle -> doodle(bmp, op)
                } ?: return false
            }
            val ext = out.extension.lowercase()
            val fmt = when (ext) {
                "png" -> Bitmap.CompressFormat.PNG
                "webp" -> if (android.os.Build.VERSION.SDK_INT >= 30)
                    Bitmap.CompressFormat.WEBP_LOSSY
                else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
                else -> Bitmap.CompressFormat.JPEG
            }
            out.outputStream().use { fos ->
                bmp.compress(fmt, 95, fos)
            }
            return out.length() > 0
        } finally {
            bmp.recycle()
        }
    }

    /** 拿到一张可写的位图：本身可变就原地用，否则才复制一份 */
    private fun ensureMutable(src: Bitmap): Bitmap =
        if (src.isMutable && src.config == Bitmap.Config.ARGB_8888) src
        else src.copy(Bitmap.Config.ARGB_8888, true) ?: src

    private fun crop(src: Bitmap, op: Op.Crop): Bitmap? {
        val w = src.width
        val h = src.height
        val l = (op.left.coerceIn(0f, 1f) * w).toInt()
        val t = (op.top.coerceIn(0f, 1f) * h).toInt()
        val r = (op.right.coerceIn(0f, 1f) * w).toInt()
        val b = (op.bottom.coerceIn(0f, 1f) * h).toInt()
        val rw = (r - l).coerceAtLeast(1)
        val rh = (b - t).coerceAtLeast(1)
        if (l >= w || t >= h) return null
        val out = Bitmap.createBitmap(src, l, t, rw.coerceAtMost(w - l), rh.coerceAtMost(h - t))
        return out
    }

    private fun whiteRect(src: Bitmap, op: Op.WhiteRect): Bitmap {
        val out = ensureMutable(src)
        val canvas = Canvas(out)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        canvas.drawRect(
            RectF(
                op.left.coerceIn(0f, 1f) * out.width,
                op.top.coerceIn(0f, 1f) * out.height,
                op.right.coerceIn(0f, 1f) * out.width,
                op.bottom.coerceIn(0f, 1f) * out.height
            ),
            paint
        )
        return out
    }

    private fun doodle(src: Bitmap, op: Op.Doodle): Bitmap {
        val out = ensureMutable(src)
        val canvas = Canvas(out)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = (op.widthRatio * out.width).coerceAtLeast(2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }
        for (stroke in op.strokes) {
            if (stroke.size < 2) {
                if (stroke.size == 1) {
                    canvas.drawCircle(
                        stroke[0].first * out.width,
                        stroke[0].second * out.height,
                        paint.strokeWidth / 2f,
                        paint
                    )
                }
                continue
            }
            val p = Path()
            p.moveTo(stroke[0].first * out.width, stroke[0].second * out.height)
            for (i in 1 until stroke.size) {
                p.lineTo(stroke[i].first * out.width, stroke[i].second * out.height)
            }
            canvas.drawPath(p, paint)
        }
        return out
    }
}
