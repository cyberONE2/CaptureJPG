package com.yg.capturejpg.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.yg.capturejpg.App
import com.yg.capturejpg.GrabService
import kotlinx.coroutines.flow.StateFlow

/**
 * 悬浮窗：抓包时贴在最上层。
 * 收起态是一个小药丸（显示已抓张数），点开是控制面板：
 *   停止 / 预览 / 生成 PDF / 清空，外加实时状态行。
 */
class OverlayController(private val ctx: Context) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: FrameLayout? = null
    private var pill: TextView? = null
    private var panel: LinearLayout? = null
    private var statusText: TextView? = null
    private var expanded = false

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = 24
        y = 320
    }

    val isShowing: Boolean get() = root != null

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (root != null) return
        val container = FrameLayout(ctx)

        val p = TextView(ctx).apply {
            text = "● 抓图中"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rounded(0xE6111827.toInt(), dp(22).toFloat(), 0xFF38BDF8.toInt())
        }

        val pane = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(0xF21F2937.toInt(), dp(14).toFloat(), 0xFF38BDF8.toInt())
            visibility = View.GONE
        }

        statusText = TextView(ctx).apply {
            setTextColor(0xFFCBD5E1.toInt())
            textSize = 11f
            text = "就绪"
            setPadding(0, 0, 0, dp(8))
        }
        pane.addView(statusText)

        pane.addView(row(
            btn("停止") { GrabService.stop(ctx) },
            btn("预览") { GrabService.openApp(ctx, GrabService.DEST_PREVIEW) }
        ))
        pane.addView(spacer())
        pane.addView(row(
            btn("生成PDF") { GrabService.openApp(ctx, GrabService.DEST_EXPORT) },
            btn("清空", danger = true) { GrabService.clearAll(ctx) }
        ))

        container.addView(p, FrameLayout.LayoutParams(-2, -2))
        container.addView(pane, FrameLayout.LayoutParams(dp(190), -2).apply { topMargin = dp(44) })

        pill = p
        panel = pane
        root = container

        runCatching { wm.addView(container, params) }

        // 只在药丸上处理拖动/点击，面板里的按钮保持正常点击
        p.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var dragging = false

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY
                        startX = params.x; startY = params.y
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - downX).toInt()
                        val dy = (e.rawY - downY).toInt()
                        if (kotlin.math.abs(dx) > dp(6) || kotlin.math.abs(dy) > dp(6)) dragging = true
                        if (dragging) {
                            params.x = (startX + dx).coerceAtLeast(0)
                            params.y = (startY + dy).coerceAtLeast(0)
                            runCatching { wm.updateViewLayout(container, params) }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragging) toggle()
                        return true
                    }
                }
                return false
            }
        })

        bindState()
    }

    fun hide() {
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        pill = null
        panel = null
    }

    private fun toggle() {
        expanded = !expanded
        panel?.visibility = if (expanded) View.VISIBLE else View.GONE
        refreshPillText()
    }

    private fun refreshPillText() {
        val s = App.state.stats.value
        val r = App.state.running.value
        pill?.text = when {
            expanded -> "▾ 收起"
            r -> "● ${s.captured}"
            else -> "○ ${s.captured}"
        }
    }

    private fun bindState() {
        val stats: StateFlow<com.yg.capturejpg.GrabStats> = App.state.stats
        val running = App.state.running
        // 轻量轮询，避免在悬浮窗里持有 Compose 作用域
        val tick = object : Runnable {
            override fun run() {
                if (root == null) return
                val s = stats.value
                refreshPillText()
                statusText?.text = buildString {
                    append(if (running.value) "抓包中" else "已停止")
                    append(" · 已抓 ${s.captured}")
                    append(" · 跳过 ${s.dropped}")
                    append("\n")
                    append("${(s.bytes / 1024.0 / 1024.0).let { String.format("%.2f", it) }} MB")
                }
                root?.postDelayed(this, 700)
            }
        }
        root?.post(tick)
    }

    private fun btn(text: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = rounded(
                if (danger) 0xFF7F1D1D.toInt() else 0xFF334155.toInt(),
                dp(10).toFloat(),
                0x00000000
            )
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }

    private fun row(vararg views: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        for (v in views) {
            addView(v, (v.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(0, -2, 1f))
            if (v !== views.last()) addView(View(ctx), LinearLayout.LayoutParams(dp(8), dp(1)))
        }
    }

    private fun spacer() = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(8))
    }

    private fun rounded(color: Int, radius: Float, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun dp(v: Int): Int = (ctx.resources.displayMetrics.density * v).toInt()
}
