#pragma once
#include <cstdint>
#include <cstddef>
#include <string>
#include <vector>

namespace http {

/** HTTP 报文里抽出来的图片候选 */
struct ImageCandidate {
    std::string url;
    std::string contentType;
    std::vector<uint8_t> body;
};

/**
 * 极简 HTTP 解析器：从 TLS 明文流里识别一个完整的 HTTP/1.1 响应，
 * 取它的 Content-Type / body，交给上层判断是不是图片。
 *
 * 不支持 HTTP/2 帧解析 —— 但 SSL_write/SSL_read 层面看到的明文，
 * 对 HTTP/2 是二进制帧；这里先只处理 1.1，h2 走另外的判断（见 ssl_hook.cpp）。
 */
class HttpParser {
public:
    /**
     * 尝试从缓冲区解析一个响应。
     * @param data 缓冲区
     * @param len 长度
     * @param out 解析结果
     * @param consumed 返回本次消费的字节数（-1 表示数据不完整）
     * @return 是否解析到一个完整响应
     */
    static bool parseResponse(const uint8_t* data, size_t len,
                              ImageCandidate& out, int& consumed);

    /** 判断 Content-Type 是否为图片 */
    static bool isImageContentType(const std::string& ct);

    /** 按 magic number 判断字节是不是图片；同时给出扩展名 */
    static bool sniffImage(const uint8_t* data, size_t len, const char*& ext);

private:
    static bool parseHeaders(const std::string& head,
                             std::string& contentType,
                             long& contentLength,
                             bool& chunked,
                             int& statusCode);
    static size_t decodeChunked(const uint8_t* data, size_t len,
                                std::vector<uint8_t>& out, bool& complete);
};

}  // namespace http
