package com.debugbundle.android.internal

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Bounded mandatory policy for application-owned JSON. Protocol envelope fields remain typed. */
internal class TelemetryPrivacy(
    additionalFields: Set<String>,
    exactFields: Set<String> = emptySet(),
) {
    private val additional = additionalFields.toList()
    private val exactRaw = exactFields.toList()
    private val validConfig: Boolean =
        additional.size + exactRaw.size <= MAX_CUSTOM_KEYS &&
            additional.all { it.isNotBlank() && it.length <= MAX_CUSTOM_KEY_LENGTH } &&
            exactRaw.all { it.isNotBlank() && it.length <= MAX_CUSTOM_KEY_LENGTH }
    private val exact = if (validConfig) exactRaw.map { it.trim() } else emptyList()
    private val exactKeySet = if (validConfig) exact.map(::asciiLowercase).toSet() else emptySet()
    private val keys = if (validConfig) (BASE_FIELDS + additionalFields).map(::canonical).toSet() else emptySet()
    private val assignment by lazy {
        val fields = (BASE_FIELDS + additional).joinToString("|") { Regex.escape(it) }
        Regex("\\b($fields)\\b([\"']?\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s&,;]+)", RegexOption.IGNORE_CASE)
    }
    private val exactAssignment: Regex? by lazy {
        if (!validConfig || exact.isEmpty()) {
            null
        } else {
            val fields = exact.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
            // Non-identifier boundaries keep `tag=secret` redacted while preserving `tag_name=script` and `x-tag-name=script`.
            Regex("(?<![A-Za-z0-9_-])($fields)(?![A-Za-z0-9_-])([\"']?\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s&,;]+)", RegexOption.IGNORE_CASE)
        }
    }
    private val json = Json { explicitNulls = true }

    fun requireValidConfig() {
        require(validConfig) { "unsafe_input" }
    }

    fun protect(value: JsonElement): JsonElement {
        requireValidConfig()
        val work = Work()
        val output = visit(value, work, 0, true)
        require(output.toString().toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) { "budget_exceeded" }
        return output
    }

    private class Work(var nodes: Int = 0, var bytes: Int = 0) {
        // Repeated frame/node keys share one decision only within this protection
        // call. The bounded cache never retains caller strings across events/clients.
        val keyPolicy = HashMap<String, Int>()
    }

    private fun keyPolicy(key: String, work: Work): Int {
        work.keyPolicy[key]?.let { return it }
        val policy = when {
            scrubText(key) != key -> 0
            sensitiveKey(key) || exactSensitiveKey(key) -> 1
            else -> 2
        }
        if (work.keyPolicy.size < 256) work.keyPolicy[key] = policy
        return policy
    }

    private fun count(work: Work, text: String) {
        work.bytes += text.toByteArray(StandardCharsets.UTF_8).size
        require(work.bytes <= MAX_BYTES) { "budget_exceeded" }
    }

    private fun visit(value: JsonElement, work: Work, depth: Int, structured: Boolean): JsonElement {
        work.nodes += 1
        require(work.nodes <= 4096) { "budget_exceeded" }
        if (depth > 16) return JsonPrimitive(REDACTED)
        return when (value) {
            is JsonObject -> {
                if (value.size > 256) return JsonPrimitive(REDACTED)
                val output = LinkedHashMap<String, JsonElement>()
                value.forEach { (key, nested) ->
                    if (key.length > 128) return@forEach
                    count(work, key)
                    when (keyPolicy(key, work)) {
                        1 -> output[key] = JsonPrimitive(REDACTED)
                        2 -> output[key] = visit(nested, work, depth + 1, structured)
                    }
                }
                JsonObject(output)
            }
            is JsonArray -> {
                if (value.size > 256) return JsonPrimitive(REDACTED)
                JsonArray(value.map { visit(it, work, depth + 1, structured) })
            }
            is JsonPrimitive -> {
                if (!value.isString) return value
                val text = value.content
                if (text.length > 16 * 1024 || text.toByteArray(StandardCharsets.UTF_8).size > 16 * 1024) return JsonPrimitive(REDACTED)
                count(work, text)
                if (structured && (text.startsWith("{") || text.startsWith("["))) {
                    val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()
                    if (parsed is JsonObject || parsed is JsonArray) {
                        return JsonPrimitive(visit(parsed, work, 0, false).toString())
                    }
                }
                val cleaned = scrubText(text)
                JsonPrimitive(if (cleaned == text && (text.startsWith("{") || text.startsWith("[")) && MALFORMED_LABEL.containsMatchIn(text)) REDACTED else cleaned)
            }
            JsonNull -> JsonNull
        }
    }

    private fun sensitiveKey(key: String): Boolean {
        val parts = key.replace(CAMEL_BOUNDARY, "$1_$2")
            .lowercase().split(KEY_SEPARATOR)
        for (start in parts.indices) {
            val joined = StringBuilder()
            for (end in start until parts.size) {
                joined.append(parts[end])
                if (joined.toString() in keys) return true
            }
        }
        return false
    }

    private fun exactSensitiveKey(key: String): Boolean =
        exactKeySet.isNotEmpty() && asciiLowercase(key.trim()) in exactKeySet

    private fun scrubText(text: String, scanUrls: Boolean = true): String {
        if (PEM_START.containsMatchIn(text) && !PEM.containsMatchIn(text)) return REDACTED
        var output = if (ENCODED_LABEL.containsMatchIn(text)) {
            runCatching { URLDecoder.decode(text, StandardCharsets.UTF_8.name()) }.getOrElse { return REDACTED }
        } else text
        output = PEM.replace(output, REDACTED)
        output = HEADER.replace(output) { "${it.groupValues[1]}: $REDACTED" }
        output = BEARER.replace(output) { "${it.groupValues[1]} $REDACTED" }
        output = TOKEN.replace(output, REDACTED)
        output = assignment.replace(output) { "${it.groupValues[1]}${it.groupValues[2]}$REDACTED" }
        exactAssignment?.let { pattern ->
            output = pattern.replace(output) { "${it.groupValues[1]}${it.groupValues[2]}$REDACTED" }
        }
        output = CARD.replace(output) { if (validCard(it.value)) REDACTED else it.value }
        if (!scanUrls) return output
        return URL.replace(output) { match ->
            val raw = match.value.trimEnd(')', '.', ',', ';')
            scrubUrl(raw) + match.value.substring(raw.length)
        }
    }

    private fun scrubUrl(raw: String): String = try {
        val uri = URI(raw)
        if (uri.host == null) {
            REDACTED
        } else {
            val prefix = buildString {
                append(uri.scheme).append("://")
                if (uri.rawUserInfo != null) append("REDACTED@")
                append(uri.host)
                if (uri.port != -1) append(':').append(uri.port)
                append(uri.rawPath.ifEmpty { "/" })
            }
            val query = uri.rawQuery?.split('&')?.mapNotNull { pair ->
                val parts = pair.split('=', limit = 2)
                val key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8.name())
                val value = if (parts.size == 2) URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name()) else ""
                if (key.length > 128 || scrubText(key, false) != key) return@mapNotNull null
                "${URLEncoder.encode(key, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(if (sensitiveKey(key) || exactSensitiveKey(key) || scrubText(value, false) != value) REDACTED else value, StandardCharsets.UTF_8.name())}"
            }?.joinToString("&")
            prefix + (if (query == null) "" else "?$query")
        }
    } catch (_: Exception) {
        REDACTED
    }

    private fun validCard(value: String): Boolean {
        val digits = value.filter(Char::isDigit)
        if (digits.length !in 13..19 || digits.toSet().size == 1) return false
        var sum = 0
        digits.reversed().forEachIndexed { index, character ->
            var digit = character.digitToInt()
            if (index % 2 == 1) {
                digit *= 2
                if (digit > 9) digit -= 9
            }
            sum += digit
        }
        return sum % 10 == 0
    }

    private fun canonical(value: String): String = value.lowercase().replace(NON_CANONICAL, "")

    internal companion object {
        const val REDACTED = "[REDACTED]"
        const val MAX_BYTES = 256 * 1024
        const val MAX_CUSTOM_KEYS = 128
        const val MAX_CUSTOM_KEY_LENGTH = 64

        fun asciiLowercase(value: String): String {
            var builder: StringBuilder? = null
            for (index in value.indices) {
                val ch = value[index]
                if (ch in 'A'..'Z') {
                    if (builder == null) {
                        builder = StringBuilder(value.length).append(value, 0, index)
                    }
                    builder.append((ch.code + 32).toChar())
                } else {
                    builder?.append(ch)
                }
            }
            return builder?.toString() ?: value
        }
        val CAMEL_BOUNDARY = Regex("([a-z0-9])([A-Z])")
        val KEY_SEPARATOR = Regex("[^a-z0-9]+")
        val NON_CANONICAL = Regex("[^a-z0-9]")
        val BASE_FIELDS = listOf("password", "secret", "token", "api_key", "apikey", "access_token", "refresh_token", "private_key", "reference_key", "accessToken", "refreshToken", "privateKey", "referenceKey", "clientSecret", "passwd", "card_number", "credit_card", "cvv", "cvc", "pin", "expiry", "phone", "bearer", "session_id", "otp", "verification_code", "authorization", "cookie", "ssn", "client_secret", "x_api_key", "set_cookie", "proxy_authorization")
        val HEADER = Regex("\\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie)\\s*:\\s*[^\\r\\n]*", RegexOption.IGNORE_CASE)
        val BEARER = Regex("\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/-]{6,}", RegexOption.IGNORE_CASE)
        val TOKEN = Regex("\\bdbundle_(?:proj|mem|sec|probe|agent|invite|org_invite|org_transfer)_[A-Za-z0-9_-]+\\b")
        val PEM = Regex("-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----[\\s\\S]*?-----END (?:RSA |EC |OPENSSH )?PRIVATE KEY-----", RegexOption.IGNORE_CASE)
        val PEM_START = Regex("-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----", RegexOption.IGNORE_CASE)
        val URL = Regex("\\bhttps?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
        val CARD = Regex("(?<![A-Za-z0-9_-])(?:[0-9][ -]?){12,18}[0-9](?![A-Za-z0-9_-])")
        val ENCODED_LABEL = Regex("(?:password|token|secret|authorization|cookie)%3[ad]", RegexOption.IGNORE_CASE)
        val MALFORMED_LABEL = Regex("(?:password|token|secret|authorization|cookie)[\"']?\\s*[:=]", RegexOption.IGNORE_CASE)
    }
}
