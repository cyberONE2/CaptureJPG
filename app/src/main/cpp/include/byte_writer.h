#pragma once
#include <cstdint>
#include <cstddef>
#include <vector>

namespace io {

/** 把字节追加到 vector，失败不抛异常 */
void append(std::vector<uint8_t>& v, const void* data, size_t len);

/** 从缓冲区末尾取最多 n 字节 */
std::vector<uint8_t> tailOf(const std::vector<uint8_t>& v, size_t n);

}  // namespace io
