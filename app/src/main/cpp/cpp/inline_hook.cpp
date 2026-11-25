#include "inline_hook.h"

#include <dlfcn.h>
#include <sys/mman.h>
#include <unistd.h>
#include <cstring>
#include <cstdio>
#include <android/log.h>

#define LOG_TAG "CapJPG-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace hook {

#if defined(__aarch64__)

// ARM64 绝对跳转：ldr x17, #8 ; br x17 ; .quad target
// 共 16 字节
static constexpr size_t kPatchSize = 16;

static void writeAbsoluteJump(uint8_t* dst, void* target) {
    uint32_t* p = reinterpret_cast<uint32_t*>(dst);
    // ldr x17, #8   -> 0x58000051
    p[0] = 0x58000051;
    // br x17        -> 0xD61F0220
    p[1] = 0xD61F0220;
    // 后 8 字节放目标地址
    memcpy(dst + 8, &target, sizeof(void*));
}

static void makeWritable(void* addr, size_t len) {
    long pageSize = sysconf(_SC_PAGESIZE);
    uintptr_t start = reinterpret_cast<uintptr_t>(addr) & ~(pageSize - 1);
    uintptr_t end = (reinterpret_cast<uintptr_t>(addr) + len + pageSize - 1) & ~(pageSize - 1);
    mprotect(reinterpret_cast<void*>(start), end - start,
             PROT_READ | PROT_WRITE | PROT_EXEC);
}

static void flushCache(void* addr, size_t len) {
    __builtin___clear_cache(reinterpret_cast<char*>(addr),
                            reinterpret_cast<char*>(addr) + len);
}

InlineHook::~InlineHook() { uninstall(); }

bool InlineHook::install(void* target, void* replace, void** original) {
    if (installed_ || !target || !replace) return false;

    target_ = target;
    patchSize_ = kPatchSize;

    // trampoline = 原指令备份 + 跳回原函数
    // 大小：kPatchSize（备份）+ 16（跳回）
    size_t trampSize = kPatchSize + 32;
    void* tramp = mmap(nullptr, trampSize, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tramp == MAP_FAILED) {
        LOGW("mmap trampoline 失败");
        return false;
    }
    trampoline_ = tramp;

    makeWritable(target, kPatchSize);

    // 1. 备份原函数前 kPatchSize 字节
    memcpy(tramp, target, kPatchSize);

    // 2. trampoline 末尾跳回 target + kPatchSize
    void* back = reinterpret_cast<uint8_t*>(target) + kPatchSize;
    writeAbsoluteJump(reinterpret_cast<uint8_t*>(tramp) + kPatchSize, back);

    mprotect(tramp, trampSize, PROT_READ | PROT_EXEC);
    flushCache(tramp, trampSize);

    // 3. 目标处写入跳转
    writeAbsoluteJump(reinterpret_cast<uint8_t*>(target), replace);
    flushCache(target, kPatchSize);

    if (original) *original = trampoline_;
    installed_ = true;
    LOGI("hook 安装成功 target=%p trampoline=%p", target_, trampoline_);
    return true;
}

void InlineHook::uninstall() {
    if (!installed_) return;
    makeWritable(target_, patchSize_);
    // 这里无法还原原始字节（已被覆盖），所以卸载仅作标记。
    // 实际使用中 hook 一旦装上就保持到进程结束，不卸载。
    installed_ = false;
}

#else  // 非 arm64：不做 hook，返回失败

InlineHook::~InlineHook() {}
bool InlineHook::install(void* target, void* replace, void** original) { return false; }
void InlineHook::uninstall() {}

#endif

void* findSymbol(const char* libName, const char* symbol) {
    // 注意：不要 dlclose。一旦 close，libssl 可能被卸载，
    // 之后 hook 到的地址就失效了（表现为 nativeStart 返回 false 但日志没有报错）。
    void* handle = dlopen(libName, RTLD_NOW | RTLD_NOLOAD);
    if (!handle) {
        handle = dlopen(libName, RTLD_NOW);
    }
    if (!handle) {
        LOGW("dlopen %s 失败: %s", libName, dlerror());
        return nullptr;
    }
    dlerror();  // 清空错误状态
    void* addr = dlsym(handle, symbol);
    if (!addr) {
        LOGW("dlsym %s in %s 失败: %s", symbol, libName, dlerror());
    } else {
        LOGI("找到符号 %s @ %p (in %s)", symbol, addr, libName);
    }
    // 故意不 dlclose：保持库常驻，地址才有效
    return addr;
}

