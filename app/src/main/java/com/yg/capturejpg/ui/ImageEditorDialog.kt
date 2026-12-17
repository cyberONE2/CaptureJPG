package com.yg.capturejpg.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yg.capturejpg.core.ImageEditor
import java.io.File

/** 编辑器模式 */
private enum class EditorMode { CROP, MASK_DRAG, MASK_BOX, DOODLE }

/** 裁剪框默认：图片最左边，宽 1/2，高满 */
private val CROP_DEFAULT = Rect(0f, 0f, 0.5f, 1f)

/** 白块遮罩2 默认：图片最下面，宽满，高 1/3 */
private val BOX_DEFAULT = Rect(0f, 2f / 3f, 1f, 1f)

/**
 * 图片编辑器，四种工具：
 * - 裁剪：框内保留
 * - 白块遮罩：拖出多个白块，或用笔画
 * - 白块遮罩2：一个可移动、可调边界的白块
 * - 涂白：手指涂抹
 *
 * 所有坐标以比例（0~1）保存，应用到原图时再换算成像素，与预览尺寸无关。
 */
@Composable
fun ImageEditorDialog(
    file: File,
    onDismiss: () -> Unit,
    onDone: (ops: List<ImageEditor.Op>) -> Unit,
    /** 只显示「裁剪」一种工具（批量裁剪用） */
    cropOnly: Boolean = false,
    /** 顶部标题（批量操作时显示「批量裁剪 · N 张」） */
    title: String? = null
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var mode by remember { mutableStateOf(EditorMode.CROP) }
    LaunchedEffect(cropOnly) { if (cropOnly) mode = EditorMode.CROP }

    var cropRect by remember { mutableStateOf(CROP_DEFAULT) }
    var boxRect by remember { mutableStateOf(BOX_DEFAULT) }

    // 只有用户真的动过，才在应用时生效；否则默认框会把图裁掉或盖住
    var cropTouched by remember { mutableStateOf(false) }
    var boxTouched by remember { mutableStateOf(false) }

    val whiteRects = remember { mutableStateListOf<Rect>() }
    val strokes = remember { mutableStateListOf<List<Offset>>() }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    // 只用于预览显示；坐标是比例，降采样不影响最终裁剪/遮罩的位置精度
    val bmp = remember(file.absolutePath, file.lastModified()) {
        runCatching { decodeSampledForEdit(file, 2048) }.getOrNull()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B1220))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (title != null) title
                    else when (mode) {
                        EditorMode.CROP -> "裁剪"
                        EditorMode.MASK_DRAG -> "白块遮罩（涂抹）"
                        EditorMode.MASK_BOX -> "白块遮罩2（可拖动调整）"
                        EditorMode.DOODLE -> "涂白（手指涂抹）"
                    },
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("取消", fontSize = 13.sp) }
            }

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF111827))
                    .onSizeChanged { canvasSize = it }
            ) {
                if (bmp == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("图片解码失败", color = Color(0xFF64748B), fontSize = 13.sp)
                    }
                } else {
                    val imgRect = remember(canvasSize, bmp.width, bmp.height) {
                        fitRect(canvasSize, bmp.width, bmp.height)
                    }

                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )

                    Canvas(
                        Modifier
                            .fillMaxSize()
                            .pointerInput(mode, imgRect) {
                                when (mode) {
                                    EditorMode.CROP -> rectGesture(
                                        imgRect = imgRect,
                                        current = { cropRect },
                                        onNew = { start ->
                                            cropTouched = true
                                            cropRect = Rect(start.x, start.y, start.x, start.y)
                                        },
                                        onUpdate = { r ->
                                            cropTouched = true
                                            cropRect = r
                                        }
                                    )
                                    EditorMode.MASK_BOX -> rectGesture(
                                        imgRect = imgRect,
                                        current = { boxRect },
                                        onNew = { start ->
                                            boxTouched = true
                                            boxRect = Rect(start.x, start.y, start.x, start.y)
                                        },
                                        onUpdate = { r ->
                                            boxTouched = true
                                            boxRect = r
                                        }
                                    )
                                    EditorMode.MASK_DRAG -> awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        val p = toRatio(down.position, imgRect)
                                        var idx = -1
                                        runCatching {
                                            whiteRects.add(Rect(p.x, p.y, p.x, p.y))
                                            idx = whiteRects.lastIndex
                                        }
                                        down.consume()
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!ch.pressed) break
                                            ch.consume()
                                            val q = toRatio(ch.position, imgRect)
                                            // 越界保护：列表可能已被「删掉最后一个」改过
                                            runCatching {
                                                if (idx in whiteRects.indices) {
                                                    val r = whiteRects[idx]
                                                    whiteRects[idx] =
                                                        normalize(Rect(r.left, r.top, q.x, q.y))
                                                }
                                            }
                                        }
                                    }
                                    EditorMode.DOODLE -> awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        val p = toRatio(down.position, imgRect)
                                        var idx = -1
                                        runCatching {
                                            strokes.add(listOf(Offset(p.x, p.y)))
                                            idx = strokes.lastIndex
                                        }
                                        down.consume()
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!ch.pressed) break
                                            ch.consume()
                                            val q = toRatio(ch.position, imgRect)
                                            runCatching {
                                                if (idx in strokes.indices) {
                                                    strokes[idx] = strokes[idx] + Offset(q.x, q.y)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                    ) {
                        fun rectToScreen(r: Rect): Rect = Rect(
                            imgRect.left + r.left * imgRect.width,
                            imgRect.top + r.top * imgRect.height,
                            imgRect.left + r.right * imgRect.width,
                            imgRect.top + r.bottom * imgRect.height
                        )

                        // 白块遮罩（多次拖出的）
                        val whiteSnapshot = runCatching { whiteRects.toList() }.getOrDefault(emptyList())
                        whiteSnapshot.forEach { r ->
                            val s = rectToScreen(r)
                            drawRect(
                                color = Color.White,
                                topLeft = Offset(s.left, s.top),
                                size = Size(s.width.coerceAtLeast(0f), s.height.coerceAtLeast(0f))
                            )
                            drawRect(
                                color = Color(0xFF38BDF8),
                                topLeft = Offset(s.left, s.top),
                                size = Size(s.width.coerceAtLeast(0f), s.height.coerceAtLeast(0f)),
                                style = Stroke(width = 2f)
                            )
                        }

                        // 白块遮罩2（唯一、可拖动）
                        if (boxTouched) {
                            val s = rectToScreen(boxRect)
                            drawRect(
                                color = Color.White,
                                topLeft = Offset(s.left, s.top),
                                size = Size(s.width.coerceAtLeast(0f), s.height.coerceAtLeast(0f))
                            )
                            drawRect(
                                color = Color(0xFFF59E0B),
                                topLeft = Offset(s.left, s.top),
                                size = Size(s.width.coerceAtLeast(0f), s.height.coerceAtLeast(0f)),
                                style = Stroke(width = 2f)
                            )
                        }

                        // 涂鸦
                        val brush = (imgRect.width * 0.03f).coerceAtLeast(4f)
                        val strokeSnapshot = runCatching { strokes.toList() }.getOrDefault(emptyList())
                        strokeSnapshot.forEach { stroke ->
                            for (i in 1 until stroke.size) {
                                drawLine(
                                    color = Color.White,
                                    start = Offset(
                                        imgRect.left + stroke[i - 1].x * imgRect.width,
                                        imgRect.top + stroke[i - 1].y * imgRect.height
                                    ),
                                    end = Offset(
                                        imgRect.left + stroke[i].x * imgRect.width,
                                        imgRect.top + stroke[i].y * imgRect.height
                                    ),
                                    strokeWidth = brush
                                )
                            }
                        }

                        // 裁剪框 / 遮罩2 的框线与手柄
                        val active: Rect? = when (mode) {
                            EditorMode.CROP -> cropRect
                            EditorMode.MASK_BOX -> boxRect
                            else -> null
                        }
                        if (active != null) {
                            val s = rectToScreen(active)
                            val lineColor = if (mode == EditorMode.CROP) Color(0xFF38BDF8)
                            else Color(0xFFF59E0B)

                            if (mode == EditorMode.CROP) {
                                val dim = Color(0x99000000)
                                drawRect(dim, Offset(imgRect.left, imgRect.top),
                                    Size(imgRect.width, (s.top - imgRect.top).coerceAtLeast(0f)))
                                drawRect(dim, Offset(imgRect.left, s.bottom),
                                    Size(imgRect.width, (imgRect.bottom - s.bottom).coerceAtLeast(0f)))
                                drawRect(dim, Offset(imgRect.left, s.top),
                                    Size((s.left - imgRect.left).coerceAtLeast(0f), s.height))
                                drawRect(dim, Offset(s.right, s.top),
                                    Size((imgRect.right - s.right).coerceAtLeast(0f), s.height))
                            }

                            drawRect(
                                color = lineColor,
                                topLeft = Offset(s.left, s.top),
                                size = Size(s.width.coerceAtLeast(0f), s.height.coerceAtLeast(0f)),
                                style = Stroke(width = 2f)
                            )

                            val hs = 14f
                            listOf(
                                Offset(s.left, s.top), Offset(s.right, s.top),
                                Offset(s.left, s.bottom), Offset(s.right, s.bottom)
                            ).forEach { c ->
                                drawRect(
                                    color = lineColor,
                                    topLeft = Offset(c.x - hs / 2, c.y - hs / 2),
                                    size = Size(hs, hs)
                                )
                            }

                            for (i in 1..2) {
                                val gx = s.left + s.width * i / 3f
                                val gy = s.top + s.height * i / 3f
                                drawLine(lineColor.copy(alpha = 0.35f), Offset(gx, s.top), Offset(gx, s.bottom), 1f)
                                drawLine(lineColor.copy(alpha = 0.35f), Offset(s.left, gy), Offset(s.right, gy), 1f)
                            }
                        }
                    }
                }
            }

            // 工具选择（批量裁剪只保留裁剪）
            if (!cropOnly) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ToolChip("裁剪", mode == EditorMode.CROP, Modifier.weight(1f)) { mode = EditorMode.CROP }
                    ToolChip("白块遮罩", mode == EditorMode.MASK_DRAG, Modifier.weight(1f)) { mode = EditorMode.MASK_DRAG }
                    ToolChip("白块遮罩2", mode == EditorMode.MASK_BOX, Modifier.weight(1f)) { mode = EditorMode.MASK_BOX }
                    ToolChip("涂白", mode == EditorMode.DOODLE, Modifier.weight(1f)) { mode = EditorMode.DOODLE }
                }
            } else {
                ToolChip("裁剪", true, Modifier.fillMaxWidth()) { mode = EditorMode.CROP }
            }

            Text(
                when (mode) {
                    EditorMode.CROP ->
                        "框内保留：拖框中间移动，拖四角/四边改大小，框外拖动重新起框。默认取左半边"
                    EditorMode.MASK_DRAG ->
                        "在需要盖住的地方拖出白色方块，可拖多个"
                    EditorMode.MASK_BOX ->
                        "拖框中间移动，拖四角/四边改大小。默认盖住底部 1/3"
                    EditorMode.DOODLE ->
                        "手指划过的地方会被涂白"
                },
                color = Color(0xFF64748B),
                fontSize = 11.sp
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        when (mode) {
                            EditorMode.CROP -> {
                                cropRect = CROP_DEFAULT
                                cropTouched = false
                            }
                            EditorMode.MASK_BOX -> {
                                boxRect = BOX_DEFAULT
                                boxTouched = false
                            }
                            EditorMode.MASK_DRAG ->
                                if (whiteRects.isNotEmpty()) whiteRects.removeAt(whiteRects.lastIndex)
                            EditorMode.DOODLE ->
                                if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex)
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        when (mode) {
                            EditorMode.CROP -> "重置裁剪"
                            EditorMode.MASK_BOX -> "重置遮罩"
                            EditorMode.MASK_DRAG -> "删掉最后一个"
                            EditorMode.DOODLE -> "撤销一笔"
                        },
                        fontSize = 12.sp
                    )
                }
                Button(
                    onClick = {
                        val ops = mutableListOf<ImageEditor.Op>()

                        // 顺序：先裁剪，再盖白块，顺序影响结果，符合直觉
                        if (cropTouched) {
                            val r = normalize(cropRect)
                            val full = r.left < 0.005f && r.top < 0.005f &&
                                r.right > 0.995f && r.bottom > 0.995f
                            if (!full && r.right - r.left > 0.005f && r.bottom - r.top > 0.005f) {
                                ops.add(ImageEditor.Op.Crop(r.left, r.top, r.right, r.bottom))
                            }
                        }
                        if (boxTouched) {
                            val r = normalize(boxRect)
                            if (r.right - r.left > 0.005f && r.bottom - r.top > 0.005f) {
                                ops.add(ImageEditor.Op.WhiteRect(r.left, r.top, r.right, r.bottom))
                            }
                        }
                        whiteRects.forEach { wr ->
                            val r = normalize(wr)
                            if (r.right - r.left > 0.005f && r.bottom - r.top > 0.005f) {
                                ops.add(ImageEditor.Op.WhiteRect(r.left, r.top, r.right, r.bottom))
                            }
                        }
                        if (strokes.isNotEmpty()) {
                            ops.add(
                                ImageEditor.Op.Doodle(
                                    strokes.map { st -> st.map { it.x to it.y } }
                                )
                            )
                        }

                        if (ops.isEmpty()) {
                            // 没有可应用的修改：给出提示，不直接关掉（批量裁剪时尤其容易误触）
                            android.widget.Toast.makeText(
                                ctx, "还没有改动：请先拖出要保留的区域", android.widget.Toast.LENGTH_SHORT
                            ).show()
                        } else onDone(ops)
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8))
                ) { Text("应用", fontSize = 13.sp, color = Color(0xFF0B1220)) }
            }
        }
    }
}

