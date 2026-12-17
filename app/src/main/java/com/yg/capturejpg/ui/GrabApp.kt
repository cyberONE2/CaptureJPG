package com.yg.capturejpg.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.ExperimentalFoundationApi
import com.yg.capturejpg.App
import com.yg.capturejpg.core.CaptureMode
import com.yg.capturejpg.core.HostFilter
import com.yg.capturejpg.core.ImageType
import com.yg.capturejpg.core.ImageEditor
import com.yg.capturejpg.core.NameCleaner
import com.yg.capturejpg.core.PdfPageMode
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.PrivBackend
import com.yg.capturejpg.core.SaveFormat
import com.yg.capturejpg.core.Storage
import com.yg.capturejpg.core.XkwShot
import com.yg.capturejpg.mitm.CertSetup
import kotlinx.coroutines.launch
import java.io.File

private val Bg = Color(0xFF0B1220)
private val CardBg = Color(0xFF161F2F)
private val Accent = Color(0xFF38BDF8)
private val Soft = Color(0xFF94A3B8)

@Composable
fun GrabTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            background = Bg,
            surface = CardBg,
            onSurface = Color(0xFFE2E8F0)
        )
    ) { content() }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GrabApp(
    ctx: Context,
    initialTab: Int,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRefreshPriv: () -> Unit,
    onReadClipboard: () -> String,
    onBuildPdf: (String, PdfPageMode, Int, (File?) -> Unit) -> Unit,
    onSharePdf: (File) -> Unit,
    onClearAll: () -> Unit,
    onOpenTarget: () -> Unit,
    onRequestAllFiles: () -> Unit,
    onHasAllFiles: () -> Boolean,
    onFixProxy: () -> Unit
) {
    GrabTheme {
        val tabs = listOf("抓包", "预览", "导出", "设置")
        val pagerState = rememberPagerState(initialPage = initialTab.coerceIn(0, tabs.lastIndex)) { tabs.size }
        val scope = rememberCoroutineScope()

        LaunchedEffect(initialTab) {
            val target = initialTab.coerceIn(0, tabs.lastIndex)
            if (pagerState.currentPage != target) pagerState.animateScrollToPage(target)
        }

        Scaffold(
            containerColor = Bg,
            topBar = {
                ScrollableTabRow(
                    selectedTabIndex = pagerState.currentPage,
                    containerColor = Bg,
                    contentColor = Accent,
                    edgePadding = 8.dp
                ) {
                    tabs.forEachIndexed { i, t ->
                        Tab(
                            selected = pagerState.currentPage == i,
                            onClick = { scope.launch { pagerState.animateScrollToPage(i) } }
                        ) {
                            Text(t, fontSize = 14.sp, modifier = Modifier.padding(vertical = 12.dp))
                        }
                    }
                }
            }
        ) { pad ->
            // 四个页面左右滑动切换
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.padding(pad).fillMaxSize(),
                beyondBoundsPageCount = 1
            ) { page ->
                // 每个页面单独兜底：某一页出错只坏那一页，不会整个应用退出
                SafeArea {
                    when (page) {
                        0 -> CaptureScreen(
                            onStart, onStop, onRequestOverlay, onRefreshPriv, onOpenTarget,
                            onRequestAllFiles, onHasAllFiles, onFixProxy
                        )
                        1 -> PreviewScreen()
                        2 -> ExportScreen(ctx, onReadClipboard, onBuildPdf, onSharePdf, onClearAll)
                        else -> SettingsScreen(onRequestAllFiles)
                    }
                }
            }
        }
    }
}

/* ==================== 抓包页 ==================== */

