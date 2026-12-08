package net.oh4ma.advancehotspot.web

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * 網頁設定用的最小 HTTP/1.1 實作：每條連線只處理一個請求，回應後即關閉。
 * 端點很少且只在熱點內使用，不需要為此引入完整的伺服器函式庫。
 */
class HttpRequest(
    val method: String,
    val path: String,
    /** 鍵一律為小寫。 */
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun cookie(name: String): String? = header("cookie")
        ?.split(';')
        ?.map { it.trim() }
        ?.firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')

    val bodyText: String get() = body.toString(Charsets.UTF_8)
}

class HttpResponse(
    val status: Int,
    val contentType: String,
    val body: ByteArray,
    val headers: List<Pair<String, String>> = emptyList(),
) {
    companion object {
        fun text(status: Int, text: String) =
            HttpResponse(status, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))
    }
}

/** 請求格式不正確；[status] 為要回給用戶端的狀態碼。 */
class HttpParseException(val status: Int, message: String) : Exception(message)

const val MAX_HEADER_BYTES = 16 * 1024
const val MAX_BODY_BYTES = 64 * 1024

/**
 * 讀取一個請求；連線在送出任何資料前就關閉時回傳 null。
 *
 * @throws HttpParseException 格式錯誤或超過大小上限。
 */
fun readRequest(input: InputStream): HttpRequest? {
    val head = readHead(input) ?: return null
    val lines = head.split("\r\n")
    val requestLine = lines.first().split(' ')
    if (requestLine.size != 3 || !requestLine[2].startsWith("HTTP/1.")) {
        throw HttpParseException(400, "Malformed request line")
    }
    val (method, target) = requestLine
    if (!target.startsWith('/')) throw HttpParseException(400, "Unsupported request target")

    val headers = mutableMapOf<String, String>()
    for (line in lines.drop(1)) {
        if (line.isEmpty()) continue
        val separator = line.indexOf(':')
        if (separator <= 0) throw HttpParseException(400, "Malformed header")
        headers[line.substring(0, separator).trim().lowercase()] = line.substring(separator + 1).trim()
    }
    if (headers.containsKey("transfer-encoding")) throw HttpParseException(501, "Chunked bodies are not supported")

    val length = headers["content-length"]?.let {
        it.toIntOrNull()?.takeIf { value -> value >= 0 } ?: throw HttpParseException(400, "Bad Content-Length")
    } ?: 0
    if (length > MAX_BODY_BYTES) throw HttpParseException(413, "Body too large")
    val body = ByteArray(length)
    var read = 0
    while (read < length) {
        val count = input.read(body, read, length - read)
        if (count < 0) throw HttpParseException(400, "Body ended early")
        read += count
    }
    return HttpRequest(method, target.substringBefore('?'), headers, body)
}

/** 讀到空行為止的請求標頭，不含結尾的空行。 */
private fun readHead(input: InputStream): String? {
    val buffer = ByteArrayOutputStream()
    var matched = 0
    while (true) {
        val byte = input.read()
        if (byte < 0) {
            if (buffer.size() == 0) return null
            throw HttpParseException(400, "Headers ended early")
        }
        buffer.write(byte)
        if (buffer.size() > MAX_HEADER_BYTES) throw HttpParseException(431, "Headers too large")
        // 依序比對 \r\n\r\n
        matched = when {
            byte == END_OF_HEAD[matched].code -> matched + 1
            byte == '\r'.code -> 1
            else -> 0
        }
        if (matched == END_OF_HEAD.length) break
    }
    val bytes = buffer.toByteArray()
    return String(bytes, 0, bytes.size - END_OF_HEAD.length, Charsets.ISO_8859_1)
}

private const val END_OF_HEAD = "\r\n\r\n"

fun writeResponse(output: OutputStream, response: HttpResponse) {
    val head = buildString {
        append("HTTP/1.1 ${response.status} ${reasonPhrase(response.status)}\r\n")
        append("Content-Type: ${response.contentType}\r\n")
        append("Content-Length: ${response.body.size}\r\n")
        append("Connection: close\r\n")
        for ((name, value) in response.headers) append("$name: $value\r\n")
        append("\r\n")
    }
    output.write(head.toByteArray(Charsets.ISO_8859_1))
    output.write(response.body)
    output.flush()
}

private fun reasonPhrase(status: Int): String = when (status) {
    200 -> "OK"
    202 -> "Accepted"
    204 -> "No Content"
    400 -> "Bad Request"
    401 -> "Unauthorized"
    403 -> "Forbidden"
    404 -> "Not Found"
    405 -> "Method Not Allowed"
    409 -> "Conflict"
    413 -> "Payload Too Large"
    415 -> "Unsupported Media Type"
    429 -> "Too Many Requests"
    431 -> "Request Header Fields Too Large"
    501 -> "Not Implemented"
    502 -> "Bad Gateway"
    else -> "Status"
}
