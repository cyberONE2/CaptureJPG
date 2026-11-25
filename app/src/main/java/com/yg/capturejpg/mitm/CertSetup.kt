package com.yg.capturejpg.mitm

import android.content.Context
import android.content.Intent
import com.yg.capturejpg.core.PrivBackend
import com.yg.capturejpg.core.PrivilegeManager
import java.io.File

/**
 * 把内置 CA 装成系统信任证书，这样学科网 App 的 HTTPS 才会认我们的中间人证书。
 * 按特权后端给不同策略，逐条尝试，返回实际生效的那条说明。
 */
object CertSetup {

    /** CA 文件名（写进 cacerts 的那个）由证书实时算，换证书也不会不同步 */
    val CA_HASH: String get() = CertAuthority.caHash().ifBlank { "ygcapjpg" }
    private const val CA_ASSET = "cert/xkwgrab-ca.pem"

    data class Result(val ok: Boolean, val message: String)

    /** 把 CA 写到应用私有目录，供系统安装器 / 手工导入使用 */
    fun exportCa(ctx: Context): File {
        val out = File(ctx.filesDir, "$CA_HASH.0")
        val pem = CertAuthority.caPem()
        if (pem != null) out.writeBytes(pem)
        else ctx.assets.open(CA_ASSET).use { ins -> out.outputStream().use { ins.copyTo(it) } }
        return out
    }

    fun install(ctx: Context): Result {
        val ca = exportCa(ctx)
        val remote = "/data/local/tmp/$CA_HASH.0"
        // shell uid 读不到应用私有目录，所以把 PEM 用 base64 内联进命令再解出来
        val b64 = android.util.Base64.encodeToString(
            ca.readBytes(), android.util.Base64.NO_WRAP
        )
        val pushed = PrivilegeManager.shell(
            "echo '$b64' | base64 -d > $remote 2>/dev/null && chmod 644 $remote && echo OK"
        ).contains("OK")

        return when (PrivilegeManager.state.backend) {
            PrivBackend.ROOT -> rootInstall(remote)
            PrivBackend.NONE -> Result(
                false,
                "当前没有特权，无法写入系统证书库。已导出 ${ca.absolutePath}，可手动导入。"
            )
        }.let { if (pushed) it else Result(it.ok, it.message + "（CA 推送失败：特权 shell 无法写入 /data/local/tmp）") }
    }

    private fun rootInstall(remote: String): Result {
        val script = buildString {
            append("SYS=/system/etc/security/cacerts; ")
            append("mkdir -p \$SYS 2>/dev/null; ")
            // 1) 直接写入系统证书库
            append("mount -o rw,remount /system 2>/dev/null; ")
            append("cp $remote \$SYS/$CA_HASH.0 2>/dev/null; ")
            append("chmod 644 \$SYS/$CA_HASH.0 2>/dev/null; ")
            append("chown root:root \$SYS/$CA_HASH.0 2>/dev/null; ")
            append("if [ -f \$SYS/$CA_HASH.0 ]; then echo SYS_OK; fi; ")
            // 2) Magisk / KernelSU / APatch 模块目录（重启后依然生效）
            append("MOD=0; ")
            append("for M in /data/adb/modules /data/adb/ksu/modules /data/adb/ap/modules; do ")
            append("  [ -d \$M ] || continue; ")
            append("  D=\$M/xkwgrab_ca; mkdir -p \$D/system/etc/security/cacerts 2>/dev/null; ")
            append("  cp $remote \$D/system/etc/security/cacerts/$CA_HASH.0 2>/dev/null; ")
            append("  echo 'id=xkwgrab_ca' > \$D/module.prop 2>/dev/null; ")
            append("  echo 'name=YG XkwGrab CA' >> \$D/module.prop 2>/dev/null; ")
            append("  echo 'version=1' >> \$D/module.prop 2>/dev/null; ")
            append("  echo 'versionCode=1' >> \$D/module.prop 2>/dev/null; ")
            append("  echo 'author=YG' >> \$D/module.prop 2>/dev/null; ")
            append("  echo 'description=为「学科网抓图」提供 HTTPS 解密用 CA 证书' >> \$D/module.prop 2>/dev/null; ")
            // 让模块立刻被识别（Magisk / KernelSU 都会读 update 标记）
            append("  touch \$D/update 2>/dev/null; ")
            append("  if [ -f \$D/system/etc/security/cacerts/$CA_HASH.0 ]; then MOD=1; fi; ")
            append("done; ")
            append("if [ \$MOD -eq 1 ]; then echo MOD_OK; fi; ")
            // 3) Android 14+ 的 APEX 证书库
            append("ls /apex/com.android.conscrypt/cacerts/ 2>/dev/null | head -1 >/dev/null; ")
            append("cp $remote /apex/com.android.conscrypt/cacerts/$CA_HASH.0 2>/dev/null; ")
            append("if [ -f /apex/com.android.conscrypt/cacerts/$CA_HASH.0 ]; then echo APEX_OK; fi; ")
            append("rm -f $remote")
        }
        val out = PrivilegeManager.shell(script)
        // 三条路径任一成功都算成功：直接写 /system、写 APEX、或写入模块目录
        val systemOk = out.contains("SYS_OK")
        val apexOk = out.contains("APEX_OK")
        val modOk = out.contains("MOD_OK")
        val ok = systemOk || apexOk || modOk
        return Result(
            ok,
            when {
                systemOk && apexOk ->
                    "CA 已同时写入系统证书库和 APEX（$CA_HASH.0），立即生效"
                systemOk ->
                    "CA 已写入 /system/etc/security/cacerts（$CA_HASH.0），已生效"
                apexOk ->
                    "CA 已写入 APEX 证书库（$CA_HASH.0），已生效"
                modOk ->
                    "CA 已装成 root 模块（YG CaptureJPG CA）。\n" +
                        "模块方式需要重启一次才会注入系统证书库；" +
                        "如果你刚在 KernelSU 里看到它并已重启，那就是已经生效了。\n" +
                        "验证方式：抓包页日志里出现「抓到 … ← https://…」即说明解密成功。"
                else ->
                    "写入失败，没有可用路径。可以手动把 $CA_HASH.0 导入为系统证书。\n输出：${out.take(200)}"
            }
        )
    }

    /** 无特权时的兜底：拉起系统「安装证书」界面 */
    fun openSystemInstaller(ctx: Context) {
        val ca = exportCa(ctx)
        val intent = Intent("android.settings.SECURITY_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { ctx.startActivity(intent) }
        // 同时把路径写进剪贴板方便文件选择器定位
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ca", ca.absolutePath))
        }
    }

    /** 检查系统证书库里有没有我们这张 CA */
    fun isInstalled(): Boolean {
        val out = PrivilegeManager.shell(
            "ls /system/etc/security/cacerts/$CA_HASH.0 2>/dev/null; " +
                "ls /apex/com.android.conscrypt/cacerts/$CA_HASH.0 2>/dev/null"
        )
        return out.contains(CA_HASH)
    }
}