@Composable
private fun CaptureScreen(
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRefreshPriv: () -> Unit,
    onOpenTarget: () -> Unit,
    onRequestAllFiles: () -> Unit,
    onHasAllFiles: () -> Boolean,
    onFixProxy: () -> Unit
) {
    // 首次进入时把启动断点日志并入运行日志（只做一次）
    val bootMerged = remember { mutableStateOf(false) }
    if (!bootMerged.value) {
        bootMerged.value = true
        runCatching {
            val startup = com.yg.capturejpg.core.StartupLog.read(App.self)
            if (startup.isNotBlank()) {
                startup.lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .asReversed()
                    .forEach { App.state.appendLog("启动 · $it") }
            }
        }
    }

    val running by App.state.running.collectAsState()
    val stats by App.state.stats.collectAsState()
    val priv by App.state.privilege.collectAsState()
    val log by App.state.log.collectAsState()
    val settings by Prefs.settings.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 抓包方式：下拉选择
        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var expanded by remember { mutableStateOf(false) }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("抓包方式", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Spacer(Modifier.weight(1f))
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF0F172A))
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            settings.captureMode.label,
                            color = Accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (expanded) "▲" else "▼",
                            color = Accent,
                            fontSize = 10.sp
                        )
                    }
                }

                Text(settings.captureMode.desc, color = Color(0xFF64748B), fontSize = 10.sp)

                // 展开后的选项
                if (expanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CaptureMode.entries.forEach { m ->
                            val active = settings.captureMode == m
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (active) Color(0xFF1E3A5F) else Color(0xFF0F172A))
                                    .clickable {
                                        Prefs.update { it.copy(captureMode = m) }
                                        expanded = false
                                    }
                                    .padding(10.dp)
                            ) {
                                Text(
                                    if (active) "◉ " else "○ ",
                                    color = if (active) Accent else Soft,
                                    fontSize = 13.sp
                                )
                                Column {
                                    Text(
                                        m.label,
                                        color = if (active) Color(0xFFE2E8F0) else Color(0xFF94A3B8),
                                        fontSize = 13.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                    Text(m.desc, color = Color(0xFF64748B), fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }

            }
        }

        // 上次崩溃信息
        val crash = remember { com.yg.capturejpg.core.CrashLogger.lastCrash() }
        if (!crash.isNullOrBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3B1216))) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "上次启动异常",
                        color = Color(0xFFF87171),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Column(
                        Modifier.height(150.dp).verticalScroll(rememberScrollState())
                    ) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(crash, color = Color(0xFFFCA5A5), fontSize = 10.sp)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                com.yg.capturejpg.core.CrashLogger.clear()
                                Toast.makeText(App.self, "已清除", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("清除", fontSize = 12.sp) }
                        OutlinedButton(
                            onClick = {
                                val cm = App.self.getSystemService(Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                                cm.setPrimaryClip(
                                    android.content.ClipData.newPlainText("crash", crash)
                                )
                                Toast.makeText(App.self, "已复制", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("复制", fontSize = 12.sp) }
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var privExpanded by remember { mutableStateOf(false) }   // 默认折叠
                Row(
                    Modifier.fillMaxWidth().clickable { privExpanded = !privExpanded },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("特权方式", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(8.dp))
                    Badge(
                        text = when (priv.backend) {
                            PrivBackend.ROOT -> "ROOT"
                            PrivBackend.NONE -> "无特权"
                        },
                        color = when (priv.backend) {
                            PrivBackend.ROOT -> Color(0xFF22C55E)
                            PrivBackend.NONE -> Color(0xFFEF4444)
                        }
                    )
                    Spacer(Modifier.weight(1f))
                    Text(if (privExpanded) "▲" else "▼", color = Soft, fontSize = 10.sp)
                }

                Text(priv.detail, color = Soft, fontSize = 12.sp)

                if (!privExpanded) {
                    // 折叠态：只留状态一行和检测按钮
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onRefreshPriv) { Text("重新检测", fontSize = 13.sp) }
                    }
                }

                if (privExpanded) {

                if (priv.backend == PrivBackend.NONE && priv.detail == "未检测") {
                    Text(
                        "点「重新检测」开始探测 root",
                        color = Color(0xFF64748B),
                        fontSize = 11.sp
                    )
                }

                priv.rootReport?.let { r ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        r.findings.forEach { f ->
                            Row {
                                Text(
                                    if (f.hit) "● " else "○ ",
                                    color = if (f.hit) Color(0xFF22C55E) else Color(0xFF475569),
                                    fontSize = 12.sp
                                )
                                Text("${f.suite}：${f.detail}", color = Soft, fontSize = 12.sp)
                            }
                        }
                    }
                }

                var diag by remember { mutableStateOf("") }
                val diagScope = rememberCoroutineScope()

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRefreshPriv) { Text("重新检测", fontSize = 13.sp) }
                    OutlinedButton(onClick = {
                        val r = CertSetup.install(App.self)
                        Toast.makeText(App.self, r.message, Toast.LENGTH_LONG).show()
                    }) { Text("装证书", fontSize = 13.sp) }
                }

                OutlinedButton(
                    onClick = {
                        diagScope.launch {
                            diag = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.yg.capturejpg.core.PrivilegeManager.deepDiagnose()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("深度诊断（需 root）", fontSize = 12.sp) }
                if (diag.isNotBlank()) {
                    Text(diag, color = Color(0xFF7DD3FC), fontSize = 11.sp)
                }
                }  // end if (privExpanded)
            }
        }

        Button(
            onClick = { if (running) onStop() else onStart() },
            modifier = Modifier.fillMaxWidth().height(54.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (running) Color(0xFFDC2626) else Accent
            ),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(
                if (running) Icons.Default.Stop else Icons.Default.PlayArrow,
                null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (running) "停止抓包" else "开始抓包并启动应用",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        var showFiles by remember { mutableStateOf(false) }

        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Stat("已抓", "${stats.captured}")
                Stat("跳过", "${stats.dropped}")
                Stat("体积", String.format("%.1f", stats.bytes / 1048576.0) + " MB")
                // 点磁盘 = 查看文件明细
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showFiles = true }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Stat(
                        "磁盘 ▸",
                        String.format("%.1f", Storage.sizeOnDisk() / 1048576.0) + " MB",
                        accent = true
                    )
                }
            }
        }

        if (showFiles) {
            FileListDialog(onClose = { showFiles = false })
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRequestOverlay, modifier = Modifier.weight(1f)) {
                Text("悬浮窗权限", fontSize = 13.sp)
            }
            OutlinedButton(onClick = onOpenTarget, modifier = Modifier.weight(1f)) {
                Text("打开目标应用", fontSize = 13.sp)
            }
        }

        // 代理方式会改系统全局代理；万一进程被杀没恢复，这里可以一键清掉
        if (settings.captureMode == CaptureMode.PROXY) {
            val curProxy = remember { mutableStateOf("") }
            LaunchedEffect(running) {
                curProxy.value = runCatching { com.yg.capturejpg.core.SystemProxy.currentValue() }.getOrDefault("")
            }
            val leftover = curProxy.value.trim().let {
                it.isNotBlank() && it != "null" && it != ":0"
            }
            if (leftover || com.yg.capturejpg.core.SystemProxy.isApplied()) {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3B2A12))) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "系统代理当前指向 ${curProxy.value.trim()}",
                            color = Color(0xFFF59E0B),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "代理进程没在运行时，这个设置会让微信 / 小程序等走系统代理的应用连不上网。点下面一键还原。",
                            color = Color(0xFFD6C3A5),
                            fontSize = 10.sp
                        )
                        Button(
                            onClick = {
                                onFixProxy()
                                curProxy.value = runCatching {
                                    com.yg.capturejpg.core.SystemProxy.currentValue()
                                }.getOrDefault("")
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B))
                        ) {
                            Text("修复系统代理（还原网络）", fontSize = 13.sp, color = Color(0xFF0B1220))
                        }
                    }
                }
            }
        }

        // 没有「所有文件访问」时提示并给入口
        if (!onHasAllFiles()) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3B2A12))) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "缺少「所有文件访问」权限",
                        color = Color(0xFFF59E0B),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "现在图片先存到备用目录 ${Storage.effectivePath()}。\n" +
                            "授予后即可直接写入 ${Storage.fullPath()}。",
                        color = Color(0xFFD6C3A5),
                        fontSize = 11.sp
                    )
                    Button(
                        onClick = onRequestAllFiles,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B))
                    ) { Text("去授权", fontSize = 13.sp, color = Color(0xFF0B1220)) }
                }
            }
        }

        Text("当前规则", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InfoRow(
                    if (Storage.isFallback()) "保存到（备用）" else "保存到",
                    Storage.effectivePath()
                )
                InfoRow("格式", settings.format.label)
                InfoRow("单张上限", if (settings.maxSizeMb <= 0) "不限" else "${settings.maxSizeMb} MB")
                InfoRow("最小体积", "${settings.minSizeKb} KB")
                InfoRow("抓取目标应用范围", settings.hostFilter.label)
                InfoRow("图片类型", settings.enabledTypes.sortedBy { it.ordinal }.joinToString("/") { it.label })
                InfoRow("端口", "127.0.0.1:${settings.proxyPort}")
                InfoRow("HTTPS", if (settings.captureHttps) "解密抓取" else "仅隧道")
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("运行日志", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { App.state.clearLog() }) { Text("清空", fontSize = 12.sp) }
        }
        // 日志高度：原来 180dp，翻 3 倍
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF0F172A))) {
            Column(
                Modifier.padding(12.dp).height(540.dp).verticalScroll(rememberScrollState())
            ) {
                if (log.isEmpty()) {
                    Text("暂无日志", color = Color(0xFF475569), fontSize = 12.sp)
                }
                // 长按可选中文字，整段或单行都能复制
                SelectionContainer {
                    Column {
                        log.forEach { line ->
                            LogRow(line)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * 单条日志：长按进入系统文字选择（可拖选、可只选片段），
 * 单击直接把整行复制到剪贴板。
 */
@Composable
private fun LogRow(line: String) {
    val ctx = LocalContext.current
    Text(
        line,
        color = Color(0xFF7DD3FC),
        fontSize = 11.sp,
        lineHeight = 15.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .clickable {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", line))
                Toast.makeText(ctx, "已复制这一行", Toast.LENGTH_SHORT).show()
            }
            .padding(vertical = 1.dp)
    )
}

/* ==================== 文件明细 ==================== */

/**
 * 点首页「磁盘」弹出：列出已抓的每个文件，
 * 显示序号、尺寸、体积、抓取时间、来源地址、完整本地路径，并可单条删除。
 */
@Composable
private fun FileListDialog(onClose: () -> Unit) {
    val shots by App.state.shots.collectAsState()
    val totalBytes = shots.sumOf { it.bytes }
    var expandedKey by remember { mutableStateOf<String?>(null) }

    Dialog(onDismissRequest = onClose) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CardBg)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("文件明细", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                Text(
                    "${shots.size} 个 · ${String.format("%.2f", totalBytes / 1048576.0)} MB",
                    color = Accent,
                    fontSize = 12.sp
                )
            }

            // 目录与可用空间
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(Storage.fullPath(), color = Color(0xFF7DD3FC), fontSize = 11.sp)
                val free = Storage.freeSpaceMb()
                Text(
                    "所在分区可用 ${free} MB · 私有副本 ${String.format("%.1f", Storage.sizeOnDisk() / 1048576.0)} MB",
                    color = Color(0xFF64748B),
                    fontSize = 10.sp
                )
            }

            HorizontalDivider(color = Color(0xFF1E293B))

            if (shots.isEmpty()) {
                Box(
                    Modifier.fillMaxWidth().height(160.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("还没有抓到任何文件", color = Color(0xFF64748B), fontSize = 13.sp)
                }
            } else {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    shots.forEach { s ->
                        val key = s.file.absolutePath
                        val open = expandedKey == key
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF0F172A))
                                .clickable { expandedKey = if (open) null else key }
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "#${s.index}",
                                    color = Accent,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    s.dim,
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 12.sp
                                )
                                Spacer(Modifier.weight(1f))
                                Text(s.sizeLabel, color = Color(0xFF4ADE80), fontSize = 12.sp)
                            }
                            Text(
                                java.text.SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm:ss",
                                    java.util.Locale.US
                                ).format(java.util.Date(s.millis)),
                                color = Color(0xFF64748B),
                                fontSize = 10.sp
                            )
                            Text(
                                if (open) key else s.file.name,
                                color = Color(0xFF94A3B8),
                                fontSize = 10.sp,
                                maxLines = if (open) 4 else 1
                            )
                            if (open) {
                                if (s.host.isNotBlank()) {
                                    Text(
                                        s.source,
                                        color = Color(0xFF38BDF8),
                                        fontSize = 10.sp,
                                        maxLines = 4
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        Storage.delete(s)
                                        App.state.setShots(Storage.all())
                                        expandedKey = null
                                    },
                                    contentPadding = PaddingValues(0.dp)
                                ) {
                                    Text("删除这个文件", color = Color(0xFFF87171), fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onClose, modifier = Modifier.weight(1f)) {
                    Text("关闭", fontSize = 13.sp)
                }
                if (shots.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            Storage.clearAll()
                            App.state.setShots(Storage.all())
                            App.state.resetStats()
                            onClose()
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF87171))
                    ) { Text("全部删除", fontSize = 13.sp) }
                }
            }
        }
    }
}

