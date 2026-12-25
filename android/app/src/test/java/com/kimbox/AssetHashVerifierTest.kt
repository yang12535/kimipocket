package com.kimbox

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest

class AssetHashVerifierTest {
    private val rtHash = "b".repeat(64)
    private val khHash = "d".repeat(64)
    private val manifest = "# trusted manifest\n$rtHash  runtime.pkg\n$khHash  kimihome.pkg\n"

    @Test
    fun parsesByFileNameNotFirstLine() {
        assertEquals(rtHash, AssetHashVerifier.parseExpectedHash(manifest, "runtime.pkg"))
        assertEquals(khHash, AssetHashVerifier.parseExpectedHash(manifest, "kimihome.pkg"))
        assertNull(AssetHashVerifier.parseExpectedHash(manifest, "other.pkg"))
    }

    @Test
    fun handlesBinaryMarkerUppercaseHexCrlfAndWhitespace() {
        val text = "  # comment\r\n${rtHash.uppercase()} *runtime.pkg\r\n  $khHash   *kimihome.pkg\r\n"
        assertEquals(rtHash, AssetHashVerifier.parseExpectedHash(text, "runtime.pkg"))
        assertEquals(khHash, AssetHashVerifier.parseExpectedHash(text, "kimihome.pkg"))
    }

    @Test
    fun rejectsMalformedHashEvenWhenOtherLineIsValid() {
        val bad = "${rtHash.substring(1)}  runtime.pkg\n$khHash  kimihome.pkg\n"
        assertNull(AssetHashVerifier.parseExpectedHash(bad, "runtime.pkg"))
        assertEquals(khHash, AssetHashVerifier.parseExpectedHash(bad, "kimihome.pkg"))
    }

    @Test
    fun rejectsConflictingDuplicateEntries() {
        val conflict = manifest + "a".repeat(64) + "  runtime.pkg\n"
        assertNull(AssetHashVerifier.parseExpectedHash(conflict, "runtime.pkg"))
        val same = manifest + "$rtHash  runtime.pkg\n"
        assertEquals(rtHash, AssetHashVerifier.parseExpectedHash(same, "runtime.pkg"))
    }

    @Test
    fun sha256StreamHandlesMultiChunkInput() {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(expected, AssetHashVerifier.sha256Hex(ByteArrayInputStream(bytes)))
        assertTrue(AssetHashVerifier.verifyStream(ByteArrayInputStream(bytes), expected.uppercase()))
        assertFalse(AssetHashVerifier.verifyStream(ByteArrayInputStream(bytes), khHash))
    }

    @Test
    fun sha256OfEmptyStreamMatchesStandardVector() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            AssetHashVerifier.sha256Hex(ByteArrayInputStream(ByteArray(0)))
        )
    }
}