/**
 * 通用的「矩形框」手势：拖动内部平移，拖动四角/四边调整，框外按下重新起框。
 * 裁剪框和白块遮罩2 共用这套逻辑。
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.rectGesture(
    imgRect: Rect,
    current: () -> Rect,
    onNew: (Offset) -> Unit,
    onUpdate: (Rect) -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val p0 = toRatio(down.position, imgRect)
        val handle = hitTest(p0, current())
        val startRect = current()

        if (handle == CropHandle.NONE) onNew(p0)
        down.consume()

        while (true) {
            val ev = awaitPointerEvent()
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
            if (!ch.pressed) break
            ch.consume()
            val p = toRatio(ch.position, imgRect)
            val next = if (handle == CropHandle.NONE) {
                normalize(Rect(p0.x, p0.y, p.x, p.y))
            } else {
                applyDrag(startRect, p0, p, handle)
            }
            onUpdate(next)
        }
    }
}

@Composable
private fun ToolChip(
    text: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Color(0xFF1E3A5F) else Color(0xFF161F2F))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = if (active) Color(0xFF38BDF8) else Color(0xFF94A3B8),
            fontSize = 12.sp
        )
    }
}

/** 裁剪框的手柄类型 */
private enum class CropHandle {
    NONE, MOVE, LEFT, TOP, RIGHT, BOTTOM, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
}