/* ==================== 预览页 ==================== */

/**
 * 预览页。
 *
 * 多选交互：
 * - 每张图右上角**常驻**一个勾选框，点一下即选中，不需要先进入「多选模式」
 * - 只要选中了至少一张，顶部就切换成操作栏：
 *   删除 / 批量裁剪 / 批量编辑 / 全选 / 取消
 * - 未选中任何图时，顶部显示总张数、切换列数
 *
 * 批量操作按固定顺序（列表顺序）逐张处理，界面上显示进度；
 * 裁剪/遮罩/涂鸦的操作坐标都是 0~1 的比例，所以同一组操作可以套用到不同尺寸的图片。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PreviewScreen() {
    val shots by App.state.shots.collectAsState()
    val settings by Prefs.settings.collectAsState()
    val columns = settings.previewColumns
    val scope = rememberCoroutineScope()
    var viewerIndex by remember { mutableIntStateOf(-1) }

    // 选中的文件名集合；非空即视为「多选状态」
    val selected = remember { mutableStateListOf<String>() }
    val selecting = selected.isNotEmpty()

    // 移动排序模式：movingName 为当前被移动的那张
    var movingName by remember { mutableStateOf<String?>(null) }
    var showLongPressMenu by remember { mutableStateOf<Int?>(null) }
    var editing by remember { mutableStateOf<XkwShot?>(null) }

    // 批量操作：待处理的文件名 + 是否只做裁剪
    var batchTargets by remember { mutableStateOf<List<String>>(emptyList()) }
    var batchCropOnly by remember { mutableStateOf(false) }

    // 进度：null = 没有在跑；Pair(已完成, 总数)
    var batchProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var batchResult by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    fun exitSelect() {
        selected.clear()
        movingName = null
    }

    // 选中的文件可能被删除或重排序，及时剔除不存在的
    LaunchedEffect(shots) {
        val names = shots.map { it.file.name }.toSet()
        selected.retainAll { it in names }
    }

    if (shots.isEmpty()) {
        EmptyHint("还没有抓到图片\n开始抓包后，在任意应用里翻一翻内容，图片会自动进来")
        return
    }
    if (viewerIndex >= shots.size) viewerIndex = shots.lastIndex
    if (movingName != null && shots.none { it.file.name == movingName }) movingName = null

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when {
                movingName != null -> {
                    Text("移动排序中", color = Color(0xFFF59E0B), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { movingName = null }) { Text("完成", color = Color(0xFF4ADE80), fontSize = 12.sp) }
                }
                selecting -> {
                    Text(
                        "已选 ${selected.size} / ${shots.size}",
                        color = Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        if (selected.size == shots.size) selected.clear()
                        else {
                            selected.clear()
                            selected.addAll(shots.map { it.file.name })
                        }
                    }) { Text(if (selected.size == shots.size) "全不选" else "全选", fontSize = 12.sp) }
                    TextButton(onClick = { exitSelect() }) { Text("取消", fontSize = 12.sp) }
                }
                else -> {
                    Text(
                        "共 ${shots.size} 张 · ${String.format("%.1f", shots.sumOf { it.bytes } / 1048576.0)} MB",
                        color = Soft, fontSize = 12.sp
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        Prefs.update { it.copy(previewColumns = if (columns == 2) 3 else 2) }
                    }) {
                        Text(if (columns == 2) "三列" else "两列", fontSize = 12.sp)
                    }
                }
            }
        }

        // 多选状态：操作栏（删除 / 批量裁剪 / 批量编辑）
        if (selecting) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        val names = selected.toList()
                        val n = Storage.deleteMany(names)
                        App.state.setShots(Storage.all())
                        App.state.appendLog("多选删除 $n 张")
                        exitSelect()
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                ) { Text("删除", fontSize = 13.sp) }

                OutlinedButton(
                    onClick = {
                        batchTargets = selected.toList()
                        batchCropOnly = true
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                ) { Text("批量裁剪", fontSize = 13.sp) }

                OutlinedButton(
                    onClick = {
                        batchTargets = selected.toList()
                        batchCropOnly = false
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                ) { Text("批量编辑", fontSize = 13.sp) }
            }
            Spacer(Modifier.height(6.dp))
        }

        Text(
            when {
                selecting -> "点右上角勾选框可继续增删；批量操作按同样的比例套用到已选的 ${selected.size} 张"
                movingName != null -> "点目标位置的图片，就把这一张移过去；PDF 按这个顺序生成"
                else -> "点右上角勾选框可多选；长按图片可调整顺序或复制"
            },
            color = Color(0xFF64748B),
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
        )

        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(shots, key = { _, s -> s.file.absolutePath }) { idx, s ->
                val isSel = selected.contains(s.file.name)
                val isMoving = movingName == s.file.name
                Box(
                    Modifier
                        .aspectRatio(0.72f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF1E293B))
                        .then(
                            when {
                                isSel -> Modifier.background(Accent.copy(alpha = 0.22f))
                                isMoving -> Modifier.background(Color(0xFFF59E0B).copy(alpha = 0.28f))
                                else -> Modifier
                            }
                        )
                        .combinedClickable(
                            onClick = {
                                when {
                                    selecting -> {
                                        if (isSel) selected.remove(s.file.name)
                                        else selected.add(s.file.name)
                                    }
                                    movingName != null -> {
                                        val from = shots.indexOfFirst { it.file.name == movingName }
                                        if (from >= 0 && Storage.move(from, idx)) {
                                            App.state.setShots(Storage.all())
                                        }
                                        movingName = null
                                    }
                                    else -> viewerIndex = idx
                                }
                            },
                            onLongClick = { showLongPressMenu = idx }
                        )
                ) {
                    AsyncImageFile(s.file, Modifier.fillMaxSize())

                    Text(
                        "#${idx + 1}",
                        color = Color.White,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                            .background(Color(0x99000000), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )

                    // 右上角常驻多选框：点它直接选中/取消，不进入大图
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(26.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(if (isSel) Accent else Color(0x66000000))
                            .clickable {
                                if (isSel) selected.remove(s.file.name)
                                else selected.add(s.file.name)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (isSel) Text("✓", color = Color(0xFF0B1220), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }

                    if (isMoving) {
                        Box(
                            Modifier
                                .align(Alignment.Center)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xCCF59E0B))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text("移动中", color = Color(0xFF0B1220), fontSize = 10.sp)
                        }
                    }
                }
            }
        }
    }

    // 长按菜单
    showLongPressMenu?.let { idx ->
        val s = shots.getOrNull(idx)
        if (s != null) {
            Dialog(onDismissRequest = { showLongPressMenu = null }) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(CardBg)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("第 ${idx + 1} 张", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    MenuRow("多选", "勾选多张后批量删除 / 裁剪 / 编辑") {
                        if (!selected.contains(s.file.name)) selected.add(s.file.name)
                        showLongPressMenu = null
                    }
                    MenuRow("调整顺序", "点目标位置把它移过去") {
                        movingName = s.file.name
                        showLongPressMenu = null
                    }
                    MenuRow("复制此图片并排到后面", "在当前位置后面插入一份副本") {
                        Storage.duplicate(s)
                        App.state.setShots(Storage.all())
                        App.state.appendLog("已复制 ${s.name}")
                        showLongPressMenu = null
                    }
                    MenuRow("裁剪图片", "拖出矩形，框内保留") {
                        editing = s
                        showLongPressMenu = null
                    }
                    MenuRow("编辑图片", "裁剪 / 白块遮罩 / 涂白，可拖动调整") {
                        editing = s
                        showLongPressMenu = null
                    }
                    MenuRow("查看大图", "") {
                        viewerIndex = idx
                        showLongPressMenu = null
                    }
                    MenuRow("删除这张", "", danger = true) {
                        Storage.delete(s)
                        selected.remove(s.file.name)
                        App.state.setShots(Storage.all())
                        showLongPressMenu = null
                    }
                    TextButton(
                        onClick = { showLongPressMenu = null },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("取消", fontSize = 13.sp) }
                }
            }
        } else {
            showLongPressMenu = null
        }
    }

    // 单张图片编辑器
    editing?.let { target ->
        ImageEditorDialog(
            file = target.file,
            onDismiss = { editing = null },
            onDone = { ops ->
                val tmp = File(App.self.cacheDir, "edit_${System.currentTimeMillis()}.jpg")
                tmp.parentFile?.mkdirs()
                val ok = ImageEditor.apply(target.file, tmp, ops)
                if (ok && Storage.replaceContent(target, tmp)) {
                    App.state.appendLog("已编辑 ${target.name}")
                }
                tmp.delete()
                App.state.setShots(Storage.all())
                editing = null
            }
        )
    }

    // 批量裁剪 / 批量编辑：用第一张已选图作为预览，操作按比例套用到全部已选图
    if (batchTargets.isNotEmpty()) {
        val first = shots.firstOrNull { it.file.name == batchTargets.first() }
            ?: shots.firstOrNull { batchTargets.contains(it.file.name) }
        if (first == null) {
            batchTargets = emptyList()
        } else {
            ImageEditorDialog(
                file = first.file,
                cropOnly = batchCropOnly,
                title = (if (batchCropOnly) "批量裁剪" else "批量编辑") + " · ${batchTargets.size} 张",
                onDismiss = { batchTargets = emptyList() },
                onDone = { ops ->
                    val targets = batchTargets
                    batchTargets = emptyList()
                    if (ops.isEmpty() || targets.isEmpty()) return@ImageEditorDialog

                    // 按当前列表顺序处理；进度在界面上逐张刷新
                    scope.launch {
                        val ordered = App.state.shots.value.filter { targets.contains(it.file.name) }
                        val total = ordered.size
                        var okCount = 0
                        batchProgress = 0 to total
                        for ((i, shot) in ordered.withIndex()) {
                            val ext = shot.file.extension.ifBlank { "jpg" }
                            val tmp = File(App.self.cacheDir, "batch_${System.currentTimeMillis()}_${i}.$ext")
                            tmp.parentFile?.mkdirs()
                            val ok = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val applied = runCatching { ImageEditor.apply(shot.file, tmp, ops) }.getOrDefault(false)
                                val replaced = applied && runCatching { Storage.replaceContent(shot, tmp) }.getOrDefault(false)
                                runCatching { tmp.delete() }
                                replaced
                            }
                            if (ok) okCount++
                            batchProgress = (i + 1) to total
                        }
                        batchProgress = null
                        App.state.setShots(Storage.all())
                        App.state.appendLog(
                            (if (batchCropOnly) "批量裁剪" else "批量编辑") + "完成 $okCount/$total 张"
                        )
                        batchResult = okCount to total
                        exitSelect()
                    }
                }
            )
        }
    }

    // 进度对话框
    batchProgress?.let { (done, total) ->
        Dialog(onDismissRequest = {}) {
            Column(
                Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(CardBg)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    if (batchCropOnly) "正在批量裁剪…" else "正在批量编辑…",
                    color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp
                )
                Text("$done / $total", color = Accent, fontSize = 14.sp)
            }
        }
    }

    // 结果对话框
    batchResult?.let { (okCount, total) ->
        val label = if (batchCropOnly) "批量裁剪" else "批量编辑"
        Dialog(onDismissRequest = { batchResult = null }) {
            Column(
                Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(CardBg)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("$label 完成", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(
                    if (okCount == total) "已处理 $okCount 张图片"
                    else "成功 $okCount 张，失败 ${total - okCount} 张（可能图片过大或已损坏）",
                    color = if (okCount == total) Color(0xFF4ADE80) else Color(0xFFF59E0B),
                    fontSize = 13.sp
                )
                Button(
                    onClick = { batchResult = null },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("好", fontSize = 13.sp) }
            }
        }
    }

    if (viewerIndex in shots.indices && !selecting && movingName == null) {
        FullscreenViewer(
            shots = shots,
            startIndex = viewerIndex,
            onClose = { viewerIndex = -1 },
            onDeleted = { idx -> viewerIndex = idx }
        )
    }
}

/** 长按菜单里的一行 */
@Composable
private fun MenuRow(title: String, sub: String, danger: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF0F172A))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (danger) Color(0xFFF87171) else Color(0xFFE2E8F0),
                fontSize = 14.sp
            )
            if (sub.isNotBlank()) Text(sub, color = Color(0xFF64748B), fontSize = 11.sp)
        }
        Text("›", color = Color(0xFF475569), fontSize = 16.sp)
    }
}

