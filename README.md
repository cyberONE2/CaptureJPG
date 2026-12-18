# 应用抓包JPG

Android 图片抓取工具：从任意 App 的 HTTPS 流量中提取图片，支持预览、多选、批量裁剪/编辑、排序，一键合成无损 PDF。

> 包名 `com.yg.capturejpg` · 应用名「应用抓包JPG」· 当前版本 2.4.2

## 功能

**抓取方式**

| 方式 | 原理 | 需要 |
|---|---|---|
| **代理方式（MITM）** | 本地 HTTP 代理 + 按域名动态签发证书 | root 自动设代理（或手动配代理） |

- 本地 HTTP 代理监听 `127.0.0.1:<port>`，可选自动写入系统全局代理
- 按 CONNECT 里的域名现场签发证书解密 HTTPS，不依赖系统的固定证书
- 支持 HTTP/1.1、Content-Length / chunked / 读到关闭、Range(206)
- 同时给主用户和应用分身/多用户（如 MIUI 用户 999）写入代理，分身里的 App 也能抓到
- 停止抓包、App 被划掉或被杀进程时自动还原所有用户的系统代理

**图片处理**

- 全屏预览、双指缩放、左右滑动
- 缩略图右上角常驻多选框，无需进入「多选模式」
- 多选后可批量：**删除 / 批量裁剪 / 批量编辑**
- 单张编辑：裁剪、白块遮罩、白块遮罩2、涂白（手绘）
- 多选删除、手动排序、复制图片
- 一键生成 PDF（JPEG 零损失直嵌 `/DCTDecode`，PNG/WebP 走 `/FlateDecode`）

**抓取控制**

- 体积区间过滤（最小 KB ~ 单张上限 MB）
- 内容去重（SHA-256 指纹，持久化索引跨重启有效）
- 图片类型多选：JPG / PNG / WebP / GIF / HEIC / AVIF / BMP
- 域名白名单 / 黑名单
- 丢弃缩略图、按像素尺寸过滤

## 构建

### 环境

- JDK 17
- Android SDK（compileSdk 34）
- 不需要 NDK

### APK

```sh
sh build.sh
```

产物：`dist/CaptureJPG-<version>.apk`

arm64 主机需要替换 aapt2（AGP 自带的是 x86_64 二进制）：

```sh
-Pandroid.aapt2FromMavenOverride=/usr/lib/android-sdk/build-tools/debian/aapt2
```

`build.sh` 会自动探测并加上这个参数。

release 变体在 `keystore/keystore.properties` 缺失时回退到 debug 签名，
保证没有私钥也能直接出包。

## 项目结构

```
app/src/main/
├── java/com/yg/capturejpg/
│   ├── core/                   设置、存储、PDF、图片编辑、特权、系统代理恢复
│   ├── mitm/                   代理服务器、证书签发、HTTP 编解码、抓取判定
│   └── ui/                     Compose 界面
└── assets/cert/                内置 CA 与叶子证书
```

## 技术要点

**代理方式**

- `ProxyServer` 接受 CONNECT，回 200 后按域名取 `CertAuthority.contextFor(host)` 现场签证书
- 解密后的 HTTP 由 `MitmEngine` 处理：先 magic 嗅探，再按 Content-Encoding 解压，再判定
- body 有三种形态（Content-Length / chunked / 读到关闭），转发永远写原始字节，
  抓图只在旁路解码

**系统代理**

代理方式会改 `settings put global http_proxy 127.0.0.1:<port>`。这个设置持久化在
Android settings 里，重启也不消失。`core/SystemProxy.kt` 会在设置前记录原始值并落盘标记：

- 正常停止 / onDestroy / 划掉任务卡 / 杀进程（root 侧看门狗）都会还原
- 每个用户单独记原始值；小米「应用双开 / 应用分身」（独立用户 999）也会写上代理
- 下次启动时如果发现上次标记还在，也会还原
- 界面上有「修复系统代理」一键入口

**证书**

`mitm/CertAuthority.kt` 里是一个纯 JDK 实现的 X.509 签发器（不引入 BouncyCastle）：
- SAN 按域名/IP 分别用 `dNSName` / `iPAddress`
- 带 `extendedKeyUsage=serverAuth`、`subjectKeyIdentifier`、`authorityKeyIdentifier`
- 每个域名一张，进程内缓存

**PDF**

JPEG 用 `/DCTDecode` 原始字节直嵌，零损失、不重新编码；PNG/WebP 先 `FlateDecode` 压缩再嵌入。

## 已知限制

- 代理方式只处理 HTTP/1.1
- 证书固定 / 双向校验（mTLS）的 App 在代理方式下会直通或失败（会漏抓）
- 需要 root 才能自动写系统代理；没有 root 时可手动在 Wi-Fi 设置里配代理
- 「开始抓包后自动拉起目标应用」改用 `am start` 启动，不再使用 monkey，避免它改写系统的屏幕方向锁定

## 许可

仅供个人学习与研究使用。
