#include "http_parser.h"

#include <cstring>
#include <cstdlib>
#include <algorithm>

namespace http {

static std::string lower(std::string s) {
    for (auto& c : s) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
    return s;
}

bool HttpParser::isImageContentType(const std::string& ct) {
    std::string l = lower(ct);
    return l.rfind("image/", 0) == 0;
}

bool HttpParser::sniffImage(const uint8_t* d, size_t n, const char*& ext) {
    if (!d || n < 12) return false;

    // JPEG: FF D8 FF
    if (d[0] == 0xFF && d[1] == 0xD8 && d[2] == 0xFF) { ext = "jpg"; return true; }
    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if (d[0] == 0x89 && d[1] == 0x50 && d[2] == 0x4E && d[3] == 0x47 &&
        d[4] == 0x0D && d[5] == 0x0A) { ext = "png"; return true; }
    // GIF: GIF8
    if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F' && d[3] == '8') { ext = "gif"; return true; }
    // WebP: RIFF....WEBP
    if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F' &&
        d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') { ext = "webp"; return true; }
    // HEIF/AVIF: ....ftyp
    if (n > 12 && d[4] == 'f' && d[5] == 't' && d[6] == 'y' && d[7] == 'p') {
        if ((d[8] == 'h' && d[9] == 'e') || (d[8] == 'm' && d[9] == 'i') ||
            (d[8] == 'a' && d[9] == 'v')) { ext = "heic"; return true; }
    }
    return false;
}

bool HttpParser::parseHeaders(const std::string& head,
                              std::string& contentType,
                              long& contentLength,
                              bool& chunked,
                              int& statusCode) {
    contentLength = -1;
    chunked = false;
    statusCode = 0;

    // 第一行：HTTP/1.1 200 OK
    size_t eol = head.find("\r\n");
    if (eol == std::string::npos) return false;
    std::string firstLine = head.substr(0, eol);
    if (firstLine.rfind("HTTP/", 0) != 0) return false;
    size_t sp1 = firstLine.find(' ');
    if (sp1 != std::string::npos) {
        statusCode = atoi(firstLine.c_str() + sp1 + 1);
    }
    if (statusCode != 200) return false;

    size_t pos = eol + 2;
    while (pos < head.size()) {
        size_t next = head.find("\r\n", pos);
        if (next == std::string::npos) next = head.size();
        if (next == pos) break;  // 空行，头部结束
        std::string line = head.substr(pos, next - pos);
        size_t colon = line.find(':');
        if (colon != std::string::npos) {
            std::string k = lower(line.substr(0, colon));
            std::string v = line.substr(colon + 1);
            // trim
            size_t s = v.find_first_not_of(" \t");
            if (s != std::string::npos) v = v.substr(s);
            if (k == "content-type") contentType = v;
            else if (k == "content-length") contentLength = atol(v.c_str());
            else if (k == "transfer-encoding" && lower(v).find("chunked") != std::string::npos)
                chunked = true;
        }
        pos = next + 2;
    }
    return true;
}

size_t HttpParser::decodeChunked(const uint8_t* data, size_t len,
                                 std::vector<uint8_t>& out, bool& complete) {
    complete = false;
    size_t pos = 0;
    while (pos < len) {
        // 读 chunk size 行
        size_t lineEnd = pos;
        while (lineEnd + 1 < len && !(data[lineEnd] == '\r' && data[lineEnd + 1] == '\n')) lineEnd++;
        if (lineEnd + 1 >= len) return pos;  // 不完整
        std::string sizeLine(reinterpret_cast<const char*>(data + pos), lineEnd - pos);
        size_t semi = sizeLine.find(';');
        if (semi != std::string::npos) sizeLine = sizeLine.substr(0, semi);
        long chunkSize = strtol(sizeLine.c_str(), nullptr, 16);
        if (chunkSize < 0) return pos;
        pos = lineEnd + 2;
        if (chunkSize == 0) { complete = true; return pos; }  // 结束
        if (pos + chunkSize > len) return pos;  // 不完整
        out.insert(out.end(), data + pos, data + pos + chunkSize);
        pos += chunkSize + 2;  // 跳过 chunk 后的 CRLF
    }
    return pos;
}

bool HttpParser::parseResponse(const uint8_t* data, size_t len,
                               ImageCandidate& out, int& consumed) {
    consumed = -1;
    if (!data || len < 12) return false;

    // 找头部结束
    std::string buf(reinterpret_cast<const char*>(data),
                    std::min(len, static_cast<size_t>(64 * 1024)));
    size_t headEnd = buf.find("\r\n\r\n");
    if (headEnd == std::string::npos) {
        // HTTP/2 前言
        if (len >= 24 && memcmp(data, "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n", 24) == 0) {
            consumed = 24;
        }
        return false;
    }

    std::string head = buf.substr(0, headEnd + 2);
    std::string contentType;
    long contentLength = -1;
    bool chunked = false;
    int status = 0;

    if (!parseHeaders(head, contentType, contentLength, chunked, status)) {
        consumed = static_cast<int>(headEnd + 4);
        return false;
    }

    size_t bodyStart = headEnd + 4;
    std::vector<uint8_t> body;

    if (chunked) {
        bool complete = false;
        size_t used = decodeChunked(data + bodyStart, len - bodyStart, body, complete);
        if (!complete) return false;
        consumed = static_cast<int>(bodyStart + used);
    } else if (contentLength >= 0) {
        if (len < bodyStart + static_cast<size_t>(contentLength)) return false;
        body.assign(data + bodyStart, data + bodyStart + contentLength);
        consumed = static_cast<int>(bodyStart + contentLength);
    } else {
        // 无长度：读到缓冲区末尾
        body.assign(data + bodyStart, data + len);
        consumed = static_cast<int>(len);
    }

    const char* ext = nullptr;
    if (!sniffImage(body.data(), body.size(), ext)) {
        return false;
    }
    if (!isImageContentType(contentType) && ext == nullptr) {
        return false;
    }

    out.contentType = contentType;
    out.body = std::move(body);
    return true;
}

}  // namespace http
