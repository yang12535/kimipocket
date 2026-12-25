package com.kimbox

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeShaAssetBundlingTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun trustedManifestIsBundledAtAssetsRootWithBothEntries() {
        val text = ctx.assets.open(AssetHashVerifier.MANIFEST_ASSET).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val rt = AssetHashVerifier.parseExpectedHash(text, "runtime.pkg")
        val kh = AssetHashVerifier.parseExpectedHash(text, "kimihome.pkg")
        assertNotNull(rt)
        assertNotNull(kh)
        assertTrue(rt!!.matches(Regex("[0-9a-f]{64}")))
        assertTrue(kh!!.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(rt, kh)

        val repoManifestPath = System.getProperty("kimipocket.repoRuntimeManifest")
        assertNotNull("Gradle 应通过 systemProperty 透传仓库可信清单绝对路径", repoManifestPath)
        val repoBytes = java.io.File(repoManifestPath!!).readBytes()
        val bundledBytes = ctx.assets.open(AssetHashVerifier.MANIFEST_ASSET).use { it.readBytes() }
        assertArrayEquals("APK assets 内的 runtime.sha256 必须与仓库 runtime/runtime.sha256 字节完全一致", repoBytes, bundledBytes)
    }

    @Test
    fun verifyAssetFailsClosedForUnknownOrMissingPackage() {
        try {
            AssetHashVerifier.verifyAsset(ctx, "definitely-not-present.pkg")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("SHA-256"))
        }
    }
}