/** 判定按下的位置落在框的哪个部位（边、角、内部、外部） */
private fun hitTest(p: Offset, r: Rect): CropHandle {
    val tol = 0.05f
    val inside = p.x in r.left..r.right && p.y in r.top..r.bottom
    val nearL = kotlin.math.abs(p.x - r.left) < tol
    val nearR = kotlin.math.abs(p.x - r.right) < tol
    val nearT = kotlin.math.abs(p.y - r.top) < tol
    val nearB = kotlin.math.abs(p.y - r.bottom) < tol

    if (nearL && nearT) return CropHandle.TOP_LEFT
    if (nearR && nearT) return CropHandle.TOP_RIGHT
    if (nearL && nearB) return CropHandle.BOTTOM_LEFT
    if (nearR && nearB) return CropHandle.BOTTOM_RIGHT

    if (nearL && p.y in (r.top - tol)..(r.bottom + tol)) return CropHandle.LEFT
    if (nearR && p.y in (r.top - tol)..(r.bottom + tol)) return CropHandle.RIGHT
    if (nearT && p.x in (r.left - tol)..(r.right + tol)) return CropHandle.TOP
    if (nearB && p.x in (r.left - tol)..(r.right + tol)) return CropHandle.BOTTOM

    return if (inside) CropHandle.MOVE else CropHandle.NONE
}

