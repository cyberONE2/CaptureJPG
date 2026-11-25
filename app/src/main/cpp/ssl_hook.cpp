#include <jni.h>
#include <dlfcn.h>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <string>
#include <vector>
#include <mutex>
#include <unistd.h>
#include <sys/stat.h>
#include <android/log.h>

#include "inline_hook.h"
#include "http_parser.h"
#include "byte_writer.h"

#define LOG_TAG "CapJPG-Native"

// native 日志同时写 /sdcard/Download/JPGGrab/_native.log，
// 因为 LSPosed 进程里的 logcat 不一定能看到。
static void nativeLogToFile(const char* level, const char* fmt, va_list ap);

static void nativeLog(int prio, const char* level, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    __android_log_vprint(prio, LOG_TAG, fmt, ap);
    va_end(ap);

    va_list ap2;
    va_start(ap2, fmt);
    nativeLogToFile(level, fmt, ap2);
    va_end(ap2);
}

#define LOGI(...) nativeLog(ANDROID_LOG_INFO, "I", __VA_ARGS__)
#define LOGW(...) nativeLog(ANDROID_LOG_WARN, "W", __VA_ARGS__)
#define LOGE(...) nativeLog(ANDROID_LOG_ERROR, "E", __VA_ARGS__)

static void nativeLogToFile(const char* level, const char* fmt, va_list ap) {
    static const char* paths[] = {
            "/storage/emulated/0/Download/JPGGrab/_native.log",
            "/sdcard/Download/JPGGrab/_native.log",
    };
    char msg[1024];
    vsnprintf(msg, sizeof(msg), fmt, ap);

    for (const char* p : paths) {
        FILE* f = fopen(p, "a");
        if (!f) continue;
        time_t now = time(nullptr);
        struct tm tmv;
        localtime_r(&now, &tmv);
        fprintf(f, "%02d:%02d:%02d %s %s\n",
                tmv.tm_hour, tmv.tm_min, tmv.tm_sec, level, msg);
        fclose(f);
        break;
    }
}

// ---------------------------------------------------------------------------
// 配置：由 Java 层在加载库后调用 nativeSetConfig 设置
// ---------------------------------------------------------------------------
static std::mutex g_lock;
static std::string g_saveDir = "/storage/emulated/0/Download/JPGGrab";
static long long g_minBytes = 8 * 1024;
static long long g_maxBytes = 2 * 1024 * 1024;
static bool g_enabled = true;
static int g_savedCount = 0;

// 要抓的图片类型（从配置文件读，默认 JPG+PNG）
static bool g_typeJpg = true;
static bool g_typePng = true;
static bool g_typeWebp = true;
static bool g_typeGif = false;
static bool g_typeHeic = false;
static bool g_typeBmp = false;

// ---------------------------------------------------------------------------
// 从配置文件自读设置（不依赖 Java 传参，避免时序问题）
// ---------------------------------------------------------------------------
static long long g_lastCfgCheck = 0;

static void reloadConfigFromFile() {
    time_t now = time(nullptr);
    // 每 2 秒最多读一次
    if (now == g_lastCfgCheck) return;
    g_lastCfgCheck = now;

    const char* dirs[] = {
            "/storage/emulated/0/Download/JPGGrab",
            "/sdcard/Download/JPGGrab",
    };
    for (const char* d : dirs) {
        std::string path = std::string(d) + "/_lsp_config.txt";
        FILE* f = fopen(path.c_str(), "r");
        if (!f) continue;

        char line[512];
        long long minB = -1, maxB = -1;
        std::string types;
        while (fgets(line, sizeof(line), f)) {
            long long v = atoll(line + (line[0] ? 1 : 0));
            if (strncmp(line, "minBytes=", 9) == 0) minB = v;
            else if (strncmp(line, "maxBytes=", 9) == 0) maxB = v;
            else if (strncmp(line, "imageTypes=", 11) == 0) {
                types = line + 11;
                // 去掉行尾空白/换行
                while (!types.empty() &&
                       (types.back() == '\n' || types.back() == '\r' || types.back() == ' '))
                    types.pop_back();
            }
        }
        fclose(f);

        // 解析类型列表
        if (!types.empty()) {
            auto has = [&](const char* n) {
                return types.find(n) != std::string::npos;
            };
            bool nJpg = has("JPG"), nPng = has("PNG"), nWebp = has("WEBP");
            bool nGif = has("GIF"), nHeic = has("HEIC"), nBmp = has("BMP");
            if (nJpg != g_typeJpg || nPng != g_typePng || nWebp != g_typeWebp ||
                nGif != g_typeGif || nHeic != g_typeHeic || nBmp != g_typeBmp) {
                g_typeJpg = nJpg; g_typePng = nPng; g_typeWebp = nWebp;
                g_typeGif = nGif; g_typeHeic = nHeic; g_typeBmp = nBmp;
                LOGI("抓取类型更新：JPG=%d PNG=%d WEBP=%d GIF=%d HEIC=%d BMP=%d",
                     nJpg, nPng, nWebp, nGif, nHeic, nBmp);
            }
        }

        bool changed = false;
        if (minB >= 0 && minB != g_minBytes) {
            LOGI("配置更新 minBytes: %lld -> %lld", g_minBytes, minB);
            g_minBytes = minB;
            changed = true;
        }
        if (maxB > 0 && maxB != g_maxBytes) {
            LOGI("配置更新 maxBytes: %lld -> %lld", g_maxBytes, maxB);
            g_maxBytes = maxB;
            changed = true;
        }
        if (changed) {
            LOGI("当前过滤区间：%lldKB ~ %lldKB",
                 g_minBytes / 1024, g_maxBytes / 1024);
        }
        return;
    }
}

