package org.telegram.max

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class MaxAuthRecordCodecTest {
    private val namespace = "123e4567-e89b-12d3-a456-426614174000"

    @Test fun signedOutRoundTrips() {
        assertSameSnapshot(MaxAuthSnapshot.SignedOut, roundTrip(MaxAuthSnapshot.SignedOut))
    }

    @Test fun migratedRoundTripsAndRedactsToken() {
        val token = "secret-migrated-value"
        val snapshot = MaxAuthSnapshot.MigratedToken(token, 42L)
        assertSameSnapshot(snapshot, roundTrip(snapshot))
        assertFalse(snapshot.toString().contains(token))
        assertFalse(roundTrip(snapshot).toString().contains(token))
    }

    @Test fun activeRoundTripsAndRedactsToken() {
        val token = "secret-active-value"
        val snapshot = MaxAuthSnapshot.Active(token, 901L, namespace)
        assertSameSnapshot(snapshot, roundTrip(snapshot))
        assertFalse(snapshot.toString().contains(token))
        assertFalse(roundTrip(snapshot).toString().contains(token))
    }

    @Test fun escapedTokenIncludingUnicodeRoundTrips() {
        val token = "quote\" slash\\ line\n snowman \u2603 emoji \uD83D\uDE80"
        val snapshot = MaxAuthSnapshot.Active(token, 7L, namespace)
        assertSameSnapshot(snapshot, roundTrip(snapshot))
    }

    @Test fun rejectsUnpairedSurrogatesInDecodedKeysAndValuesAndEncodedTokens() {
        reject("{\"version\":1,\"type\":\"signed_out\",\"bad\\ud800\":null}")
        reject("{\"version\":1,\"type\":\"signed_out\",\"bad\\udc00\":null}")
        reject(active(token = "\"\\ud800\""))
        reject(active(token = "\"\\udc00\""))
        assertEncodeFails(MaxAuthSnapshot.Active("lone-\uD800", 1L, namespace))
        assertEncodeFails(MaxAuthSnapshot.MigratedToken("lone-\uDC00"))
        assertSameSnapshot(
            MaxAuthSnapshot.Active("valid-\uD83D\uDE80-pair", 1L, namespace),
            roundTrip(MaxAuthSnapshot.Active("valid-\uD83D\uDE80-pair", 1L, namespace)),
        )
    }

    @Test fun unicodeEscapesRequireFourAsciiHexDigits() {
        reject(active(token = "\"\\u+041\""))
        reject(active(token = "\"\\u-041\""))
        reject(active(token = "\"\\u0é41\""))
    }

    @Test fun rejectsInvalidUtf8WithoutLeakingInput() {
        assertSanitizedFailure(byteArrayOf('{'.code.toByte(), '}'.code.toByte(), 0xC3.toByte(), 0x28))
    }

    @Test fun rejectsDuplicateKeysTrailingJsonAndTrailingContent() {
        reject("{\"version\":1,\"version\":1,\"type\":\"signed_out\"}")
        reject("{\"version\":1,\"type\":\"signed_out\"}{\"type\":\"signed_out\"}")
        reject("{\"version\":1,\"type\":\"signed_out\"} trailing")
    }

    @Test fun rejectsWrongVersionUnknownFieldsAndTypeMismatches() {
        reject("{\"version\":2,\"type\":\"signed_out\"}")
        reject("{\"version\":1,\"type\":\"signed_out\",\"extra\":true}")
        reject("{\"version\":1,\"type\":\"active\",\"token\":\"x\",\"accountId\":1,\"namespace\":\"unknown\",\"extra\":true}")
    }

    @Test fun rejectsStringFractionalAndOverflowIds() {
        reject(active(accountId = "\"7\""))
        reject(active(accountId = "7.0"))
        reject(active(accountId = "9223372036854775808"))
    }

    @Test fun rejectsNonStringAndBlankTokensAndInvalidNamespace() {
        reject(active(token = "7"))
        reject(active(token = "\"  \""))
        reject(active(namespace = "\"\""))
    }

    @Test fun malformedCredentialErrorsNeverContainSecretOrRawInput() {
        val secret = "SUPPLIED-SECRET-DO-NOT-LEAK"
        val raw = active(token = "\"$secret\"", accountId = "1.5")
        val error = failure(raw.toByteArray(StandardCharsets.UTF_8))
        assertFalse(error.message.orEmpty().contains(secret))
        assertFalse(error.message.orEmpty().contains(raw))
        assertNull(error.cause)
    }

    private fun active(
        token: String = "\"safe-token\"",
        accountId: String = "7",
        namespace: String = "\"123e4567-e89b-12d3-a456-426614174000\"",
    ) = "{\"version\":1,\"type\":\"active\",\"token\":$token,\"accountId\":$accountId,\"namespace\":$namespace}"

    private fun roundTrip(value: MaxAuthSnapshot): MaxAuthSnapshot = MaxAuthRecordCodec.decode(MaxAuthRecordCodec.encode(value))

    private fun assertSameSnapshot(expected: MaxAuthSnapshot, actual: MaxAuthSnapshot) {
        when {
            expected === MaxAuthSnapshot.SignedOut -> assertTrue(actual === MaxAuthSnapshot.SignedOut)
            expected is MaxAuthSnapshot.MigratedToken -> {
                actual as MaxAuthSnapshot.MigratedToken
                assertEquals(expected.token, actual.token); assertEquals(expected.accountHint, actual.accountHint)
            }
            expected is MaxAuthSnapshot.Active -> {
                actual as MaxAuthSnapshot.Active
                assertEquals(expected.token, actual.token); assertEquals(expected.accountId, actual.accountId)
                assertEquals(expected.namespace, actual.namespace)
            }
        }
    }

    private fun reject(raw: String) = assertSanitizedFailure(raw.toByteArray(StandardCharsets.UTF_8))

    private fun assertSanitizedFailure(bytes: ByteArray) {
        val error = failure(bytes)
        assertNull("codec must not attach raw parser causes", error.cause)
    }

    private fun failure(bytes: ByteArray): IllegalArgumentException {
        try {
            MaxAuthRecordCodec.decode(bytes)
            throw AssertionError("Malformed auth record was accepted")
        } catch (error: IllegalArgumentException) {
            return error
        }
    }

    private fun assertEncodeFails(snapshot: MaxAuthSnapshot) {
        try {
            MaxAuthRecordCodec.encode(snapshot)
            throw AssertionError("Invalid UTF-16 token was encoded")
        } catch (_: IllegalArgumentException) {
            // Expected; codec errors are intentionally sanitized.
        }
    }
}
