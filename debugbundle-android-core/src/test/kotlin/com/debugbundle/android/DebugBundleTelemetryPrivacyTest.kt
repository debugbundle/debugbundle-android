package com.debugbundle.android

import com.debugbundle.android.internal.DebugBundleRedactor
import java.nio.file.Files
import java.nio.file.Path
import java.lang.management.ManagementFactory
import com.sun.management.ThreadMXBean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DebugBundleTelemetryPrivacyTest {
    @Test
    fun `private server credentials are masked in log text`() {
        val safe = DebugBundleRedactor(emptySet()).sanitize("source dbundle_sec_SYNTHETIC_SECRET")
        assertEquals(JsonPrimitive("source [REDACTED]"), safe)
        val safeRef = DebugBundleRedactor(emptySet()).sanitize("referenceKey=" + "2".repeat(64))
        assertEquals(JsonPrimitive("referenceKey=[REDACTED]"), safeRef)
    }

    private val json = Json { explicitNulls = true }

    @Test
    fun `repeated structured evidence privacy stays within its allocation budget`() {
        val meter = ManagementFactory.getThreadMXBean() as ThreadMXBean
        meter.isThreadAllocatedMemoryEnabled = true
        val redactor = DebugBundleRedactor(setOf("customer_code"))
        val frame = JsonObject(mapOf("function" to JsonPrimitive("application.run"),
            "filename" to JsonPrimitive("Application.kt"), "line" to JsonPrimitive(42)))
        val input = JsonObject(mapOf("frames" to JsonArray(List(32) { frame }),
            "customer_code" to JsonPrimitive("private"), "password" to JsonPrimitive("secret")))
        repeat(10) { redactor.sanitize(input) }
        val thread = Thread.currentThread().id
        val before = meter.getThreadAllocatedBytes(thread)
        repeat(20) {
            val result = redactor.sanitize(input) as JsonObject
            assertEquals(JsonPrimitive("[REDACTED]"), result["customer_code"])
            assertEquals(JsonPrimitive("[REDACTED]"), result["password"])
            assertEquals(input["frames"], result["frames"])
        }
        val allocated = meter.getThreadAllocatedBytes(thread) - before
        assertTrue(allocated < 8 * 1024 * 1024, "Bounded privacy allocated $allocated bytes for twenty 32-frame inputs")
    }

    @Test
    fun `repeated empty containers remain values while actual cycles are bounded`() {
        val redactor = DebugBundleRedactor(emptySet()); val shared = emptyList<Any>()
        val output = redactor.sanitize(mapOf("breadcrumbs" to shared, "probe_data" to mapOf("version" to 1, "items" to shared))) as JsonObject
        assertEquals(JsonArray(emptyList()), output["breadcrumbs"])
        assertEquals(JsonArray(emptyList()), (output["probe_data"] as JsonObject)["items"])
        val cycle = linkedMapOf<String, Any?>(); cycle["self"] = cycle
        assertEquals(JsonPrimitive("[Circular]"), (redactor.sanitize(cycle) as JsonObject)["self"])
    }

    @Test
    fun `native policy matches the portable privacy cases`() {
        val fixture = json.parseToJsonElement(
            Files.readString(Path.of("..", "tests", "fixtures", "privacy-conformance.json")),
        ) as JsonObject
        assertEquals("telemetry-privacy-v1", (fixture["policy"] as JsonPrimitive).content)
        val cases = fixture["cases"] as JsonArray
        assertEquals(30, cases.size)
        cases.forEach { item ->
            val case = item as JsonObject
            val actual = DebugBundleRedactor(emptySet()).sanitize(case["input"])
            assertEquals(case["expected"], actual, (case["id"] as JsonPrimitive).content)
        }
    }

    @Test
    fun `custom keys add to mandatory baseline and oversized strings are withheld`() {
        val redactor = DebugBundleRedactor(setOf("customer_code"))
        val output = redactor.sanitize(
            mapOf("password" to "secret", "customer_code" to "private", "message" to "safe"),
        ) as JsonObject
        assertEquals(JsonPrimitive("[REDACTED]"), output["password"])
        assertEquals(JsonPrimitive("[REDACTED]"), output["customer_code"])
        assertEquals(JsonPrimitive("safe"), output["message"])
        val preservedStack = "at com.example.Checkout.submit(Checkout.kt:42)\n".repeat(250) + "password=secret"
        assertTrue(preservedStack.toByteArray().size in 4097 until 16 * 1024)
        val redactedStack = redactor.sanitize(preservedStack) as JsonPrimitive
        assertEquals("at com.example.Checkout.submit(Checkout.kt:42)\n".repeat(250) + "password=[REDACTED]", redactedStack.content)

        val oversized = redactor.sanitize("x".repeat(16 * 1024) + " password=secret") as JsonPrimitive
        assertEquals("[REDACTED]", oversized.content)
        assertFalse(oversized.content.contains("secret"))
    }

    @Test
    fun `acronym keys connection strings plus decoding bracket urls provider tokens pem and ssn`() {
        val redactor = DebugBundleRedactor(emptySet())
        val output = redactor.sanitize(
            mapOf(
                "DBPassword" to "s1",
                "JWTToken" to "s2",
                "HTTPAuthorization" to "s3",
                "SSLPrivateKey" to "s4",
                "postgres" to "postgres://admin:secret@db.internal:5432/app?sslmode=require",
                "redis" to "redis://:secret@cache.internal:6379/0",
                "mongo" to "mongodb+srv://user:secret@cluster.example.net/app?authSource=admin",
                "mysql" to "mysql://root:secret@mysql.internal:3306/db",
                "amqp" to "amqp://guest:secret@broker.internal:5672/vhost",
                "bracketed" to "see [https://alice:secret@example.test/checkout] now",
                "bracketQuery" to "https://example.test/api?filter[role]=admin&token=secret",
                "bracketPath" to "https://example.test/items/[0]?token=secret",
                "ipv6" to "https://alice:secret@[::1]:8080/api?token=secret",
                "slackWebhook" to ("https://hooks.slack.com/services/" + "T00000000/" + "B00000000/" + "XXXXXXXXXXXXXXXXXXXXXXXX"),
                "discordWebhook" to "https://discord.com/api/v10/webhooks/123456789/supersecrettoken",
                "plusText" to "sum=1+2 token%3Dsecret 100% ok",
                "plusQuery" to "https://example.test/api?auth=Bearer+SYNTHETIC_SECRET&expr=1+2",
                "tokens" to listOf(
                    "dbundle_whsec_" + "SYNTHETIC_WHSEC",
                    "dbundle_asec_" + "SYNTHETIC_ASEC",
                    "AKIA" + "IOSFODNN7EXAMPLE",
                    "ghp_" + "1234567890abcdefghijklmnopqrstuvwxyzABCD",
                    "xoxb-" + "1234567890-abcdefghijkl",
                    "sk_live_" + "1234567890abcdefghij",
                    "123-45-6789",
                ).joinToString(" "),
                "negativeControl" to "000-45-6789 666-45-6789 900-45-6789 123-00-6789 123-45-0000",
                "rsaPem" to "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----",
                "utf8Query" to "https://example.test/api?name=caf%C3%A9&token=secret",
                "malformedEscapeUrl" to "https://example.test/api?bad=%ZZ&token=secret",
            ),
        ) as JsonObject

        assertEquals(JsonPrimitive("[REDACTED]"), output["DBPassword"])
        assertEquals(JsonPrimitive("[REDACTED]"), output["JWTToken"])
        assertEquals(JsonPrimitive("[REDACTED]"), output["HTTPAuthorization"])
        assertEquals(JsonPrimitive("[REDACTED]"), output["SSLPrivateKey"])
        assertEquals(JsonPrimitive("postgres://REDACTED@db.internal:5432/app?sslmode=require"), output["postgres"])
        assertEquals(JsonPrimitive("redis://REDACTED@cache.internal:6379/0"), output["redis"])
        assertEquals(JsonPrimitive("mongodb+srv://REDACTED@cluster.example.net/app?authSource=admin"), output["mongo"])
        assertEquals(JsonPrimitive("mysql://REDACTED@mysql.internal:3306/db"), output["mysql"])
        assertEquals(JsonPrimitive("amqp://REDACTED@broker.internal:5672/vhost"), output["amqp"])
        assertEquals(JsonPrimitive("see [https://REDACTED@example.test/checkout] now"), output["bracketed"])
        assertEquals(JsonPrimitive("https://example.test/api?filter%5Brole%5D=admin&token=%5BREDACTED%5D"), output["bracketQuery"])
        assertEquals(JsonPrimitive("https://example.test/items/%5B0%5D?token=%5BREDACTED%5D"), output["bracketPath"])
        assertEquals(JsonPrimitive("https://REDACTED@[::1]:8080/api?token=%5BREDACTED%5D"), output["ipv6"])
        assertEquals(JsonPrimitive("https://hooks.slack.com/services/%5BREDACTED%5D"), output["slackWebhook"])
        assertEquals(JsonPrimitive("https://discord.com/api/v10/webhooks/123456789/%5BREDACTED%5D"), output["discordWebhook"])
        assertEquals(JsonPrimitive("sum=1+2 token=[REDACTED] 100% ok"), output["plusText"])
        assertEquals(JsonPrimitive("https://example.test/api?auth=%5BREDACTED%5D&expr=1%2B2"), output["plusQuery"])
        assertEquals(JsonPrimitive("[REDACTED] [REDACTED] [REDACTED] [REDACTED] [REDACTED] [REDACTED] [REDACTED]"), output["tokens"])
        assertEquals(JsonPrimitive("000-45-6789 666-45-6789 900-45-6789 123-00-6789 123-45-0000"), output["negativeControl"])
        assertEquals(JsonPrimitive("[REDACTED]"), output["rsaPem"])
        assertEquals(JsonPrimitive("https://example.test/api?name=caf%C3%A9&token=%5BREDACTED%5D"), output["utf8Query"])
        assertEquals(JsonPrimitive("[REDACTED]"), output["malformedEscapeUrl"])
        assertEquals(null, com.debugbundle.android.internal.TelemetryPrivacy.percentDecode("bad%ZZ"))
        assertEquals(null, com.debugbundle.android.internal.TelemetryPrivacy.percentDecode("short%2"))
        assertEquals("café+1", com.debugbundle.android.internal.TelemetryPrivacy.percentDecode("caf%C3%A9+1"))

        // Exact key with `+` in URL query is matched verbatim rather than decoded to a space.
        val exactPlus = DebugBundleRedactor(emptySet(), setOf("a+b"))
            .sanitize("https://example.test/api?a+b=SECRET&safe=ok") as JsonPrimitive
        assertEquals("https://example.test/api?a%2Bb=%5BREDACTED%5D&safe=ok", exactPlus.content)
    }

    @Test
    fun `exact key redaction matches shared corpus, enforces combined bounds, and preserves compound names`() {
        val fixture = json.parseToJsonElement(
            Files.readString(Path.of("..", "tests", "fixtures", "privacy-conformance.json")),
        ) as JsonObject
        val exactCases = fixture["exact_key_cases"] as JsonArray
        assertTrue(exactCases.isNotEmpty())
        exactCases.forEach { item ->
            val case = item as JsonObject
            val additional = (case["additional_keys"] as? JsonArray)?.map { (it as JsonPrimitive).content }?.toSet() ?: emptySet()
            val exact = (case["exact_keys"] as? JsonArray)?.map { (it as JsonPrimitive).content }?.toSet() ?: emptySet()
            val actual = DebugBundleRedactor(additional, exact).sanitize(case["input"])
            assertEquals(case["expected"], actual, (case["id"] as JsonPrimitive).content)
        }

        // Literal regex metacharacters and ASCII-only case folding.
        val literal = DebugBundleRedactor(emptySet(), setOf("a+b", "k")).sanitize(
            mapOf("a+b" to "secret", "aaab" to "keep", "k" to "secret", "K" to "secret", "\u212A" to "keep"),
        ) as JsonObject
        assertEquals(JsonPrimitive("[REDACTED]"), literal["a+b"])
        assertEquals(JsonPrimitive("keep"), literal["aaab"])
        assertEquals(JsonPrimitive("[REDACTED]"), literal["k"])
        assertEquals(JsonPrimitive("[REDACTED]"), literal["K"])
        assertEquals(JsonPrimitive("keep"), literal["\u212A"])

        // Combined 128-key and 64-char bounds fail closed.
        val overLimit = DebugBundleRedactor(
            (0 until 65).map { "broad_$it" }.toSet(),
            (0 until 64).map { "exact_$it" }.toSet(),
        )
        assertTrue(runCatching { overLimit.sanitize(mapOf("safe" to "ok")) }.isFailure)
        assertTrue(runCatching { DebugBundleRedactor(emptySet(), setOf("   ")).sanitize("safe") }.isFailure)
        assertTrue(runCatching { DebugBundleRedactor(emptySet(), setOf("x".repeat(65))).sanitize("safe") }.isFailure)
    }
}