// ---------------------------------------------------------------------------
// 去重：内容哈希 + 已保存集合
// ---------------------------------------------------------------------------
#include <unordered_set>

static std::mutex g_dedupLock;
static std::unordered_set<unsigned long long> g_savedHashes;

// 持久化哈希索引文件路径（相对 saveDir）
static const char* HASH_INDEX_NAME = "_native_hashes.txt";

static void loadHashIndex() {
    if (g_saveDir.empty()) return;
    std::string path = g_saveDir + "/" + HASH_INDEX_NAME;
    FILE* f = fopen(path.c_str(), "r");
    if (!f) return;
    unsigned long long v;
    std::lock_guard<std::mutex> lk(g_dedupLock);
    while (fscanf(f, "%llx", &v) == 1) {
        g_savedHashes.insert(v);
    }
    fclose(f);
    LOGI("载入历史哈希 %zu 条", g_savedHashes.size());
}

static void appendHashIndex(unsigned long long h) {
    if (g_saveDir.empty()) return;
    std::string path = g_saveDir + "/" + HASH_INDEX_NAME;
    mkdir(g_saveDir.c_str(), 0775);
    FILE* f = fopen(path.c_str(), "a");
    if (!f) return;
    fprintf(f, "%llx\n", h);
    fclose(f);
}

// FNV-1a 64 位，够快够用
static unsigned long long hashBytes(const uint8_t* d, size_t n) {
    unsigned long long h = 1469598103934665603ULL;
    for (size_t i = 0; i < n; ++i) {
        h ^= d[i];
        h *= 1099511628211ULL;
    }
    h ^= n;              // 长度也参与，避免前缀相同误判
    return h;
}

// 回调：通知 Java 层「抓到了一张图」，用于日志与刷新 UI
static JavaVM* g_vm = nullptr;
static jobject g_callback = nullptr;   // 全局引用，指向 Java 侧的回调对象
static jmethodID g_onImage = nullptr;

// ---------------------------------------------------------------------------
// 每个 SSL 连接各自的累加缓冲（用 SSL* 指针做 key）
// ---------------------------------------------------------------------------
struct SslBuffer {
    std::vector<uint8_t> data;   // 累积的明文
    std::string host;            // SNI / 地址，尽力而为
};

static std::mutex g_bufLock;
static std::vector<std::pair<void*, SslBuffer>> g_buffers;

static SslBuffer* bufferFor(void* ssl) {
    std::lock_guard<std::mutex> lk(g_bufLock);
    for (auto& kv : g_buffers) {
        if (kv.first == ssl) return &kv.second;
    }
    if (g_buffers.size() > 64) g_buffers.erase(g_buffers.begin());  // 防无限增长
    g_buffers.emplace_back(ssl, SslBuffer{});
    return &g_buffers.back().second;
}

static void dropBuffer(void* ssl) {
    std::lock_guard<std::mutex> lk(g_bufLock);
    for (auto it = g_buffers.begin(); it != g_buffers.end(); ++it) {
        if (it->first == ssl) { g_buffers.erase(it); return; }
    }
}

