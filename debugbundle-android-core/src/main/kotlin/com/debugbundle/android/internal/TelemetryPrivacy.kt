package com.debugbundle.android.internal

import java.io.ByteArrayOutputStream
import java.net.URI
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
    private val broadLowerKeys = if (validConfig) (BASE_FIELDS + additionalFields).map { asciiLowercase(it.trim()) }.toSet() else emptySet()
    private val keys = if (validConfig) (BASE_FIELDS + additionalFields).map(::canonical).toSet() else emptySet()
    private val exactAssignment: Regex? by lazy {
        if (!validConfig || exact.isEmpty()) {
            null
        } else {
            val fields = exact.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
            // Non-identifier boundaries keep `tag=secret` redacted while preserving `tag_name=script` and `x-tag-name=script`.
            Regex("(?<![A-Za-z0-9_.-])($fields)(?![A-Za-z0-9_.-])([\"']?\\s*[:=]\\s*)(\"(?:\\\\.|[^\"])*\"|'(?:\\\\.|[^'])*'|[^\\s&,;]+)", RegexOption.IGNORE_CASE)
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
        val trimmed = key.trim()
        if (asciiLowercase(trimmed) in broadLowerKeys) return true
        val parts = trimmed
            .replace(ACRONYM_BOUNDARY, "$1_$2")
            .replace(CAMEL_BOUNDARY, "$1_$2")
            .let(::asciiLowercase)
            .split(KEY_SEPARATOR)
            .filter { it.isNotEmpty() }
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
        // Targeted decoding of percent-encoded sensitive assignments preserves literal `+` and benign `%` elsewhere.
        var output = PERCENT_ENCODED_ASSIGNMENT.replace(text) { match ->
            val lhs = match.groupValues[1]
            if (!sensitiveKey(lhs) && !exactSensitiveKey(lhs)) return@replace match.value
            val sep = if (match.groupValues[2].equals("a", ignoreCase = true)) ":" else "="
            "$lhs$sep$REDACTED"
        }
        // Scrub URLs and database/broker connection strings before generic assignments so
        // `scheme://token:secret@host` retains host/port context and encodes `[REDACTED]`.
        if (scanUrls) {
            output = URL.replace(output) { match ->
                val raw = trimTrailingUrlDelimiters(match.value)
                scrubUrl(raw) + match.value.substring(raw.length)
            }
        }
        output = PEM.replace(output, REDACTED)
        output = HEADER.replace(output) { "${it.groupValues[1]}: $REDACTED" }
        output = BEARER.replace(output) { "${it.groupValues[1]} $REDACTED" }
        output = TOKEN.replace(output, REDACTED)
        for (pattern in HIGH_CONFIDENCE_TOKENS) {
            output = pattern.replace(output, REDACTED)
        }
        output = SSN.replace(output, REDACTED)
        output = GENERIC_ASSIGNMENT.replace(output) { match ->
            val rawVal = match.groupValues[3]
            if (isAlreadyRedactedValue(rawVal)) return@replace match.value
            val lhs = match.groupValues[1]
            if (sensitiveKey(lhs) || exactSensitiveKey(lhs)) {
                "${lhs}${match.groupValues[2]}$REDACTED"
            } else {
                match.value
            }
        }
        exactAssignment?.let { pattern ->
            output = pattern.replace(output) { match ->
                if (isAlreadyRedactedValue(match.groupValues[3])) match.value
                else "${match.groupValues[1]}${match.groupValues[2]}$REDACTED"
            }
        }
        return CARD.replace(output) { if (validCard(it.value)) REDACTED else it.value }
    }

    private fun scrubUrl(raw: String): String = try {
        val uri = URI(encodeBracketsOutsideAuthority(raw))
        val host = uri.host
        if (host.isNullOrEmpty()) {
            REDACTED
        } else {
            val lowerScheme = asciiLowercase(uri.scheme)
            val lowerHost = asciiLowercase(host)
            var path = uri.rawPath.orEmpty()
            if (path.isEmpty() && lowerScheme in SPECIAL_SLASH_SCHEMES) {
                path = "/"
            }
            if (lowerHost == "hooks.slack.com" && SLACK_WEBHOOK_PATH.containsMatchIn(path)) {
                path = "/services/%5BREDACTED%5D"
            } else if (
                (lowerHost == "discord.com" || lowerHost == "discordapp.com" || lowerHost.endsWith(".discord.com")) &&
                DISCORD_WEBHOOK_PATH.containsMatchIn(path)
            ) {
                path = DISCORD_WEBHOOK_PATH.replace(path) { "${it.groupValues[1]}%5BREDACTED%5D" }
            }
            val prefix = buildString {
                append(uri.scheme).append("://")
                if (uri.rawUserInfo != null) append("REDACTED@")
                append(host)
                if (uri.port != -1) append(':').append(uri.port)
                append(path)
            }
            val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.split('&')?.mapNotNull { pair ->
                val parts = pair.split('=', limit = 2)
                val key = percentDecode(parts[0]) ?: return@mapNotNull null
                if (key.length > 128 || scrubText(key, false) != key) return@mapNotNull null
                val rawValue = if (parts.size == 2) parts[1] else ""
                val decodedValue = percentDecode(rawValue)
                val sensitive = sensitiveKey(key) ||
                    exactSensitiveKey(key) ||
                    decodedValue == null ||
                    scrubText(decodedValue, false) != decodedValue ||
                    ('+' in decodedValue && scrubText(decodedValue.replace('+', ' '), false) != decodedValue.replace('+', ' '))
                val encodedKey = percentEncodeQueryComponent(key)
                if (parts.size == 1 && !sensitive) {
                    encodedKey
                } else {
                    "$encodedKey=${percentEncodeQueryComponent(if (sensitive) REDACTED else decodedValue!!)}"
                }
            }?.takeIf { it.isNotEmpty() }?.joinToString("&")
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

    private fun canonical(value: String): String = asciiLowercase(value).replace(NON_CANONICAL, "")

    internal companion object {
        const val REDACTED = "[REDACTED]"
        const val MAX_BYTES = 256 * 1024
        const val MAX_CUSTOM_KEYS = 128
        const val MAX_CUSTOM_KEY_LENGTH = 64

        private val SPECIAL_SLASH_SCHEMES = setOf("http", "https", "ws", "wss", "ftp")
        private const val HEX_DIGITS = "0123456789ABCDEF"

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

        private fun isAlreadyRedactedValue(rawVal: String): Boolean =
            rawVal == REDACTED || rawVal == "\"$REDACTED\"" || rawVal == "'$REDACTED'" || rawVal == "%5BREDACTED%5D"

        private fun trimTrailingUrlDelimiters(candidate: String): String {
            var end = candidate.length
            while (end > 0) {
                val ch = candidate[end - 1]
                if (ch == ')' || ch == '.' || ch == ',' || ch == ';') {
                    end--
                } else if (ch == ']') {
                    var open = 0
                    var close = 0
                    for (i in 0 until end) {
                        when (candidate[i]) {
                            '[' -> open++
                            ']' -> close++
                        }
                    }
                    if (close > open) end-- else break
                } else {
                    break
                }
            }
            return candidate.substring(0, end)
        }

        private fun encodeBracketsOutsideAuthority(raw: String): String {
            val schemeEnd = raw.indexOf("://")
            if (schemeEnd < 0) return raw
            val authStart = schemeEnd + 3
            val authEnd = raw.indexOfAny(charArrayOf('/', '?', '#'), authStart).let { if (it < 0) raw.length else it }
            if (authEnd >= raw.length) return raw
            val tail = raw.substring(authEnd)
            if ('[' !in tail && ']' !in tail) return raw
            return raw.substring(0, authEnd) + tail.replace("[", "%5B").replace("]", "%5D")
        }

        internal fun percentDecode(input: String): String? {
            if ('%' !in input) return input
            val out = ByteArrayOutputStream(input.length)
            var index = 0
            while (index < input.length) {
                val ch = input[index]
                if (ch == '%') {
                    if (index + 2 >= input.length) return null
                    val hi = hexDigit(input[index + 1])
                    val lo = hexDigit(input[index + 2])
                    if (hi < 0 || lo < 0) return null
                    out.write((hi shl 4) or lo)
                    index += 3
                } else if (ch.code < 0x80) {
                    out.write(ch.code)
                    index++
                } else {
                    val end = if (Character.isHighSurrogate(ch) && index + 1 < input.length) index + 2 else index + 1
                    val bytes = input.substring(index, end).toByteArray(StandardCharsets.UTF_8)
                    out.write(bytes)
                    index = end
                }
            }
            return out.toString(StandardCharsets.UTF_8.name())
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> -1
        }

        private fun percentEncodeQueryComponent(input: String): String {
            val bytes = input.toByteArray(StandardCharsets.UTF_8)
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val value = b.toInt() and 0xFF
                val isUnreserved = (value in 'a'.code..'z'.code) ||
                    (value in 'A'.code..'Z'.code) ||
                    (value in '0'.code..'9'.code) ||
                    value == '-'.code || value == '_'.code || value == '.'.code || value == '~'.code
                if (isUnreserved) {
                    sb.append(value.toChar())
                } else {
                    sb.append('%').append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
                }
            }
            return sb.toString()
        }

        val ACRONYM_BOUNDARY = Regex("([A-Z]+)([A-Z][a-z])")
        val CAMEL_BOUNDARY = Regex("([a-z0-9])([A-Z])")
        val KEY_SEPARATOR = Regex("[^a-z0-9]+")
        val NON_CANONICAL = Regex("[^a-z0-9]")
        val BASE_FIELDS = listOf(
            "password", "secret", "token", "api_key", "apikey", "access_token", "refresh_token",
            "private_key", "reference_key", "authorization", "bearer", "cookie", "session_id",
            "passwd", "passphrase", "pwd", "credential", "credentials", "basic_auth", "jwt",
            "csrf", "xsrf", "signing_key", "encryption_key", "master_key", "ssh_key", "pem",
            "keystore", "keychain", "recovery_code", "backup_code", "ssn", "credit_card",
            "card_number", "cvv", "cvc", "pin", "expiry", "phone", "telephone", "otp",
            "verification_code", "iban", "routing_number", "account_number", "bank_account",
            "passport", "drivers_license", "connection_string", "database_url", "dsn",
            "redis_url", "mongo_uri",
            "client_secret", "x_api_key", "set_cookie", "proxy_authorization",
            "accessToken", "refreshToken", "privateKey", "referenceKey", "clientSecret",
        )
        val HEADER = Regex("\\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie)\\s*:\\s*[^\\r\\n]*", RegexOption.IGNORE_CASE)
        val BEARER = Regex("\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/-]{4,}={0,2}(?![A-Za-z0-9._~+/=-])", RegexOption.IGNORE_CASE)
        val TOKEN = Regex("\\bdbundle_(?:proj|mem|sec|probe|agent|invite|org_invite|org_transfer|whsec|asec)_[A-Za-z0-9_-]+\\b")
        val HIGH_CONFIDENCE_TOKENS = listOf(
            Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b"),
            Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
            Regex("\\b(?:(?:sk|rk)_(?:live|test)_[0-9A-Za-z]{16,}|whsec_[0-9A-Za-z]{16,})\\b"),
            Regex("\\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,})\\b"),
            Regex("\\bsk-(?:proj-|ant-)[A-Za-z0-9_-]{20,}\\b"),
            Regex("\\bAIza[0-9A-Za-z_-]{35}\\b"),
            Regex("\\bxox[bpears]-[0-9A-Za-z-]{10,}\\b"),
            Regex("\\bSG\\.[A-Za-z0-9_-]{22}\\.[A-Za-z0-9_-]{43}\\b"),
            Regex("\\bsbp_[a-f0-9]{40}\\b"),
            Regex("\\bre_[A-Za-z0-9_]{20,}\\b"),
            Regex("\\b(?:npm_[A-Za-z0-9]{36}|pypi-[A-Za-z0-9_-]{20,})\\b"),
        )
        val SSN = Regex("(?<![A-Za-z0-9_-])(?!000|666|9\\d{2})\\d{3}-(?!00)\\d{2}-(?!0000)\\d{4}(?![A-Za-z0-9_-])")
        val PEM = Regex("-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED |PGP )?PRIVATE KEY(?: BLOCK)?-----[\\s\\S]*?-----END (?:RSA |EC |DSA |OPENSSH |ENCRYPTED |PGP )?PRIVATE KEY(?: BLOCK)?-----", RegexOption.IGNORE_CASE)
        val PEM_START = Regex("-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED |PGP )?PRIVATE KEY(?: BLOCK)?-----", RegexOption.IGNORE_CASE)
        val URL = Regex("\\b(?:https?|postgres(?:ql)?|mysql|mariadb|mongodb(?:\\+srv)?|rediss?|amqps?|s?ftp|wss?)://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
        val SLACK_WEBHOOK_PATH = Regex("^/services/[^/]+", RegexOption.IGNORE_CASE)
        val DISCORD_WEBHOOK_PATH = Regex("^(/api(?:/v\\d+)?/webhooks/\\d+/)[^/]+", RegexOption.IGNORE_CASE)
        val CARD = Regex("(?<![A-Za-z0-9_-])(?:[0-9][ -]?){12,18}[0-9](?![A-Za-z0-9_-])")
        val PERCENT_ENCODED_ASSIGNMENT = Regex("(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]{1,128})%3([adAD])((?:%[0-9A-Fa-f]{2}|[^\\s&,;])+)")
        val GENERIC_ASSIGNMENT = Regex("(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]{1,128})([\"']?\\s*[:=]\\s*)(\"(?:\\\\.|[^\"])*\"|'(?:\\\\.|[^'])*'|[^\\s&,;]+)")
        val MALFORMED_LABEL = Regex("(?:password|token|secret|authorization|cookie|api_key|apikey)[\"']?\\s*[:=]", RegexOption.IGNORE_CASE)
    }
}