/** 按手柄类型移动/拉伸，返回新框（不越界） */
private fun applyDrag(start: Rect, anchor: Offset, now: Offset, handle: CropHandle): Rect {
    val dx = now.x - anchor.x
    val dy = now.y - anchor.y
    var l = start.left
    var t = start.top
    var r = start.right
    var b = start.bottom

    when (handle) {
        CropHandle.MOVE -> {
            val w = start.width
            val h = start.height
            l = (start.left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
            t = (start.top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
            r = l + w
            b = t + h
        }
        CropHandle.LEFT -> l = start.left + dx
        CropHandle.RIGHT -> r = start.right + dx
        CropHandle.TOP -> t = start.top + dy
        CropHandle.BOTTOM -> b = start.bottom + dy
        CropHandle.TOP_LEFT -> { l = start.left + dx; t = start.top + dy }
        CropHandle.TOP_RIGHT -> { r = start.right + dx; t = start.top + dy }
        CropHandle.BOTTOM_LEFT -> { l = start.left + dx; b = start.bottom + dy }
        CropHandle.BOTTOM_RIGHT -> { r = start.right + dx; b = start.bottom + dy }
        CropHandle.NONE -> {}
    }
    return normalize(Rect(l, t, r, b))
}

/** 保证 left<=right、top<=bottom，并夹在 0~1 内；不做最小尺寸强制，以免拖动边界被卡住 */
private fun normalize(r: Rect): Rect = Rect(
    minOf(r.left, r.right).coerceIn(0f, 1f),
    minOf(r.top, r.bottom).coerceIn(0f, 1f),
    maxOf(r.left, r.right).coerceIn(0f, 1f),
    maxOf(r.top, r.bottom).coerceIn(0f, 1f)
)

/** ContentScale.Fit 下图片在画布中的实际显示矩形 */
private fun fitRect(canvas: IntSize, imgW: Int, imgH: Int): Rect {
    if (canvas.width == 0 || canvas.height == 0 || imgW <= 0 || imgH <= 0) {
        return Rect(0f, 0f, 1f, 1f)
    }
    val scale = minOf(canvas.width.toFloat() / imgW, canvas.height.toFloat() / imgH)
    val w = imgW * scale
    val h = imgH * scale
    val left = (canvas.width - w) / 2f
    val top = (canvas.height - h) / 2f
    return Rect(left, top, left + w, top + h)
}

/** 屏幕坐标 → 图片内比例坐标 */
private fun toRatio(pos: Offset, imgRect: Rect): Offset {
    if (imgRect.width <= 0f || imgRect.height <= 0f) return Offset.Zero
    return Offset(
        ((pos.x - imgRect.left) / imgRect.width).coerceIn(0f, 1f),
        ((pos.y - imgRect.top) / imgRect.height).coerceIn(0f, 1f)
    )
}

/** 编辑器预览用：按最大边长降采样，避免大图 OOM */
private fun decodeSampledForEdit(file: File, maxSide: Int): android.graphics.Bitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxSide || bounds.outHeight / (sample * 2) >= maxSide) {
        sample *= 2
    }
    return android.graphics.BitmapFactory.decodeFile(
        file.absolutePath,
        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    )
}
