package com.kimbox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

class SafeDeleteTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun deletesDanglingNpmSymlinkAndEmptyParents() {
        val root = temp.newFolder("usr").toPath()
        val bin = Files.createDirectories(
            root.resolve("tmp/kimbox-engine-2.8.1/node_modules/.bin")
        )
        val link = bin.resolve("kimi")
        Files.createSymbolicLink(link, Paths.get("../@moonshot-ai/kimi-code/dist/main.mjs"))
        assertFalse(Files.exists(link))
        assertTrue(Files.exists(link, LinkOption.NOFOLLOW_LINKS))

        assertTrue(deleteRecursivelyNoFollow(root.toFile()))
        assertFalse(Files.exists(root, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun doesNotDeleteSymlinkTargetOutsideRuntime() {
        val root = temp.newFolder("runtime").toPath()
        val home = temp.newFolder("home").toPath()
        val credentials = home.resolve("credentials")
        Files.write(credentials, byteArrayOf(1, 2, 3))
        Files.createSymbolicLink(root.resolve("home-link"), home)

        assertTrue(deleteRecursivelyNoFollow(root.toFile()))
        assertTrue(Files.exists(credentials))
        assertFalse(Files.exists(root, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun retiresDanglingSymlinkTreeThroughCache() {
        val root = temp.newFolder("old-usr").toPath()
        val cache = temp.newFolder("cache")
        val bin = Files.createDirectories(root.resolve("node_modules/.bin"))
        Files.createSymbolicLink(
            bin.resolve("kimi"),
            Paths.get("../@moonshot-ai/kimi-code/dist/main.mjs")
        )

        assertTrue(retireRecursivelyNoFollow(root.toFile(), cache))
        assertFalse(Files.exists(root, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun deletesRegularTreeAndAcceptsMissingRoot() {
        val root = temp.newFolder("tree").toPath()
        val nested = Files.createDirectories(root.resolve("a/b"))
        Files.write(nested.resolve("file"), byteArrayOf(4, 5, 6))

        assertTrue(deleteRecursivelyNoFollow(root.toFile()))
        assertFalse(Files.exists(root, LinkOption.NOFOLLOW_LINKS))
        assertTrue(deleteRecursivelyNoFollow(root.toFile()))
    }
}