// ---------------------------------------------------------------------------
// 落盘
// ---------------------------------------------------------------------------
static void writeImageFile(const std::vector<uint8_t>& body, const char* ext) {
    if (body.empty()) return;

    // 每次保存前刷新配置，保证设置改了立刻生效
    reloadConfigFromFile();

    long long sz = static_cast<long long>(body.size());
    if (!g_enabled) {
        LOGI("抓图已关闭，跳过 %lldB", sz);
        return;
    }
    if (g_minBytes > 0 && sz < g_minBytes) {
        LOGI("拦截 %lldB（%lldKB）< 最小 %lldKB", sz, sz / 1024, g_minBytes / 1024);
        return;
    }
    if (g_maxBytes > 0 && sz > g_maxBytes) {
        LOGI("拦截 %lldB（%lldKB）> 上限 %lldKB", sz, sz / 1024, g_maxBytes / 1024);
        return;
    }
    // 类型过滤：只保留用户勾选的格式
    bool typeOk = false;
    if (strcmp(ext, "jpg") == 0) typeOk = g_typeJpg;
    else if (strcmp(ext, "png") == 0) typeOk = g_typePng;
    else if (strcmp(ext, "webp") == 0) typeOk = g_typeWebp;
    else if (strcmp(ext, "gif") == 0) typeOk = g_typeGif;
    else if (strcmp(ext, "heic") == 0) typeOk = g_typeHeic;
    else if (strcmp(ext, "bmp") == 0) typeOk = g_typeBmp;
    else typeOk = false;

    if (!typeOk) {
        LOGI("拦截 %lldB：类型 %s 未勾选", sz, ext);
        return;
    }

    LOGI("通过过滤 %lldB（%lldKB）%s，区间 %lldKB~%lldKB",
         sz, sz / 1024, ext, g_minBytes / 1024, g_maxBytes / 1024);

    // 内容去重：同一张图反复请求只留一份
    unsigned long long h = hashBytes(body.data(), body.size());
    {
        std::lock_guard<std::mutex> lk(g_dedupLock);
        if (!g_savedHashes.insert(h).second) {
            LOGI("跳过 %lldB：内容重复（hash=%llx）", sz, h);
            return;
        }
    }
    // 跨进程/跨重启兜底：同哈希文件已存在则跳过（文件名里带 hash 后缀）
    // 这里用 .hashes 索引文件持久化，见 writeImageFile 末尾

    char stamp[32];
    time_t now = time(nullptr);
    struct tm tmv;
    localtime_r(&now, &tmv);
    strftime(stamp, sizeof(stamp), "%Y%m%d%H%M%S", &tmv);

    char name[160];
    snprintf(name, sizeof(name), "%s/%lld_native_%d.%s",
             g_saveDir.c_str(), static_cast<long long>(now), g_savedCount++, ext);

    FILE* f = fopen(name, "wb");
    if (!f) {
        LOGW("打不开 %s", name);
        return;
    }
    fwrite(body.data(), 1, body.size(), f);
    fclose(f);
    appendHashIndex(h);
    LOGI("抓到 %lldB → %s", sz, name);

    // 通知 Java
    if (g_vm && g_callback && g_onImage) {
        JNIEnv* env = nullptr;
        bool attached = false;
        if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (g_vm->AttachCurrentThread(&env, nullptr) == JNI_OK) attached = true;
        }
        if (env) {
            env->CallVoidMethod(g_callback, g_onImage, static_cast<jlong>(sz));
            if (attached) g_vm->DetachCurrentThread();
        }
    }
}

// ---------------------------------------------------------------------------
// 处理明文片段
// ---------------------------------------------------------------------------
static void consumePlain(const uint8_t* data, size_t len, void* ssl) {
    if (!g_enabled || !data || len == 0) return;

    SslBuffer* buf = bufferFor(ssl);
    io::append(buf->data, data, len);

    // 缓冲防爆：超过 8MB 只留末尾
    if (buf->data.size() > 8 * 1024 * 1024) {
        buf->data = io::tailOf(buf->data, 1 * 1024 * 1024);
    }

    // 反复尝试从缓冲区头部解析
    for (int guard = 0; guard < 32; ++guard) {
        http::ImageCandidate cand;
        int consumed = -1;
        bool ok = http::HttpParser::parseResponse(
                buf->data.data(), buf->data.size(), cand, consumed);

        if (consumed > 0 && consumed <= static_cast<int>(buf->data.size())) {
            buf->data.erase(buf->data.begin(), buf->data.begin() + consumed);
        } else if (consumed < 0) {
            break;   // 数据不足以构成完整报文，等下次
        }

        if (ok) {
            const char* ext = nullptr;
            if (http::HttpParser::sniffImage(cand.body.data(), cand.body.size(), ext)) {
                writeImageFile(cand.body, ext);
            }
        }

        if (buf->data.empty()) break;
    }
}

// ---------------------------------------------------------------------------
// SSL hook
// ---------------------------------------------------------------------------
using SslWriteFn = int (*)(void* ssl, const void* buf, int num);
using SslReadFn = int (*)(void* ssl, void* buf, int num);

static SslWriteFn g_origWrite = nullptr;
static SslReadFn g_origRead = nullptr;

