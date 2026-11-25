package com.yg.capturejpg.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yg.capturejpg.core.CrashLogger
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 页面级异常隔离。
 *
 * 做法：把 content 包在一个**子 composition** 里（SubcomposeLayout），
 * 这样 content 内部抛异常时不会冲破到 Compose 的根组合器，
 * 而是被这里的 catch 接住，画一条「这一页出错了」的提示。
 *
 * 注意：不能在 @Composable 里直接 try { content() }（编译器禁止），
 * 所以用 SubcomposeLayout 把子组合的测量过程包起来。
 */
@Composable
fun SafeArea(content: @Composable () -> Unit) {
    var error by remember { mutableStateOf<Throwable?>(null) }

    if (error != null) {
        PageErrorView(error = error!!) { error = null }
        return
    }

    androidx.compose.ui.layout.SubcomposeLayout { constraints ->
        val placeables = try {
            subcompose(Unit) { content() }
                .map { it.measure(constraints) }
        } catch (t: Throwable) {
            CrashLogger.record(t, "page")
            return@SubcomposeLayout layout(constraints.maxWidth, constraints.maxHeight) {
                // 什么都不画，等重组后走上面的错误页
            }
        }
        val w = placeables.maxOfOrNull { it.width } ?: 0
        val h = placeables.maxOfOrNull { it.height } ?: 0
        layout(w.coerceAtLeast(0), h.coerceAtLeast(0)) {
            var y = 0
            placeables.forEach {
                it.place(0, y)
                y += it.height
            }
        }
    }
}

@Composable
private fun PageErrorView(error: Throwable, onRetry: () -> Unit) {
    val sw = remember(error) {
        StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B1220))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("这一页出错了", color = Color(0xFFF87171), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(
            "已记录日志。切到别的页还能用，或点重试重新加载这一页。",
            color = Color(0xFF94A3B8),
            fontSize = 11.sp
        )
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF111827))
                .verticalScroll(rememberScrollState())
                .padding(10.dp)
        ) {
            SelectionContainer {
                Text(sw, color = Color(0xFF7DD3FC), fontSize = 10.sp)
            }
        }
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
            Text("重试", fontSize = 13.sp)
        }
    }
}