// ---------------------------------------------------------------------------
// 更强的符号查找：直接从已加载模块的 ELF 符号表里读
// BoringSSL 在部分 Android 版本对 dlsym 隐藏了 SSL_read/SSL_write，
// 但符号表里仍然有，可以从内存镜像里算出来。
// ---------------------------------------------------------------------------
#include <link.h>
#include <elf.h>
#include <cstring>
#include <cstdio>

struct SslModuleInfo {
    uintptr_t base = 0;
    const char* path = nullptr;
    bool found = false;
};

static int findSslModuleCallback(struct dl_phdr_info* info, size_t, void* data) {
    auto* out = static_cast<SslModuleInfo*>(data);
    if (!info->dlpi_name) return 0;
    const char* n = info->dlpi_name;
    // 只认 libssl（conscrypt 的）
    if (strstr(n, "libssl.so") || strstr(n, "libssl_boringssl.so")) {
        out->base = info->dlpi_addr;
        out->path = n;
        out->found = true;
        return 1;   // 停止遍历
    }
    return 0;
}

// 在模块的 .dynsym 里按名字找函数地址
static void* findInModuleSymbols(uintptr_t base, const char* symbol) {
    if (!base) return nullptr;
    auto* ehdr = reinterpret_cast<const ElfW(Ehdr)*>(base);
    if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0) return nullptr;

    auto* phdr = reinterpret_cast<const ElfW(Phdr)*>(base + ehdr->e_phoff);
    uintptr_t dynsym = 0, dynstr = 0;
    size_t dynsymSz = 0, dynstrSz = 0;

    for (int i = 0; i < ehdr->e_phnum; ++i) {
        if (phdr[i].p_type != PT_DYNAMIC) continue;
        auto* dyn = reinterpret_cast<const ElfW(Dyn)*>(base + phdr[i].p_offset);
        for (; dyn->d_tag != DT_NULL; ++dyn) {
            switch (dyn->d_tag) {
                case DT_SYMTAB: dynsym = dyn->d_un.d_ptr; break;
                case DT_STRTAB: dynstr = dyn->d_un.d_ptr; break;
                case DT_SYMENT: break;
            }
        }
        break;
    }
    // Android 上 d_ptr 已是运行时地址；若为小值则需加 base
    if (dynsym && dynsym < base) dynsym += base;
    if (dynstr && dynstr < base) dynstr += base;
    if (!dynsym || !dynstr) return nullptr;

    auto* sym = reinterpret_cast<const ElfW(Sym)*>(dynsym);
    const char* strtab = reinterpret_cast<const char*>(dynstr);
    // 通过 section header 拿符号数量不可靠，用 GNU hash 或线性扫描上限
    // 简化：线性扫描到空名字为止（通常安全）
    for (size_t i = 0; i < 65536; ++i) {
        const char* name = strtab + sym[i].st_name;
        if (sym[i].st_name == 0) continue;
        if (strcmp(name, symbol) == 0) {
            if (sym[i].st_value == 0) return nullptr;
            return reinterpret_cast<void*>(base + sym[i].st_value);
        }
    }
    return nullptr;
}

void* findSslSymbol(const char* symbol) {
    // ① 先走标准 dlsym（多数情况够用）
    const char* libs[] = {
            "libssl.so",
            "libssl_boringssl.so",
            "/apex/com.android.conscrypt/lib64/libssl.so",
            "/system/lib64/libssl.so",
    };
    for (const char* lib : libs) {
        if (void* p = findSymbol(lib, symbol)) return p;
    }

    // ② 兜底：直接从已加载模块的符号表算
    SslModuleInfo info;
    dl_iterate_phdr(findSslModuleCallback, &info);
    if (info.found) {
        LOGI("通过 dl_iterate_phdr 找到 %s @ %p", info.path, (void*)info.base);
        void* p = findInModuleSymbols(info.base, symbol);
        if (p) {
            LOGI("从符号表算出 %s @ %p", symbol, p);
            return p;
        }
        LOGW("符号表里也没有 %s", symbol);
    } else {
        LOGW("dl_iterate_phdr 没找到 libssl");
    }
    return nullptr;
}

}  // namespace hook
