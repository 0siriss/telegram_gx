package org.telegram.max

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID

/** Strict codec for the deliberately tiny, flat auth record schema. */
internal object MaxAuthRecordCodec {
    fun decode(bytes: ByteArray): MaxAuthSnapshot {
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "Invalid auth record" }
        val source = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { throw IllegalArgumentException("Invalid auth record encoding") }
        val fields = Parser(source).parse()
        val version = fields["version"] as? NumberValue ?: invalid()
        require(version.raw == "1") { "Invalid auth version" }
        return when (val type = (fields["type"] as? StringValue)?.value ?: invalid()) {
            "signed_out" -> { fields.requireNames("version", "type"); MaxAuthSnapshot.SignedOut }
            "migrated" -> {
                fields.requireNames("version", "type", "token", "accountHint")
                val token = validToken((fields["token"] as? StringValue)?.value ?: invalid())
                val hint = when (val value = fields["accountHint"]) {
                    NullValue -> null
                    is NumberValue -> value.raw.toLongOrNull() ?: invalid()
                    else -> invalid()
                }
                MaxAuthSnapshot.MigratedToken(token, hint)
            }
            "active" -> {
                fields.requireNames("version", "type", "token", "accountId", "namespace")
                val token = validToken((fields["token"] as? StringValue)?.value ?: invalid())
                val idRaw = (fields["accountId"] as? NumberValue)?.raw ?: invalid()
                require(INTEGER.matches(idRaw)) { "Invalid account id" }
                val accountId = idRaw.toLongOrNull() ?: invalid()
                require(accountId != 0L) { "Invalid account id" }
                val namespace = (fields["namespace"] as? StringValue)?.value ?: invalid()
                require(canonicalUuid(namespace)) { "Invalid namespace" }
                MaxAuthSnapshot.Active(token, accountId, namespace)
            }
            else -> { type.length; invalid() }
        }
    }

    fun encode(snapshot: MaxAuthSnapshot): ByteArray {
        val text = when (snapshot) {
            MaxAuthSnapshot.SignedOut -> "{\"version\":1,\"type\":\"signed_out\"}"
            is MaxAuthSnapshot.MigratedToken -> {
                val token = validToken(snapshot.token)
                "{\"version\":1,\"type\":\"migrated\",\"token\":${quote(token)},\"accountHint\":" +
                    (snapshot.accountHint?.toString() ?: "null") + "}"
            }
            is MaxAuthSnapshot.Active -> {
                require(snapshot.accountId != 0L && canonicalUuid(snapshot.namespace)) { "Invalid active auth" }
                "{\"version\":1,\"type\":\"active\",\"token\":${quote(validToken(snapshot.token))}," +
                    "\"accountId\":${snapshot.accountId},\"namespace\":${quote(snapshot.namespace)}}"
            }
        }
        return text.toByteArray(StandardCharsets.UTF_8).also { require(it.size <= MAX_BYTES) { "Auth record too large" } }
    }

    private fun validToken(value: String): String {
        require(value.isNotBlank() && value.length <= MAX_TOKEN_CHARS) { "Invalid auth token" }
        require(validUtf16(value)) { "Invalid auth token" }
        return value
    }

    private fun validUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                Character.isHighSurrogate(c) -> {
                    if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) return false
                    i += 2
                }
                Character.isLowSurrogate(c) -> return false
                else -> i++
            }
        }
        return true
    }

    private fun canonicalUuid(value: String): Boolean = try { UUID.fromString(value).toString() == value } catch (_: Exception) { false }
    private fun quote(value: String): String = buildString {
        append('"')
        value.forEach { c -> when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000c' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            in '\u0000'..'\u001f' -> append("\\u%04x".format(c.code))
            else -> append(c)
        } }
        append('"')
    }

    private fun Map<String, Value>.requireNames(vararg expected: String) {
        require(keys == expected.toSet()) { "Unexpected auth fields" }
    }

    private sealed interface Value
    private data class StringValue(val value: String) : Value
    private data class NumberValue(val raw: String) : Value
    private object NullValue : Value

    private class Parser(private val input: String) {
        private var at = 0
        fun parse(): Map<String, Value> {
            ws(); expect('{'); ws()
            val result = LinkedHashMap<String, Value>()
            if (take('}')) { finish(); return result }
            while (true) {
                ws(); val key = string(); ws(); expect(':'); ws()
                require(!result.containsKey(key)) { "Duplicate auth field" }
                result[key] = value()
                ws(); if (take('}')) break
                expect(',')
            }
            finish(); return result
        }
        private fun value(): Value = when {
            peek() == '"' -> StringValue(string())
            input.startsWith("null", at) -> { at += 4; NullValue }
            peek() == '-' || peek() in '0'..'9' -> number()
            else -> invalid()
        }
        private fun number(): NumberValue {
            val start = at
            if (take('-')) Unit
            if (take('0')) { require(peek() !in '0'..'9') { "Invalid auth number" } }
            else { require(peek() in '1'..'9') { "Invalid auth number" }; while (peek() in '0'..'9') at++ }
            if (take('.')) { require(peek() in '0'..'9'); while (peek() in '0'..'9') at++ }
            if (take('e') || take('E')) { if (!take('+')) take('-'); require(peek() in '0'..'9'); while (peek() in '0'..'9') at++ }
            return NumberValue(input.substring(start, at))
        }
        private fun string(): String {
            expect('"'); val out = StringBuilder()
            while (true) {
                require(at < input.length) { "Invalid auth string" }
                val c = input[at++]
                when {
                    c == '"' -> {
                        val result = out.toString()
                        require(validUtf16(result)) { "Invalid auth string" }
                        return result
                    }
                    c == '\\' -> {
                        require(at < input.length) { "Invalid auth escape" }
                        when (val e = input[at++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b'); 'f' -> out.append('\u000c'); 'n' -> out.append('\n')
                            'r' -> out.append('\r'); 't' -> out.append('\t')
                            'u' -> {
                                require(at + 4 <= input.length)
                                val digits = input.substring(at, at + 4)
                                require(digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "Invalid auth escape" }
                                val code = digits.toInt(16)
                                out.append(code.toChar()); at += 4
                            }
                            else -> invalid()
                        }
                    }
                    c < ' ' -> invalid()
                    else -> out.append(c)
                }
            }
        }
        private fun finish() { ws(); require(at == input.length) { "Trailing auth data" } }
        private fun ws() { while (at < input.length && input[at] in charArrayOf(' ', '\n', '\r', '\t')) at++ }
        private fun peek(): Char = if (at < input.length) input[at] else '\u0000'
        private fun take(c: Char): Boolean = if (peek() == c) { at++; true } else false
        private fun expect(c: Char) { require(take(c)) { "Malformed auth record" } }
    }

    private fun invalid(): Nothing = throw IllegalArgumentException("Invalid auth record")
    private val INTEGER = Regex("-?(0|[1-9][0-9]*)")
    private const val MAX_BYTES = 196608
    private const val MAX_TOKEN_CHARS = 16384
}
