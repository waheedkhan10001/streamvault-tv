package com.streamvault.tv.data

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Serves embedded posters from the downloaded .svpack with versioned paths,
 * detected image MIME types (WebP/PNG/JPEG), and immutable cache headers (#38).
 */
object PackPosterResponder {

    fun detectMimeType(bytes: ByteArray): String {
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        ) {
            return "image/png"
        }
        return "image/jpeg"
    }

    /** Accepts both `/api/pack/poster/<ver>/<off>_<len>` and legacy `/api/pack/poster/<off>_<len>`. */
    fun parseOffsetAndLength(urlPath: String): Pair<Long, Int>? {
        val raw = urlPath.removePrefix("/api/pack/poster/").trim('/')
        val segment = if (raw.contains('/')) raw.substringAfterLast('/') else raw
        val parts = segment.split("_")
        if (parts.size != 2) return null
        val off = parts[0].toLongOrNull() ?: return null
        val len = parts[1].toIntOrNull() ?: return null
        if (off < 0L || len <= 0) return null
        return off to len
    }

    fun handle(urlPath: String, packManager: PackManager): WebResourceResponse {
        val parsed = parseOffsetAndLength(urlPath)
        val bytes = if (parsed != null) packManager.readPoster(parsed.first, parsed.second) else null
        if (bytes == null) {
            return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        val mime = detectMimeType(bytes)
        val headers = mapOf(
            "Cache-Control" to "public, max-age=31536000, immutable",
            "ETag" to "\"${parsed!!.first}_${parsed.second}\""
        )
        return WebResourceResponse(mime, null, 200, "OK", headers, ByteArrayInputStream(bytes))
    }
}