static int hook_SSL_write(void* ssl, const void* buf, int num) {
    int r = g_origWrite ? g_origWrite(ssl, buf, num) : -1;
    if (r > 0 && buf) {
        // 写方向是请求，图片通常在读方向，但有些接口用 POST 返回体
        consumePlain(static_cast<const uint8_t*>(buf), static_cast<size_t>(r), ssl);
    }
    return r;
}

static int hook_SSL_read(void* ssl, void* buf, int num) {
    int r = g_origRead ? g_origRead(ssl, buf, num) : -1;
    if (r > 0 && buf) {
        consumePlain(static_cast<const uint8_t*>(buf), static_cast<size_t>(r), ssl);
    }
    return r;
}

static hook::InlineHook g_hookWrite;
static hook::InlineHook g_hookRead;

static bool installHooks() {
    bool any = false;

    // App 还没发起 HTTPS 请求时，libssl.so 可能尚未被加载。
    // 这里主动 dlopen 一次，保证后面 dlsym 能拿到 SSL_read / SSL_write。
    // 用 RTLD_NOLOAD 优先（已加载就复用），失败再真正加载。
    const char* candidates[] = {
            "libssl.so",
            "/apex/com.android.conscrypt/lib64/libssl.so",
            "/system/lib64/libssl.so",
    };
    for (const char* lib : candidates) {
        void* h = dlopen(lib, RTLD_NOW | RTLD_NOLOAD);
        if (!h) h = dlopen(lib, RTLD_NOW);
        if (h) {
            LOGI("libssl 已就绪：%s", lib);
            break;
        }
    }

    void* w = hook::findSslSymbol("SSL_write");
    if (w) {
        void* orig = nullptr;
        if (g_hookWrite.install(w, reinterpret_cast<void*>(hook_SSL_write), &orig)) {
            g_origWrite = reinterpret_cast<SslWriteFn>(orig);
            LOGI("SSL_write hook 成功 @ %p", w);
            any = true;
        } else {
            LOGW("SSL_write hook 失败");
        }
    } else {
        LOGW("找不到 SSL_write");
    }

    void* r = hook::findSslSymbol("SSL_read");
    if (r) {
        void* orig = nullptr;
        if (g_hookRead.install(r, reinterpret_cast<void*>(hook_SSL_read), &orig)) {
            g_origRead = reinterpret_cast<SslReadFn>(orig);
            LOGI("SSL_read hook 成功 @ %p", r);
            any = true;
        } else {
            LOGW("SSL_read hook 失败");
        }
    } else {
        LOGW("找不到 SSL_read");
    }

    return any;
}

// ---------------------------------------------------------------------------
// JNI 导出
// ---------------------------------------------------------------------------
extern "C" JNIEXPORT void JNICALL
Java_com_yg_capturejpg_lsp_NativeSslHook_nativeSetConfig(
        JNIEnv* env, jclass,
        jstring saveDir, jlong minBytes, jlong maxBytes, jboolean enabled) {
    std::lock_guard<std::mutex> lk(g_lock);
    if (saveDir) {
        const char* s = env->GetStringUTFChars(saveDir, nullptr);
        if (s) {
            g_saveDir = s;
            env->ReleaseStringUTFChars(saveDir, s);
        }
    }
    g_minBytes = minBytes;
    g_maxBytes = maxBytes;
    g_enabled = enabled == JNI_TRUE;
    LOGI("配置：dir=%s min=%lld max=%lld enabled=%d",
         g_saveDir.c_str(), g_minBytes, g_maxBytes, g_enabled ? 1 : 0);
    loadHashIndex();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yg_capturejpg_lsp_NativeSslHook_nativeStart(JNIEnv* env, jclass, jobject callback) {
    env->GetJavaVM(&g_vm);
    if (callback) {
        g_callback = env->NewGlobalRef(callback);
        jclass cls = env->GetObjectClass(callback);
        g_onImage = env->GetMethodID(cls, "onImage", "(J)V");
        env->DeleteLocalRef(cls);
    }
    bool ok = installHooks();
    LOGI("nativeStart 结果=%d", ok ? 1 : 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yg_capturejpg_lsp_NativeSslHook_nativeStatus(JNIEnv* env, jclass) {
    char buf[512];
    snprintf(buf, sizeof(buf),
             "SSL_write hook=%s\nSSL_read hook=%s\n已保存=%d\n目录=%s\n"
             "上限=%lldKB 最小=%lldKB",
             g_hookWrite.installed() ? "已安装" : "未安装",
             g_hookRead.installed() ? "已安装" : "未安装",
             g_savedCount, g_saveDir.c_str(),
             g_maxBytes / 1024, g_minBytes / 1024);
    return env->NewStringUTF(buf);
}
