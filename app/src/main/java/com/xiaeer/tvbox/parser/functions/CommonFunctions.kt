package com.xiaeer.tvbox.parser.functions

import com.xiaeer.tvbox.parser.JsSandbox
import com.xiaeer.tvbox.parser.ServerTimeSync
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.regex.Pattern
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/**
 * 通用内置函数
 *
 * 包含所有网站通用的加密、编码、字符串处理函数。
 */
object CommonFunctions : FunctionProvider {
    private val patterns = object : LinkedHashMap<String, Pattern>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pattern>?): Boolean = size > 32
    }
    private val base64Decoder = Base64.Mime.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

    override fun getFunctions(): Map<String, (List<String>) -> String> = mapOf(
        "concat" to (::concat),
        "regex" to (::regexExtract),
        "replace" to (::replaceStr),
        "decrypt" to (::decrypt),
        "base64Decode" to (::base64Decode),
        "base64Encode" to (::base64Encode),
        "urlEncode" to (::urlEncode),
        "urlDecode" to (::urlDecode),
        "substring" to (::substring),
        "padLeft" to (::padLeft),
        "toLowerCase" to (::toLowerCase),
        "toUpperCase" to (::toUpperCase),
        "trim" to (::trimStr),
        "md5" to (::md5Hash),
        "sha256" to (::sha256Hash),
        "hmacSha256" to (::hmacSha256),
        "timestamp" to (::timestamp),
        "timestampMs" to (::timestampMs)
    )

    /** concat(a, b, ...) — 字符串拼接 */
    private fun concat(args: List<String>): String = args.joinToString("")

    /** regex(input, pattern, group=0) — 正则提取 */
    private fun regexExtract(args: List<String>): String {
        if (args.size < 2) return ""
        val input = args[0]
        val pattern = args[1]
        val group = if (args.size >= 3) args[2].toIntOrNull() ?: 0 else 0

        return try {
            if (pattern.length > 512 || input.length > 8192) return ""
            val compiled = synchronized(patterns) { patterns.getOrPut(pattern) { Pattern.compile(pattern) } }
            val matcher = compiled.matcher(input)
            if (matcher.find()) matcher.group(group) ?: "" else ""
        } catch (_: Exception) {
            ""
        }
    }

    /** replace(input, old, new) — 字符串替换 */
    private fun replaceStr(args: List<String>): String {
        if (args.size < 3) return args.firstOrNull() ?: ""
        val (input, from, to) = args
        if (to.length > from.length) {
            var length = input.length.toLong()
            var offset = 0
            while (offset <= input.length) {
                val match = input.indexOf(from, offset)
                if (match < 0) break
                length += to.length - from.length
                if (length > JsSandbox.MAX_RESULT_CHARS) return ""
                offset = match + maxOf(1, from.length)
            }
        }
        return input.replace(from, to)
    }

    /**
     * decrypt(input, key, algo="AES/CBC/PKCS5Padding", iv?) — AES 解密
     * 自动按 16/24/32 字节对齐密钥长度，支持可选第 4 参数独立指定 IV。
     */
    private fun decrypt(args: List<String>): String {
        if (args.size < 2) return ""
        val input = args[0]
        val key = args[1]
        val algo = args.getOrNull(2)?.takeIf(String::isNotBlank) ?: "AES/CBC/PKCS5Padding"
        val ivArg = args.getOrNull(3)?.takeIf(String::isNotBlank)

        return try {
            val keyBytes = normalizeAesKey(key)
            val cipher = Cipher.getInstance(algo)
            val secretKey = SecretKeySpec(keyBytes, "AES")

            if (algo.contains("CBC", ignoreCase = true)) {
                val ivBytes = padBytes(ivArg ?: key, 16)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(ivBytes))
            } else {
                cipher.init(Cipher.DECRYPT_MODE, secretKey)
            }

            val decoded = base64Decoder.decode(input)
            String(cipher.doFinal(decoded), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    /** base64Decode(input) — Base64 解码 */
    private fun base64Decode(args: List<String>): String {
        if (args.isEmpty()) return ""
        return try {
            String(base64Decoder.decode(args[0]), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    /** base64Encode(input) — Base64 编码（无换行符） */
    private fun base64Encode(args: List<String>): String {
        if (args.isEmpty()) return ""
        return Base64.Default.encode(args[0].toByteArray(Charsets.UTF_8))
    }

    /** urlEncode(input) — URL 编码 */
    private fun urlEncode(args: List<String>): String {
        if (args.isEmpty()) return ""
        return URLEncoder.encode(args[0], "UTF-8")
    }

    /** urlDecode(input) — URL 解码 */
    private fun urlDecode(args: List<String>): String {
        if (args.isEmpty()) return ""
        return URLDecoder.decode(args[0], "UTF-8")
    }

    /** substring(input, start, end?) — 子字符串 */
    private fun substring(args: List<String>): String {
        if (args.isEmpty()) return ""
        val input = args[0]
        val start = args.getOrNull(1)?.toIntOrNull() ?: 0
        val end = args.getOrNull(2)?.toIntOrNull() ?: input.length
        return if (start >= 0 && end <= input.length && start <= end) {
            input.substring(start, end)
        } else {
            input
        }
    }

    /** padLeft(input, len, char) — 左填充 */
    private fun padLeft(args: List<String>): String {
        if (args.isEmpty()) return ""
        val input = args[0]
        val len = args.getOrNull(1)?.toIntOrNull() ?: input.length
        if (len > JsSandbox.MAX_RESULT_CHARS) return ""
        val char = args.getOrNull(2)?.firstOrNull() ?: '0'
        return if (input.length >= len) input else char.toString().repeat(len - input.length) + input
    }

    /** toLowerCase(input) — 转小写 */
    private fun toLowerCase(args: List<String>): String = args.firstOrNull()?.lowercase() ?: ""

    /** toUpperCase(input) — 转大写 */
    private fun toUpperCase(args: List<String>): String = args.firstOrNull()?.uppercase() ?: ""

    /** trim(input) — 去除首尾空白 */
    private fun trimStr(args: List<String>): String = args.firstOrNull()?.trim() ?: ""

    /** md5(input) — MD5 哈希，返回 32 位小写 hex */
    private fun md5Hash(args: List<String>): String {
        if (args.isEmpty()) return ""
        return try {
            val md = MessageDigest.getInstance("MD5")
            val digest = md.digest(args[0].toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    /** sha256(input) — SHA-256 哈希，返回 64 位小写 hex */
    private fun sha256Hash(args: List<String>): String {
        if (args.isEmpty()) return ""
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(args[0].toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    /** hmacSha256(input, secret) — HMAC-SHA256 哈希，返回 64 位小写 hex */
    private fun hmacSha256(args: List<String>): String {
        if (args.size < 2) return ""
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(args[1].toByteArray(Charsets.UTF_8), "HmacSHA256"))
            mac.doFinal(args[0].toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    /** timestamp() — 当前时间戳（秒），自动按当前请求域名校正 */
    private fun timestamp(@Suppress("UNUSED_PARAMETER") args: List<String>): String =
        ServerTimeSync.getCorrectedTimestamp().toString()

    /** timestampMs() — 当前时间戳（毫秒），自动按当前请求域名校正 */
    private fun timestampMs(@Suppress("UNUSED_PARAMETER") args: List<String>): String =
        ServerTimeSync.getCorrectedTimestampMillis().toString()

    private fun normalizeAesKey(key: String): ByteArray {
        val raw = key.toByteArray(Charsets.UTF_8)
        val targetLen = when {
            raw.size <= 16 -> 16
            raw.size <= 24 -> 24
            else -> 32
        }
        return raw.copyOf(targetLen)
    }

    private fun padBytes(value: String, length: Int): ByteArray =
        value.toByteArray(Charsets.UTF_8).copyOf(length)

}
