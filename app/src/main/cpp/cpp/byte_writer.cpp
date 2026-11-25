#include "byte_writer.h"

namespace io {

void append(std::vector<uint8_t>& v, const void* data, size_t len) {
    if (!data || len == 0) return;
    const uint8_t* p = static_cast<const uint8_t*>(data);
    v.insert(v.end(), p, p + len);
}

std::vector<uint8_t> tailOf(const std::vector<uint8_t>& v, size_t n) {
    if (v.size() <= n) return v;
    return std::vector<uint8_t>(v.end() - n, v.end());
}

}  // namespace io