/**
 * 全屏查看：双指缩放 + 拖动，左右滑动翻页，底部保留「删除这张 / 关闭」。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FullscreenViewer(
    shots: List<XkwShot>,
    startIndex: Int,
    onClose: () -> Unit,
    onDeleted: (newIndex: Int) -> Unit
) {
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, shots.lastIndex)) { shots.size }
    val scope = rememberCoroutineScope()

    // 删图后总页数变少，把页码拉回有效范围
    LaunchedEffect(shots.size) {
        if (shots.isEmpty()) {
            onClose()
        } else if (pager.currentPage > shots.lastIndex) {
            pager.scrollToPage(shots.lastIndex)
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF000000))
        ) {
            Column(Modifier.fillMaxSize()) {
                HorizontalPager(
                    state = pager,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    beyondBoundsPageCount = 1
                ) { page ->
                    ZoomableImage(shots[page].file) { delta ->
                        val target = (pager.currentPage + delta).coerceIn(0, shots.lastIndex)
                        if (target != pager.currentPage) {
                            scope.launch { pager.animateScrollToPage(target) }
                        }
                    }
                }

                val cur = shots.getOrNull(pager.currentPage)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xE60B1220))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "#${cur?.index ?: 0} / ${shots.size}  ${cur?.dim ?: ""}  ${cur?.sizeLabel ?: ""}",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    cur?.let {
                        Text(
                            it.file.absolutePath,
                            color = Soft,
                            fontSize = 11.sp,
                            maxLines = 3
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = {
                                cur?.let { s ->
                                    val page = pager.currentPage
                                    Storage.delete(s)
                                    val remaining = Storage.all()
                                    App.state.setShots(remaining)
                                    if (remaining.isEmpty()) {
                                        onDeleted(-1)
                                    } else {
                                        onDeleted(page.coerceAtMost(remaining.lastIndex))
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("删除这张", fontSize = 13.sp) }

                        Button(
                            onClick = onClose,
                            modifier = Modifier.weight(1f)
                        ) { Text("关闭", fontSize = 13.sp) }
                    }
                }
            }
        }
    }
}

/**
 * 支持双指缩放 / 平移 / 双击缩放的图片。
 *
 * 手势规则：
 * - 未放大：单指横滑交给外层 Pager 翻页
 * - 放大后：单指拖动移动图片，**到边缘就停住**；
 *   在边缘继续往同方向滑，才交给 Pager 切上一张 / 下一张
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZoomableImage(
    file: File,
    onSwipeToPage: (delta: Int) -> Unit
) {
    var scale by remember(file.absolutePath) { mutableFloatStateOf(1f) }
    var offset by remember(file.absolutePath) { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val imgSize = remember(file.absolutePath) { decodeBounds(file) }
    var lastEdgeAt by remember(file.absolutePath) { mutableLongStateOf(0L) }

    // 图片按 ContentScale.Fit 铺满后的实际显示尺寸，用来算可拖动范围
    val fitScale = remember(boxSize, imgSize) {
        if (boxSize.width == 0 || imgSize.first <= 0f) 1f
        else minOf(
            boxSize.width.toFloat() / imgSize.first,
            boxSize.height.toFloat() / imgSize.second
        )
    }
    val maxX = remember(boxSize, imgSize, scale, fitScale) {
        val dispW = imgSize.first * fitScale * scale
        ((dispW - boxSize.width) / 2f).coerceAtLeast(0f)
    }
    val maxY = remember(boxSize, imgSize, scale, fitScale) {
        val dispH = imgSize.second * fitScale * scale
        ((dispH - boxSize.height) / 2f).coerceAtLeast(0f)
    }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { boxSize = it }
            .pointerInput(file.absolutePath, maxX, maxY) {
                awaitEachGesture {
                    var pinchSeen = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break

                        if (pressed.size >= 2) {
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (zoom != 1f || pan != Offset.Zero) {
                                scale = (scale * zoom).coerceIn(1f, 6f)
                                offset = clampOffset(offset + pan, maxX, maxY)
                                pinchSeen = true
                                event.changes.forEach { it.consume() }
                            }
                        } else if (!pinchSeen && scale > 1.01f) {
                            val drag = pressed.first().position - pressed.first().previousPosition
                            if (drag != Offset.Zero) {
                                val wanted = offset + drag
                                val clamped = clampOffset(wanted, maxX, maxY)
                                offset = clamped

                                // 到边缘后继续同方向滑 → 翻页
                                val now = System.currentTimeMillis()
                                val hitRight = wanted.x < -maxX - 6f && clamped.x <= -maxX + 1f
                                val hitLeft = wanted.x > maxX + 6f && clamped.x >= maxX - 1f
                                if ((hitRight || hitLeft) && now - lastEdgeAt > 450) {
                                    lastEdgeAt = now
                                    onSwipeToPage(if (hitRight) 1 else -1)
                                }
                                pressed.first().consume()
                            }
                        }
                    }
                }
            }
            .pointerInput(file.absolutePath) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.01f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImageFile(
            file = file,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                ),
            scale = ContentScale.Fit
        )
    }
}

private fun clampOffset(o: Offset, maxX: Float, maxY: Float): Offset =
    Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))

private fun decodeBounds(file: File): Pair<Float, Float> {
    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { android.graphics.BitmapFactory.decodeFile(file.absolutePath, o) }
    return if (o.outWidth > 0) o.outWidth.toFloat() to o.outHeight.toFloat() else 1f to 1f
}

/* ==================== 导出页 ==================== */

