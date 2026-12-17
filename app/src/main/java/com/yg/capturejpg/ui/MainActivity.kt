package com.yg.capturejpg.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.yg.capturejpg.App
import com.yg.capturejpg.GrabService
import com.yg.capturejpg.core.NameCleaner
import com.yg.capturejpg.core.PdfBuilder
import com.yg.capturejpg.core.PdfPageMode
import com.yg.capturejpg.core.Prefs
import com.yg.capturejpg.core.PrivilegeManager
import com.yg.capturejpg.core.Storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val destState = androidx.compose.runtime.mutableStateOf(0)

    private val notificationPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val storagePerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun attachBaseContext(newBase: android.content.Context?) {
        // 用最原始的方式写文件：不经过 StartupLog，避免任何类加载问题
        runCatching {
            val f = java.io.File(newBase!!.getExternalFilesDir(null) ?: newBase.filesDir, "activity.log")
            f.parentFile?.mkdirs()
            f.appendText("${System.currentTimeMillis()} attachBaseContext\n")
        }
        super.attachBaseContext(newBase)
        runCatching {
            val f = java.io.File(newBase!!.getExternalFilesDir(null) ?: newBase.filesDir, "activity.log")
            f.appendText("${System.currentTimeMillis()} attachBaseContext done\n")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        runCatching {
            val f = java.io.File(getExternalFilesDir(null) ?: filesDir, "activity.log")
            f.parentFile?.mkdirs()
            f.appendText("${System.currentTimeMillis()} onCreate 进入（super 之前）\n")
        }
        super.onCreate(savedInstanceState)
        runCatching {
            val f = java.io.File(getExternalFilesDir(null) ?: filesDir, "activity.log")
            f.appendText("${System.currentTimeMillis()} super.onCreate 完成\n")
        }
        com.yg.capturejpg.core.StartupLog.mark("MainActivity.onCreate 开始")
        Storage.init(this)
        com.yg.capturejpg.core.StartupLog.mark("Storage.init 完成")

        // 启动即自动检测 root 特权，不用用户手动点
        com.yg.capturejpg.core.StartupLog.mark("开始自动检测特权")
        runCatching { refreshPrivilege() }

        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { notificationPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        // Android 8/9 写外部保存目录需要存储权限；10 以上走 MediaStore 不需要
        if (Build.VERSION.SDK_INT < 29) {
            val granted = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runCatching { storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
            }
        }

        // 启动先把索引里的内容给界面（不扫盘、不算哈希，几乎零耗时）
        App.state.setShots(runCatching { Storage.all() }.getOrDefault(emptyList()))

        destState.value = tabFor(intent?.getStringExtra("dest"))
        com.yg.capturejpg.core.StartupLog.mark("准备 setContent")

        setContent {
            com.yg.capturejpg.core.StartupLog.mark("setContent 块开始")
            GrabApp(
                ctx = this,
                initialTab = destState.value,
                onStart = { startCapture() },
                onStop = { GrabService.stop(this) },
                onRequestOverlay = { requestOverlay() },
                onRefreshPriv = { refreshPrivilege() },
                onReadClipboard = { readClipboardClean() },
                onBuildPdf = { name, mode, margin, done -> buildPdf(name, mode, margin, done) },
                onSharePdf = { sharePdf(it) },
                onClearAll = { GrabService.clearAll(this); Toast.makeText(this, "已删除全部图片", Toast.LENGTH_SHORT).show() },
                onOpenTarget = { openTarget() },
                onRequestAllFiles = { requestAllFiles() },
                onHasAllFiles = { hasAllFiles() },
                onRequestVpn = { requestVpnPermission() },
                onFixProxy = { fixSystemProxy() },
            )
        }

        // 权限提示只写在抓包页的提示条里，不再一启动就跳走系统设置
        // （自动跳转会让人以为应用闪退）
    }

    /** 防止 onResume 连续触发时重复扫描 */
    private var scanning = false

    override fun onResume() {
        super.onResume()
        // 用户可能刚在文件管理器里删/加了文件，回前台重扫一次
        if (scanning) return
        scanning = true
        lifecycleScope.launch {
            val list = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        Storage.scanDirectory()
                        Storage.normalizeOrder()
                        Storage.all()
                    }.getOrElse { runCatching { Storage.all() }.getOrDefault(emptyList()) }
                }
            } catch (t: Throwable) {
                emptyList()
            } finally {
                scanning = false
            }
            if (list.isNotEmpty() || App.state.shots.value.isEmpty()) {
                App.state.setShots(list)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        destState.value = tabFor(intent.getStringExtra("dest"))
    }

    private fun tabFor(dest: String?): Int = when (dest) {
        GrabService.DEST_EXPORT -> 2
        GrabService.DEST_PREVIEW -> 1
        else -> 0
    }

    private fun startCapture() {
        if (!hasOverlay()) requestOverlay()
        if (Prefs.settings.value.captureMode == com.yg.capturejpg.core.CaptureMode.VPN) {
            // VPN 模式：先确保拿到授权，授权结果在回调里继续启动
            val prep = com.yg.capturejpg.vpn.VpnCaptureService.requestPermission(this)
            if (prep != null) {
                runCatching { vpnPermission.launch(prep) }.onFailure {
                    Toast.makeText(this, "无法拉起 VPN 授权界面：${it.message}", Toast.LENGTH_LONG).show()
                }
                return
            }
        }
        GrabService.start(this)
    }

    private val vpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            if (r.resultCode == RESULT_OK) {
                GrabService.start(this)
            } else {
                Toast.makeText(
                    this,
                    "没有获得 VPN 授权，抓包不会生效。可以再点一次「开始抓包」。",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    /**
     * 一键还原系统代理：清掉 global http_proxy 并（如果本应用记过原值）还原原值。
     * 用于代理进程被杀后残留导致某些应用不能联网的情况。
     */
    private fun fixSystemProxy() {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (com.yg.capturejpg.core.SystemProxy.isApplied()) {
                        com.yg.capturejpg.core.SystemProxy.restore()
                    } else {
                        com.yg.capturejpg.core.SystemProxy.forceClear()
                    }
                }.getOrDefault(false)
            }
            com.yg.capturejpg.App.state.appendLog(
                if (ok) "系统代理已还原" else "系统代理还原失败（需要 root 权限）"
            )
            Toast.makeText(
                this@MainActivity,
                if (ok) "系统代理已还原，网络恢复正常" else "还原失败，需要 root 权限",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** 设置页 / 抓包页单独的「去授权」入口 */
    private fun requestVpnPermission() {
        val prep = com.yg.capturejpg.vpn.VpnCaptureService.requestPermission(this)
        if (prep == null) {
            Toast.makeText(this, "VPN 已授权", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { vpnPermission.launch(prep) }
    }

    /** Android 11+ 需要「所有文件访问权限」才能直接写 Download 这类目录 */
    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true

    private fun requestAllFiles() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }
        }
    }

    private fun hasOverlay(): Boolean =
        if (Build.VERSION.SDK_INT >= 23) Settings.canDrawOverlays(this) else true

    private fun requestOverlay() {
        if (Build.VERSION.SDK_INT >= 23) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
    }

    private fun refreshPrivilege() {
        lifecycleScope.launch {
            val s = PrivilegeManager.refresh()
            App.state.setPrivilege(s)
            App.state.appendLog("特权检测：${s.backend} — ${s.detail}")
        }
    }

    private fun openTarget() {
        val pkg = Prefs.settings.value.targetPackage.trim()
        if (pkg.isBlank()) {
            // 没指定包名就不越权拉别的应用，直接告诉用户去设置里填
            Toast.makeText(this, "设置里填写目标应用包名后这里可以直接打开它", Toast.LENGTH_LONG).show()
            return
        }
        val i = packageManager.getLaunchIntentForPackage(pkg)
        if (i != null) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } else {
            Toast.makeText(this, "没找到 $pkg，请到设置里改包名", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildPdf(
        name: String,
        mode: PdfPageMode,
        margin: Int,
        done: (File?) -> Unit
    ) {
        val shots = Storage.all()
        if (shots.isEmpty()) {
            Toast.makeText(this, "还没有图片", Toast.LENGTH_SHORT).show()
            done(null)
            return
        }
        val clean = NameCleaner.clean(name)
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                PdfBuilder.build(shots, clean, mode, margin, Storage.pdfDir())
            }
            done(f)
            f?.let {
                Toast.makeText(
                    this@MainActivity,
                    "PDF 已保存到 ${it.absolutePath}",
                    Toast.LENGTH_LONG
                ).show()
            }
            if (f == null) {
                Toast.makeText(this@MainActivity, "PDF 生成失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 分享 PDF：先把文件复制到应用 cache，再用 FileProvider 出 URI。
     * PDF 本体在外部保存目录（Download/JPGGrab），直接出 URI 在部分机型上会因权限被拒。
     */
    private fun sharePdf(file: File) {
        runCatching {
            val shareDir = File(cacheDir, "share").apply { mkdirs() }
            val copy = File(shareDir, file.name)
            file.inputStream().use { ins -> copy.outputStream().use { ins.copyTo(it) } }

            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", copy)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "分享 PDF"))
        }.onFailure { e ->
            Toast.makeText(this, "分享失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 读剪贴板并清洗（去回车/空格/逗号等无意义符号） */
    private fun readClipboardClean(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        // 输入框会被清空，兜底名固定用「抓图导出」，不再依赖设置里可能为空的值
        return NameCleaner.clean(raw, "抓图导出")
    }
}
