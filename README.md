# 应用抓包JPG

Android 图片抓取工具：从任意 App 的 HTTPS 流量中提取图片，支持预览、裁剪、排序，一键合成无损 PDF。

> 包名 `com.yg.capturejpg` · 应用名「应用抓包JPG」

## 功能

**两种抓取方式**

| 方式 | 原理 | 需要 |
|---|---|---|
| **MITM 代理** | 本地 HTTP 代理 + 动态签发证书 | root（自动设置系统代理）/ 手动配置 |
| **LSPosed 模块** | native 层 hook `SSL_read` / `SSL_write` | LSPosed + root |

LSPosed 方式在 native 层 hook BoringSSL，因此：

- **天然支持 HTTP/2** —— 拿到的是 TLS 解密后的明文，与帧格式无关
- **无视证书固定** —— pinning 在握手后校验，而 `SSL_read` 在握手完成后才调用
- 不需要装 CA、不需要设代理

**图片处理**

- 全屏预览、双指缩放、左右滑动
- 多选删除、手动排序
- 裁剪、白块遮罩、涂白
- 一键生成 PDF（JPEG 零损失直嵌 `/DCTDecode`，PNG/WebP 走 `/FlateDecode`）

**抓取控制**

- 体积区间过滤（最小 KB ~ 单张上限 MB）
- 内容去重（FNV-1a 哈希，持久化索引跨重启有效）
- 图片类型多选：JPG / PNG / WebP / GIF / HEIC / BMP
- 域名白名单 / 黑名单
- 丢弃缩略图、按像素尺寸过滤

## 构建

### 环境

- JDK 17
- Android SDK（compileSdk 34）
- Android NDK 26.1.10909125

### native 库

宿主为 arm64 时，NDK 自带的 clang 是 x86_64 二进制无法直接运行，脚本改用系统 `clang-18` + NDK sysroot 交叉编译：

```sh
sh build-native.sh
```

产物输出到 `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/libcapturejpg.so`。

C++ 标准库**静态链接**（`libc++_static.a` + `libc++abi.a`，必须放在源文件之后），否则运行时 `dlopen` 会报 `cannot locate symbol "_ZNSt6__ndk15mutexD1Ev"`。

### APK

```sh
sh build.sh
```

产物：`dist/CaptureJPG-<version>.apk`

arm64 主机还需要替换 aapt2：

```sh
-Pandroid.aapt2FromMavenOverride=/usr/lib/android-sdk/build-tools/debian/aapt2
```

## 项目结构

```
app/src/main/
├── cpp/                        native SSL hook（C++）
│   ├── ssl_hook.cpp            JNI 入口 + SSL hook + 落盘
│   ├── cpp/inline_hook.cpp     ARM64 inline hook + ELF 符号表解析
│   ├── cpp/http_parser.cpp     HTTP/1.1 解析 + 图片类型识别
│   └── cpp/byte_writer.cpp
├── java/com/yg/capturejpg/
│   ├── core/                   设置、存储、PDF、图片编辑、特权
│   ├── lsp/LspHook.kt          LSPosed 模块入口
│   ├── lsp/NativeSslHook.kt    native 库的 Kotlin 封装
│   ├── mitm/                   代理服务器、证书签发
│   └── ui/                     Compose 界面
└── assets/
    ├── xposed_init             模块入口类名
    └── cert/                   内置 CA 与叶子证书
```

## 技术要点

**native SSL hook**

`SSL_read(buf, len)` 返回时 `buf` 里是解密明文，`SSL_write(buf, len)` 调用时 `buf` 是未加密明文。在这两个函数上挂 ARM64 inline hook（16 字节绝对跳转 + trampoline），就能旁观所有 HTTPS 流量，不参与握手、不校验证书。

每个 SSL 连接用 `SSL*` 指针做 key 维护独立缓冲区（`SSL_read` 可能只返回半个报文），凑够完整响应才解析。

部分 ROM 对 `dlsym` 隐藏 BoringSSL 符号，因此加了兜底：用 `dl_iterate_phdr` 定位 libssl 基址，再直接解析 ELF 的 `.dynsym` 计算函数地址。

**配置下发**

模块跑在目标 App 进程里，读不到主 App 的 `SharedPreferences`。配置通过三个通道下发，按优先级：

1. `<保存目录>/_lsp_config.txt`（主 App 直接导出，最新）
2. `XSharedPreferences`（需要 `xposedsharedprefs=true`）
3. root 直接读 `shared_prefs/*.xml`

native 侧每 2 秒重读一次配置文件，改设置无需重启抓包。

**PDF**

JPEG 用 `/DCTDecode` 原始字节直嵌，零损失、不重新编码；PNG/WebP 先 `FlateDecode` 压缩再嵌入。

## 已知限制

- 代理方式只处理 HTTP/1.1
- LSPosed 方式只能 hook Java 层与 native SSL；QUIC / UDP 流量抓不到
- 部分 App 使用自定义加密或 native 网络栈，即使 hook 生效也需其真正调用 `SSL_read`/`SSL_write`
- 证书固定域名在代理方式下自动加入直通列表（会漏抓）

## 许可

仅供个人学习与研究使用。