@Composable
private fun ExportScreen(
    ctx: Context,
    onReadClipboard: () -> String,
    onBuildPdf: (String, PdfPageMode, Int, (File?) -> Unit) -> Unit,
    onSharePdf: (File) -> Unit,
    onClearAll: () -> Unit
) {
    val shots by App.state.shots.collectAsState()
    val settings by Prefs.settings.collectAsState()
    // PDF 名称：每次进页面 / 启动软件时都从空开始
    var name by remember { mutableStateOf("") }
    var lastPdf by remember { mutableStateOf<File?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showDirConfirm by remember { mutableStateOf(false) }
    var pastedOnce by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("PDF 名称", color = Color.White, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = name,
            onValueChange = {
                name = it
                Prefs.update { s -> s.copy(pdfName = it) }
            },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { st ->
                    if (st.isFocused && !pastedOnce) {
                        pastedOnce = true
                        val c = onReadClipboard()
                        if (c.isNotBlank() && c != name) {
                            name = c
                            Prefs.update { s -> s.copy(pdfName = c) }
                        }
                    } else if (!st.isFocused) {
                        pastedOnce = false
                    }
                },
            singleLine = true,
            placeholder = { Text("点击输入框自动读取剪贴板", color = Color(0xFF64748B), fontSize = 13.sp) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            trailingIcon = {
                TextButton(onClick = {
                    val c = onReadClipboard()
                    if (c.isNotBlank()) {
                        name = c
                        Prefs.update { s -> s.copy(pdfName = c) }
                    }
                }) { Text("粘贴", fontSize = 12.sp) }
            },
            shape = RoundedCornerShape(10.dp)
        )
        Text(
            "点击输入框会自动粘贴剪贴板内容，并去掉回车、空格、逗号等符号",
            color = Color(0xFF64748B),
            fontSize = 11.sp
        )

        Text("排版", color = Color.White, fontWeight = FontWeight.SemiBold)
        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(6.dp)) {
                PdfPageMode.entries.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { Prefs.update { s -> s.copy(pdfPageMode = m) } }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (settings.pdfPageMode == m) "◉ " else "○ ",
                            color = if (settings.pdfPageMode == m) Accent else Soft
                        )
                        Text(m.label, color = Color(0xFFE2E8F0), fontSize = 13.sp)
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                InfoRow("图片数量", "${shots.size} 张")
                InfoRow("预计大小", String.format("%.1f", shots.sumOf { it.bytes } / 1048576.0) + " MB")
                InfoRow("页边距", "${settings.pdfMarginMm} mm")
            }
        }

        Button(
            onClick = {
                busy = true
                onBuildPdf(name, settings.pdfPageMode, settings.pdfMarginMm) { f ->
                    busy = false
                    if (f != null) {
                        lastPdf = f
                        // 生成完成即清空输入框，下一次从剪贴板重新取
                        name = ""
                        Prefs.update { it.copy(pdfName = "") }
                    }
                }
            },
            enabled = shots.isNotEmpty() && !busy,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Default.PictureAsPdf, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (busy) "正在生成…" else "生成 PDF（${shots.size} 张）", fontSize = 15.sp)
        }

        lastPdf?.let { f ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onSharePdf(f) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0EA5E9))
                ) {
                    Icon(Icons.Default.Share, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("分享 PDF", fontSize = 14.sp)
                }
                OutlinedButton(
                    onClick = { name = "" ; Prefs.update { it.copy(pdfName = "") } },
                    modifier = Modifier.weight(1f)
                ) { Text("清空名称", fontSize = 13.sp) }
            }
            Text("已生成：${f.name}  ${f.length() / 1024} KB", color = Color(0xFF4ADE80), fontSize = 12.sp)
        }

        Spacer(Modifier.height(6.dp))
        HorizontalDivider(color = Color(0xFF1E293B))

        OutlinedButton(
            onClick = { showClearConfirm = true },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF87171))
        ) {
            Icon(Icons.Default.Delete, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("删除当前所有图片", fontSize = 14.sp)
        }

        // 整目录清空：图片 + PDF + 索引文件
        OutlinedButton(
            onClick = { showDirConfirm = true },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFEF4444))
        ) {
            Icon(Icons.Default.DeleteForever, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("删除当前所有文件", fontSize = 14.sp)
        }
        Text(
            "会清空 ${Storage.effectivePath()} 下的全部文件（图片、PDF、索引），不可恢复",
            color = Color(0xFF7F1D1D),
            fontSize = 10.sp
        )

        Spacer(Modifier.height(24.dp))
    }

    if (showClearConfirm) {
        Dialog(onDismissRequest = { showClearConfirm = false }) {
            Column(
                Modifier.clip(RoundedCornerShape(14.dp)).background(CardBg).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("删除全部图片？", color = Color.White, fontWeight = FontWeight.Bold)
                Text("将删除本地 ${shots.size} 张抓包图片，不可恢复。PDF 不受影响。", color = Soft, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showClearConfirm = false }, modifier = Modifier.weight(1f)) {
                        Text("取消")
                    }
                    Button(
                        onClick = {
                            onClearAll()
                            lastPdf = null
                            showClearConfirm = false
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                    ) { Text("确认删除") }
                }
            }
        }
    }

    if (showDirConfirm) {
        // 列出将要删除的文件，让用户看清楚
        val files = remember(showDirConfirm) { Storage.listDirectoryFiles() }
        Dialog(onDismissRequest = { showDirConfirm = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(CardBg)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("删除当前所有文件？", color = Color.White, fontWeight = FontWeight.Bold)
                Text(
                    "目录：${Storage.effectivePath()}\n共 ${files.size} 个文件，全部删除且不可恢复。",
                    color = Soft,
                    fontSize = 12.sp
                )

                if (files.isNotEmpty()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    ) {
                        files.forEach { f ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(
                                    f.name,
                                    color = Color(0xFF94A3B8),
                                    fontSize = 10.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    if (f.length() >= 1024) "${f.length() / 1024} KB" else "${f.length()} B",
                                    color = Color(0xFF64748B),
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { showDirConfirm = false }, modifier = Modifier.weight(1f)) {
                        Text("取消")
                    }
                    Button(
                        onClick = {
                            val n = Storage.clearDirectoryAll()
                            App.state.setShots(emptyList())
                            App.state.resetStats()
                            App.state.appendLog("已清空保存目录，删除 $n 个文件")
                            lastPdf = null
                            showDirConfirm = false
                            Toast.makeText(App.self, "已删除 $n 个文件", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                    ) { Text("全部删除") }
                }
            }
        }
    }
}

/* ==================== 设置页 ==================== */

@Composable
private fun SettingsScreen(onRequestAllFiles: () -> Unit) {
    val s by Prefs.settings.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        SectionTitle("保存")

        OutlinedTextField(
            value = s.saveDir,
            onValueChange = { v -> Prefs.update { it.copy(saveDir = v) } },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("保存路径", fontSize = 12.sp) },
            placeholder = { Text("Download/JPGGrab", fontSize = 12.sp) },
            singleLine = true,
            shape = RoundedCornerShape(10.dp)
        )
        Text("实际保存到：${Storage.effectivePath()}", color = Color(0xFF7DD3FC), fontSize = 11.sp)
        if (Storage.isFallback()) {
            Text(
                "目录不可写，已退到备用位置。授权「所有文件访问」后可写入 ${Storage.fullPath()}",
                color = Color(0xFFF59E0B),
                fontSize = 11.sp
            )
        }
        Text(
            "改完上面的路径后点「保存到新路径」生效：应用会切到新目录，并把已有图片和 PDF 一起搬过去。" +
                "「授予文件权限」是去系统设置里开「所有文件访问」，开了才能写进 Download 这类公共目录。",
            color = Color(0xFF64748B),
            fontSize = 11.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    // 按新路径重新解析目录，并把已有文件搬过去
                    Storage.switchToConfiguredDir(relocate = true)
                    App.state.setShots(Storage.all())
                    Toast.makeText(App.self, "已切换到 ${Storage.effectivePath()}", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f)
            ) { Text("保存到新路径", fontSize = 12.sp) }
            OutlinedButton(
                onClick = onRequestAllFiles,
                modifier = Modifier.weight(1f)
            ) { Text("授予文件权限", fontSize = 12.sp) }
        }

        SectionTitle("预览")

        Text("预览列数", color = Soft, fontSize = 12.sp)
        Chips(listOf("两列", "三列"), if (s.previewColumns == 2) 0 else 1) { i ->
            Prefs.update { it.copy(previewColumns = if (i == 0) 2 else 3) }
        }

        SectionTitle("抓包")

        SwitchRow("启用抓包", "关闭后代理仍在跑，但不保存任何图片", s.captureEnabled) { v ->
            Prefs.update { it.copy(captureEnabled = v) }
        }

        Text("保存格式", color = Soft, fontSize = 12.sp)
        Chips(SaveFormat.entries.map { it.label }, SaveFormat.entries.indexOf(s.format)) { i ->
            Prefs.update { it.copy(format = SaveFormat.entries[i]) }
        }

        Text("单张体积上限（MB，0 = 不限）", color = Soft, fontSize = 12.sp)
        OutlinedTextField(
            value = if (s.maxSizeMb == 0) "0" else s.maxSizeMb.toString(),
            onValueChange = { v ->
                val n = v.filter { it.isDigit() }.take(4).toIntOrNull() ?: 0
                Prefs.update { it.copy(maxSizeMb = n.coerceIn(0, 9999)) }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            suffix = { Text("MB", color = Soft, fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            shape = RoundedCornerShape(10.dp)
        )

        Text("最小体积（KB，小于则丢弃，0 = 不过滤）", color = Soft, fontSize = 12.sp)
        OutlinedTextField(
            value = s.minSizeKb.toString(),
            onValueChange = { v ->
                val n = v.filter { it.isDigit() }.take(6).toIntOrNull() ?: 0
                Prefs.update { it.copy(minSizeKb = n.coerceIn(0, 999999)) }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            suffix = { Text("KB", color = Soft, fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            shape = RoundedCornerShape(10.dp)
        )

        // ---------------- 抓取的图片类型（多选） ----------------
        Text("抓取的图片类型（可多选）", color = Soft, fontSize = 12.sp)
        val selectedTypes = s.enabledTypes
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ImageType.entries.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { t ->
                        val on = selectedTypes.contains(t)
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (on) Color(0xFF1E3A5F) else CardBg)
                                .clickable {
                                    val next = selectedTypes.toMutableSet()
                                    if (on) {
                                        // 至少留一个
                                        if (next.size > 1) next.remove(t)
                                    } else next.add(t)
                                    Prefs.update { st ->
                                        st.copy(
                                            imageTypes = ImageType.entries
                                                .filter { next.contains(it) }
                                                .joinToString(",") { it.name }
                                        )
                                    }
                                }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                (if (on) "✓ " else "") + t.label,
                                color = if (on) Accent else Soft,
                                fontSize = 12.sp
                            )
                        }
                    }
                    // 补齐占位，保持三列对齐
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Text(
            "当前：${selectedTypes.sortedBy { it.ordinal }.joinToString("、") { it.label }}",
            color = Color(0xFF64748B),
            fontSize = 11.sp
        )

        Text("抓取目标应用范围", color = Soft, fontSize = 12.sp)
        Chips(HostFilter.entries.map { it.label }, HostFilter.entries.indexOf(s.hostFilter)) { i ->
            Prefs.update { it.copy(hostFilter = HostFilter.entries[i]) }
        }

        if (s.hostFilter != HostFilter.ALL) {
            OutlinedTextField(
                value = s.customHosts,
                onValueChange = { v -> Prefs.update { it.copy(customHosts = v) } },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("域名，逗号分隔", fontSize = 12.sp) },
                placeholder = { Text("example.com, cdn.net", fontSize = 12.sp) },
                shape = RoundedCornerShape(10.dp)
            )
        }

        SwitchRow("丢弃缩略图/图标", "按路径关键字过滤 logo、icon、banner 等", s.skipThumbs) { v ->
            Prefs.update { it.copy(skipThumbs = v) }
        }
        SectionTitle("系统代理")
        val curProxy = remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            curProxy.value = runCatching { com.yg.capturejpg.core.SystemProxy.currentValue() }.getOrDefault("")
        }
        Text(
            "当前系统代理：${curProxy.value.trim().ifBlank { "（无）" }}",
            color = Color(0xFF94A3B8),
            fontSize = 12.sp
        )
        val cloneProxy = remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            cloneProxy.value = runCatching {
                com.yg.capturejpg.core.SystemProxy.listUsers()
                    .filter { it != 0 }
                    .joinToString("  ") { u ->
                        "用户$u=" + com.yg.capturejpg.core.SystemProxy.currentValue(u)
                            .trim().ifBlank { "无" }
                    }
            }.getOrDefault("")
        }
        if (cloneProxy.value.isNotBlank()) {
            Text(
                "分身用户代理：${cloneProxy.value}",
                color = Color(0xFF94A3B8),
                fontSize = 12.sp
            )
        }
        Text(
            "代理方式会改 global http_proxy（主用户 + 应用分身/多用户一起写）。" +
                "正常情况下停止抓包会还原；如果进程被划掉导致某几个 App 不能联网，点下面一键清除。",
            color = Color(0xFF64748B),
            fontSize = 11.sp
        )
        OutlinedButton(
            onClick = {
                runCatching { com.yg.capturejpg.core.SystemProxy.forceClear() }
                curProxy.value = runCatching {
                    com.yg.capturejpg.core.SystemProxy.currentValue()
                }.getOrDefault("")
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("清除残留的系统代理", fontSize = 12.sp) }
        SwitchRow("解密 HTTPS", "需要先点上面的「装证书」或本页底部按钮", s.captureHttps) { v ->
            Prefs.update { it.copy(captureHttps = v) }
        }
        SwitchRow("自动设置系统代理", "需要 root", s.useSystemProxy) { v ->
            Prefs.update { it.copy(useSystemProxy = v) }
        }

        Text("代理端口", color = Soft, fontSize = 12.sp)
        OutlinedTextField(
            value = s.proxyPort.toString(),
            onValueChange = { v -> v.filter { it.isDigit() }.take(5).toIntOrNull()
                ?.takeIf { it in 1024..65535 }
                ?.let { p -> Prefs.update { it.copy(proxyPort = p) } } },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            suffix = { Text("端口", color = Soft, fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            shape = RoundedCornerShape(10.dp)
        )

        SectionTitle("目标应用")
        Text(
            "留空 = 所有应用都抓。填包名则开始抓包后自动拉起该应用并重启它。",
            color = Color(0xFF64748B),
            fontSize = 11.sp
        )
        OutlinedTextField(
            value = s.targetPackage,
            onValueChange = { v -> Prefs.update { it.copy(targetPackage = v.trim()) } },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("包名（可留空）", fontSize = 12.sp) },
            placeholder = { Text("留空表示所有应用", fontSize = 12.sp) },
            singleLine = true,
            shape = RoundedCornerShape(10.dp)
        )
        SwitchRow("开始抓包后自动拉起目标应用", "", s.autoLaunchTarget) { v ->
            Prefs.update { it.copy(autoLaunchTarget = v) }
        }

        SectionTitle("PDF")
        OutlinedTextField(
            value = s.pdfMarginMm.toString(),
            onValueChange = { v -> v.filter { it.isDigit() }.take(2).toIntOrNull()
                ?.takeIf { it in 0..40 }
                ?.let { m -> Prefs.update { it.copy(pdfMarginMm = m) } } },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("页边距", fontSize = 12.sp) },
            singleLine = true,
            suffix = { Text("mm", color = Soft, fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            shape = RoundedCornerShape(10.dp)
        )

        Spacer(Modifier.height(20.dp))
        Text(
            "所有设置项修改后立即保存，无需点确定。",
            color = Color(0xFF475569),
            fontSize = 11.sp
        )
        Spacer(Modifier.height(30.dp))
    }
}

/* ==================== 小部件 ==================== */

@Composable
private fun SectionTitle(t: String) {
    Text(
        t,
        color = Accent,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 10.dp)
    )
}

@Composable
private fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Color(0xFFE2E8F0), fontSize = 14.sp)
                if (sub.isNotBlank()) Text(sub, color = Color(0xFF64748B), fontSize = 11.sp)
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}

