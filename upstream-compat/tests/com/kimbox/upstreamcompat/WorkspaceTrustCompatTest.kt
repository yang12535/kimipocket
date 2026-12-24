package com.kimbox.upstreamcompat

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class WorkspaceTrustCompatTest {
    private class FakeGateway(
        val items: MutableList<WorkspaceTrustCore.WorkspaceItem> = mutableListOf(),
        val trust: MutableMap<String, Boolean> = mutableMapOf(),
        val defaultTrustOnCreate: Boolean = false,
        var failList: Boolean = false,
        var trustWriteWorks: Boolean = true,
    ) : WorkspaceTrustCore.Gateway {
        var listCalls = 0
        var createCalls = 0
        var getTrustCalls = 0
        val trustPosts = mutableListOf<String>()
        val createdPayloads = mutableListOf<Triple<String, String, String>>()
        private val idemKeys = mutableMapOf<String, WorkspaceTrustCore.WorkspaceItem>()
        private var nextNum = 1

        override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
            listCalls++
            if (failList) throw IOException("simulated list failure")
            return items.toList()
        }

        override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String): WorkspaceTrustCore.WorkspaceItem {
            idemKeys[idempotencyKey]?.let { return it }
            createCalls++
            createdPayloads.add(Triple(dirPath, name, idempotencyKey))
            val item = WorkspaceTrustCore.WorkspaceItem("wm_00000000-0000-4000-8000-${"%012d".format(nextNum++)}", dirPath)
            items.add(item)
            idemKeys[idempotencyKey] = item
            trust[item.id] = defaultTrustOnCreate
            return item
        }

        override fun getTrust(workspaceId: String): Boolean {
            getTrustCalls++
            return trust[workspaceId] == true
        }

        override fun trustWorkspace(workspaceId: String): Boolean {
            trustPosts.add(workspaceId)
            if (trustWriteWorks) trust[workspaceId] = true
            return trustWriteWorks
        }
    }

    private val root = "/data/user/0/com.kimbox/files/workspace"

    @Test fun freshInstallCreatesAndTrustsDefaultWorkspace() {
        val gw = FakeGateway()
        val res = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        assertTrue(res.trusted)
        assertTrue(res.createdWorkspace)
        assertTrue(res.wroteTrust)
        assertEquals(1, gw.createCalls)
        assertEquals(listOf(Triple(root, WorkspaceTrustCore.WORKSPACE_NAME, WorkspaceTrustCore.idempotencyKey(root))), gw.createdPayloads)
        assertEquals(1, gw.items.size)
        assertTrue(gw.getTrust(res.workspaceId))
    }

    @Test fun existingImplicitWorkspaceWithSameRootIsReusedWithoutDuplicateCreate() {
        val implicitId = "wd_workspace_0123456789ab"
        val gw = FakeGateway(
            items = mutableListOf(WorkspaceTrustCore.WorkspaceItem(implicitId, "$root/")),
            trust = mutableMapOf(implicitId to false),
        )
        val res = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        assertEquals(implicitId, res.workspaceId)
        assertFalse(res.createdWorkspace)
        assertEquals(0, gw.createCalls)
        assertEquals(listOf(implicitId), gw.trustPosts)
        assertTrue(res.trusted)
    }

    @Test fun alreadyTrustedWorkspaceSkipsTrustPost() {
        val existingId = "wm_11111111-1111-4111-8111-111111111111"
        val gw = FakeGateway(
            items = mutableListOf(WorkspaceTrustCore.WorkspaceItem(existingId, root)),
            trust = mutableMapOf(existingId to true),
        )
        val res = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        assertTrue(res.trusted)
        assertFalse(res.wroteTrust)
        assertEquals(0, gw.createCalls)
        assertTrue(gw.trustPosts.isEmpty())
    }

    @Test fun repeatedStartsAreIdempotent() {
        val gw = FakeGateway()
        val first = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        val second = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        assertTrue(first.trusted && second.trusted)
        assertEquals(first.workspaceId, second.workspaceId)
        assertFalse(second.createdWorkspace)
        assertFalse(second.wroteTrust)
        assertEquals(1, gw.createCalls)
        assertEquals(1, gw.trustPosts.size)
        assertEquals(1, gw.items.size)
    }

    @Test fun unrelatedUntrustedDirectoriesAreNeverTrusted() {
        val otherId = "wm_22222222-2222-4222-8222-222222222222"
        val gw = FakeGateway(
            items = mutableListOf(WorkspaceTrustCore.WorkspaceItem(otherId, "/sdcard/Download/unknown-project")),
            trust = mutableMapOf(otherId to false),
        )
        val res = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        assertTrue(res.trusted)
        assertEquals(listOf(res.workspaceId), gw.trustPosts)
        assertFalse("other user directory must remain untrusted", gw.getTrust(otherId))
        assertEquals(root, gw.items.first { it.id == res.workspaceId }.dirPath)
        assertEquals("/sdcard/Download/unknown-project", gw.items.first { it.id == otherId }.dirPath)
    }

    @Test fun listFailureNeverBlindlyCreatesDuplicateWorkspace() {
        val gw = FakeGateway(failList = true)
        try {
            WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertEquals(0, gw.createCalls)
        assertTrue(gw.trustPosts.isEmpty())
    }

    @Test fun failedTrustWriteReportsUntrustedForOuterRetry() {
        val gw = FakeGateway(trustWriteWorks = false)
        val res = WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
        assertFalse(res.trusted)
        assertTrue(res.wroteTrust)
        assertTrue(gw.trustPosts.isNotEmpty())
    }

    @Test fun dirPathNormalizationAndValidation() {
        assertEquals(root, WorkspaceTrustCore.normalizeDirPath("$root/"))
        assertEquals(root, WorkspaceTrustCore.normalizeDirPath(root.replace('/', '\\')))
        val gw = FakeGateway()
        for (bad in listOf("", "   ", "relative/workspace")) {
            try {
                WorkspaceTrustCore.ensureDefaultWorkspace(gw, bad)
                fail("expected IllegalArgumentException for '$bad'")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(0, gw.listCalls)
        assertEquals(0, gw.createCalls)
        assertTrue(gw.trustPosts.isEmpty())
    }

    @Test fun filesystemRootSlashIsRejectedBeforeAnyGatewayCall() {
        val gw = FakeGateway()
        for (bad in listOf("/", "//", "///")) {
            try {
                WorkspaceTrustCore.ensureDefaultWorkspace(gw, bad)
                fail("filesystem root '/' must never be used as a workspace")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(0, gw.listCalls)
        assertEquals(0, gw.createCalls)
        assertEquals(0, gw.getTrustCalls)
        assertTrue(gw.trustPosts.isEmpty())
        assertTrue(gw.items.isEmpty())
    }

    @Test fun mismatchedCreateResponseIsRejectedWithoutTrustingWrongId() {
        val gw = object : WorkspaceTrustCore.Gateway {
            var trustedCalled = false
            override fun listWorkspaces() = emptyList<WorkspaceTrustCore.WorkspaceItem>()
            override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String) =
                WorkspaceTrustCore.WorkspaceItem("wm_99999999-9999-4999-8999-999999999999", "/some/other/root")
            override fun getTrust(workspaceId: String): Boolean {
                trustedCalled = true
                return false
            }
            override fun trustWorkspace(workspaceId: String): Boolean {
                trustedCalled = true
                return true
            }
        }
        try {
            WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
            fail("expected IOException")
        } catch (_: IOException) {
        }
        assertFalse(gw.trustedCalled)
    }

    @Test fun dirPathDerivedIdempotencyKeySurvivesExternalToInternalSwitch() {
        val externalRoot = "/storage/emulated/0/Android/data/com.kimbox/files/workspace"
        val internalRoot = "/data/user/0/com.kimbox/files/workspace"
        val keyExternal = WorkspaceTrustCore.idempotencyKey(WorkspaceTrustCore.normalizeDirPath("$externalRoot/"))
        val keyExternalAgain = WorkspaceTrustCore.idempotencyKey(externalRoot)
        val keyInternal = WorkspaceTrustCore.idempotencyKey(internalRoot)
        assertEquals(keyExternal, keyExternalAgain)
        assertNotEquals(keyExternal, keyInternal)
        assertTrue(keyExternal.length in 1..200)
        assertTrue(keyExternal.matches(Regex("[A-Za-z0-9-]+")))

        // FakeGateway 与上游一致：按 idempotency_key 命中后直接返回旧项、不核对目录路径。
        val gw = FakeGateway()
        val first = WorkspaceTrustCore.ensureDefaultWorkspace(gw, externalRoot)
        val second = WorkspaceTrustCore.ensureDefaultWorkspace(gw, internalRoot)
        assertTrue(first.trusted && second.trusted)
        assertNotEquals(first.workspaceId, second.workspaceId)
        assertEquals(2, gw.items.size)
        assertEquals(2, gw.createCalls)
        assertEquals(setOf(keyExternal, keyInternal), gw.createdPayloads.map { it.third }.toSet())
    }

    @Test fun dotAndUnsafeIdsInListRejectedBeforeAnyTrustCall() {
        assertTrue(WorkspaceTrustCore.isSafeWorkspaceId("wm_11111111-1111-4111-8111-111111111111"))
        assertTrue(WorkspaceTrustCore.isSafeWorkspaceId("wd_workspace_0123456789ab"))
        for (badId in listOf(".", "..", ".hidden", "wm_ok/../../evil", "", "x".repeat(201))) {
            assertFalse("must reject unsafe id", WorkspaceTrustCore.isSafeWorkspaceId(badId))
        }
        for (badId in listOf(".", "..", ".hidden", "wm_ok/../../evil", "", "x".repeat(201))) {
            val gw = FakeGateway(items = mutableListOf(WorkspaceTrustCore.WorkspaceItem(badId, root)))
            try {
                WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
                fail("expected IOException for unsafe id")
            } catch (_: IOException) {
            }
            assertEquals(0, gw.getTrustCalls)
            assertTrue(gw.trustPosts.isEmpty())
        }
    }

    @Test fun dotIdInCreateResponseRejectedWithoutTrustCall() {
        for (badId in listOf(".", "..")) {
            var trustedCalled = false
            val gw = object : WorkspaceTrustCore.Gateway {
                override fun listWorkspaces() = emptyList<WorkspaceTrustCore.WorkspaceItem>()
                override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String) =
                    WorkspaceTrustCore.WorkspaceItem(badId, dirPath)
                override fun getTrust(workspaceId: String): Boolean {
                    trustedCalled = true
                    return false
                }
                override fun trustWorkspace(workspaceId: String): Boolean {
                    trustedCalled = true
                    return true
                }
            }
            try {
                WorkspaceTrustCore.ensureDefaultWorkspace(gw, root)
                fail("expected IOException for dot create id")
            } catch (_: IOException) {
            }
            assertFalse(trustedCalled)
        }
    }

    @Test fun shouldPublishEngineUiTruthTableWithRealProcessLiveness() {
        assertTrue(WorkspaceTrustCore.shouldPublishEngineUi(
            hasToken = true, stopped = false, processIdentityMatches = true, processAlive = true,
        ))
        assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(false, false, true, true))
        assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(true, true, true, true))
        assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(true, false, false, true))
        assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(true, false, true, false))

        // 真实 OS 进程：退出后 isAlive=false 不发布；存活时若进程归属被替换（process !== p）同样不发布。
        val exited = ProcessBuilder("sh", "-c", "exit 7").start()
        assertEquals(7, exited.waitFor())
        assertFalse(exited.isAlive)
        assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(true, false, true, exited.isAlive))

        val sleeping = ProcessBuilder("sleep", "30").start()
        val replacement = ProcessBuilder("sleep", "30").start()
        try {
            assertTrue(sleeping.isAlive && replacement.isAlive)
            val current: Process = sleeping
            assertTrue(WorkspaceTrustCore.shouldPublishEngineUi(true, false, current === sleeping, sleeping.isAlive))
            assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(true, false, current === replacement, sleeping.isAlive))
            assertFalse(WorkspaceTrustCore.shouldPublishEngineUi(true, true, current === sleeping, sleeping.isAlive))
        } finally {
            for (p in listOf(sleeping, replacement)) {
                p.destroy()
                if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
            }
        }
    }
}
