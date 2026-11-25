#pragma once
#include <cstdint>
#include <cstddef>

namespace hook {

class InlineHook {
public:
    InlineHook() = default;
    ~InlineHook();

    bool install(void* target, void* replace, void** original);
    void uninstall();
    bool installed() const { return installed_; }

private:
    void* target_ = nullptr;
    void* trampoline_ = nullptr;
    size_t patchSize_ = 0;
    bool installed_ = false;
};

void* findSymbol(const char* libName, const char* symbol);
void* findSslSymbol(const char* symbol);

}  // namespace hook