@Composable
private fun Chips(labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { i, l ->
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (i == selected) Color(0xFF1E3A5F) else CardBg)
                    .clickable { onPick(i) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (i == selected) "◉ " else "○ ",
                    color = if (i == selected) Accent else Soft,
                    fontSize = 13.sp
                )
                Text(l, color = Color(0xFFE2E8F0), fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: Color) {
    Box(
        Modifier
            .background(color.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Stat(label: String, value: String, accent: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            color = if (accent) Accent else Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
        Text(label, color = if (accent) Accent else Soft, fontSize = 11.sp)
    }
}

@Composable
private fun InfoRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(k, color = Soft, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))
        Text(v, color = Color(0xFFE2E8F0), fontSize = 12.sp)
    }
}

/** 按最大边长做 2 的幂次降采样解码 */
private fun decodeSampled(file: File, maxSide: Int): android.graphics.Bitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    var w = bounds.outWidth
    var h = bounds.outHeight
    while (w / (sample * 2) >= maxSide || h / (sample * 2) >= maxSide) {
        sample *= 2
    }
    val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    return android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
}

@Composable
private fun EmptyHint(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Color(0xFF64748B), fontSize = 13.sp)
    }
}

/**
 * 按需要的最大边长解码，避免整张大图进内存导致 OOM。
 * OOM 是这类抓图应用最常见的闪退原因：一张 4000×6000 的 JPEG
 * 全尺寸解码要 ~96 MB，几张就超过堆上限。
 */
@Composable
private fun AsyncImageFile(
    file: File,
    modifier: Modifier,
    scale: ContentScale = ContentScale.Crop,
    maxSidePx: Int = 1600
) {
    val bmp = remember(file.absolutePath, file.lastModified(), maxSidePx) {
        runCatching { decodeSampled(file, maxSidePx) }.getOrNull()
    }
    if (bmp != null) {
        androidx.compose.foundation.Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            modifier = modifier,
            contentScale = scale
        )
    } else {
        Box(modifier.background(Color(0xFF1E293B)))
    }
}
