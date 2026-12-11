# 应用抓包JPG

Android 图片抓取工具：从任意 App 的 HTTPS 流量中提取图片，支持预览、裁剪、排序，一键合成无损 PDF。

> 包名 `com.yg.capturejpg` · 应用名「应用抓包JPG」· 当前版本 2.3.0

## 功能

**两种抓取方式**

| 方式 | 原理 | 需要 |
|---|---|---|
| **VPN 方式**（默认） | 系统级 VPN 接管流量，内置 tun2socks + 内置 CA 解密 HTTPS | 一次 VPN 授权，无需 root / LSPosed |
| **代理方式（MITM）** | 本地 HTTP 代理 + 按域名动态签发证书 | root 自动设代理（或手动配代理） |

**VPN 方式**（2.3.0 起取代原 LSPosed 模块方式）

- 不需要 root、不需要 LSPosed、不需要把 CA 装进系统证书库
- 不需要重启目标应用；停止后网络立即还原
- 每条连接独立判断：某个 App 固定了证书，只影响它自己，不会牵连整台设备
- 同时处理 TCP（HTTP/HTTPS）与 UDP（DNS 走真实上游；QUIC 回 ICMP 让 App 自动降级到 TCP）
- 可只抓指定包名（应用白名单），其余应用完全不走隧道

**图片处理**

- 全屏预览、双指缩放、左右滑动
- 多选删除、手动排序
- 裁剪、白块遮罩、涂白
- 一键生成 PDF（JPEG 零损失直嵌 `/DCTDecode`，PNG/WebP 走 `/FlateDecode`）

**抓取控制**

- 体积区间过滤（最小 KB ~ 单张上限 MB）
- 内容去重（SHA-256 指纹，持久化索引跨重启有效）
- 图片类型多选：JPG / PNG / WebP / GIF / HEIC / AVIF / BMP
- 域名白名单 / 黑名单
- 丢弃缩略图、按像素尺寸过滤

## 2.3.0 修了什么

**1. LSPosed 方式整体改成 VPN 方式**

原实现依赖 LSPosed 注入目标进程 hook `SSL_read`/`SSL_write`（C++ inline hook）。
现在这条链路全部移除，换成系统级 VPN + 内置 TLS 解密：

```
app/src/main/java/com/yg/capturejpg/vpn/
├── VpnCaptureService.kt   前台服务 + VpnService.Builder + TUN 读写
├── TunStack.kt            用户态 TCP 栈（握手/序号/重传/FIN/窗口）
├── Ip.kt                  IPv4/TCP/UDP/ICMP 报文构造与校验和
├── TunnelRelay.kt         每条连接：取 SNI → 解密 or 盲转发
└── UdpForwarder.kt        DNS / UDP 转发，QUIC 拒绝降级
```

顺带移除了 `app/src/main/cpp`（SSL hook）、`app/libs/api-82.jar`（Xposed API）、
`app/src/main/assets/xposed_init`、`build-native.sh` 与两个 `.so`。

**2. MITM「只能抓到部分图片」的原因与修复**

逐条对应旧代码的问题：

| 原因 | 旧行为 | 现在 |
|---|---|---|
| 判定顺序 | 先看 URL 后缀 / Content-Type，最后才看 magic | magic 优先，无后缀图片不再漏抓 |
| 只处理 GET+200+Content-Length | `Range`(206)、chunked、读到关闭 全部跳过且不转发完 | 三种 body 形式都完整搬运，转发永远写原始字节 |
| 压缩响应 | 直接嗅探 gzip 流，永远不像图片 | 先按 `Content-Encoding` 解压再判定 |
| 握一次手失败就永久拉黑 | `pinnedHosts` 一旦写入，该域名以后全漏 | 连续 3 次失败才直通，且按本次连接退化为盲转发 |
| 落盘阻塞转发线程 | 大图写盘时后续响应排不上队 | 单线程队列异步落盘 |
| 畸形图片 | 尺寸解析抛异常会中断整条连接 | 解析失败按「尺寸未知」放行 |

核心判定与转发已抽成 `mitm/CapturePolicy.kt` + `mitm/MitmEngine.kt` + `mitm/HttpCodec.kt`，
VPN 与代理两种方式共用同一份，行为一致。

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
│   ├── core/                   设置、存储、PDF、图片编辑、特权
│   ├── mitm/                   代理服务器、证书签发、HTTP 编解码、抓取判定
│   ├── vpn/                    VPN 服务 + 用户态 TCP/IP 栈 + 中继
│   └── ui/                     Compose 界面
└── assets/cert/                内置 CA 与叶子证书
```

## 技术要点

**VPN 模式**

- `VpnService.Builder` 下发 `10.66.66.2/32` + 默认路由，App 把自己 `addDisallowedApplication` 排除，
  否则本进程的 socket 会再次进 TUN 造成死循环
- TUN 里读到的是裸 IP 包，回包必须自己算对 IP/TCP/UDP 校验和，否则内核直接丢弃
- 445/443 上的 TLS：先读 ClientHello 取 SNI，再用内置 CA 现场签一张对应域名的证书，
  用 `SSLEngine` 在虚拟连接上做服务端握手 —— 不依赖 `SSLSocket`，因为这里根本没有 Socket
- 序列号统一换算成「相对偏移」，32 位回绕、重传、乱序都在小整数区间内计算
- UDP：DNS 转发到系统真实 DNS；QUIC 回 ICMP 端口不可达，促使 App 降级到可抓的 TCP

**证书**

`mitm/CertAuthority.kt` 里是一个纯 JDK 实现的 X.509 签发器（不引入 BouncyCastle）：
- SAN 按域名/IP 分别用 `dNSName` / `iPAddress`
- 带 `extendedKeyUsage=serverAuth`、`subjectKeyIdentifier`、`authorityKeyIdentifier`
- 每个域名一张，进程内缓存

**PDF**

JPEG 用 `/DCTDecode` 原始字节直嵌，零损失、不重新编码；PNG/WebP 先 `FlateDecode` 压缩再嵌入。

## 已知限制

- VPN 模式抓不到使用 QUIC 且拒绝降级的流量（UDP 上的加密内容无法解密）
- 使用自签名 + 双向校验（mTLS）或做了证书 pinning 的 App 只能直通，抓不到图
- 代理方式仍只处理 HTTP/1.1
- VPN 与其它 VPN 类应用互斥（系统只允许一个活动 VPN）

## 许可

仅供个人学习与研究使用。
