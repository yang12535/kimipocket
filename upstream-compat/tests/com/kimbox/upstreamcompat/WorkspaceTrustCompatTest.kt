package com.kimbox.upstreamcompat

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WorkspaceTrustCompatTest {
    private open class FakeGateway(
        val items: MutableList<WorkspaceTrustCore.WorkspaceItem> = mutableListOf(),
        val trust: MutableMap<String, Boolean> = mutableMapOf(),
        val defaultTrustOnCreate: Boolean = false,
        var failList: Boolean = false,
        var trustWriteWorks: Boolean = true,
        var untrustWriteWorks: Boolean = true,
        var untrustThrows: Boolean = false,
    ) : WorkspaceTrustCore.Gateway {
        var listCalls = 0
        var createCalls = 0
        var getTrustCalls = 0
        val trustPosts = mutableListOf<String>()
        val untrustPosts = mutableListOf<String>()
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

        override fun untrustWorkspace(workspaceId: String): Boolean {
            untrustPosts.add(workspaceId)
            if (untrustThrows) throw IOException("simulated untrust HTTP 500")
            if (untrustWriteWorks) trust[workspaceId] = false
            return untrustWriteWorks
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

    private class FakeClock {
        var nowNs = 0L
        val nanoClock: () -> Long = { nowNs }
        val sleeper: (Long) -> Unit = { ms -> nowNs += ms * 1_000_000L }
    }

    @Test fun policyFirstAutoTrustSetsObservedRootAndOneShotNoticeState() {
        val gw = FakeGateway()
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val clock = FakeClock()
        val first = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_WROTE, first.outcome)
        assertTrue(first.trusted && first.wroteTrust && first.firstAutoTrust)
        val s1 = store.load()
        assertTrue(s1.everAutoTrusted)
        assertEquals(root, s1.observedRoot)
        assertTrue(s1.pendingFirstTrustNotice)
        assertEquals("trusted_wrote", s1.lastOutcome)

        // 模拟 UI 消费掉一次性提示后再启动：只读信任、不再弹首次提示、不重复 POST trust。
        store.update { it.copy(pendingFirstTrustNotice = false) }
        val second = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_EXISTING, second.outcome)
        assertTrue(second.trusted && !second.wroteTrust && !second.firstAutoTrust)
        assertFalse(store.load().pendingFirstTrustNotice)
        assertEquals(1, gw.trustPosts.size)
    }

    @Test fun externalRevocationAfterAutoTrustPersistsOptOutAndNeverSilentlyReTrusts() {
        val gw = FakeGateway()
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val clock = FakeClock()
        val r1 = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertTrue(r1.trusted)
        assertEquals(1, gw.trustPosts.size)

        // 用户通过上游 POST /untrust（删除信任记录）或删除 workspace-trust 文件撤销信任，服务端 trusted 变回 false。
        val wsId = gw.items.first().id
        gw.trust[wsId] = false
        val r2 = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, r2.outcome)
        assertFalse(r2.trusted)
        assertTrue(store.load().userOptOut)
        assertEquals("opted_out", store.load().lastOutcome)
        assertEquals("external_untrust_detected", r2.detail)
        assertEquals(1, gw.trustPosts.size)

        // 后续多次重启（含崩溃自愈重启）均直接走内存/prefs 开关短路，0 次新增网关请求，绝不重新信任。
        val callsBefore = gw.listCalls
        repeat(3) {
            val r = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
            assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, r.outcome)
            assertFalse(r.trusted)
        }
        assertEquals(callsBefore, gw.listCalls)
        assertEquals(1, gw.trustPosts.size)
        assertFalse(gw.getTrust(wsId))
        // 引擎进程与 UI 发布不依赖信任成功：预算/撤销只返回 false，不阻塞 engineUiReady。
        assertTrue(WorkspaceTrustCore.shouldPublishEngineUi(true, false, true, true))
    }

    @Test fun manualReEnableClearsOptOutAndTrustsImmediatelyWithoutRepeatingFirstNotice() {
        val gw = FakeGateway()
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        // 先真实跑一轮首次自动信任（写入 observedRoot 与 everAutoTrusted），再由外部撤销进入 userOptOut=true。
        WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        gw.trust[gw.items.first().id] = false
        WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertTrue(store.load().userOptOut)
        assertEquals(root, store.load().observedRoot)
        store.update { it.copy(pendingFirstTrustNotice = false) }
        val blocked = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, blocked.outcome)
        assertEquals(1, gw.trustPosts.size)

        // 手动恢复路径：setAutoTrustEnabled(true) 共享同一 reEnableState 变换（重置基线并清撤销）。
        store.update(WorkspaceTrustCore::reEnableState)
        assertFalse(store.load().userOptOut)
        assertNull(store.load().observedRoot)
        val restored = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_WROTE, restored.outcome)
        assertTrue(restored.trusted)
        assertFalse(restored.firstAutoTrust)
        assertFalse(store.load().pendingFirstTrustNotice)
        assertEquals(2, gw.trustPosts.size)
        assertFalse(store.load().userOptOut)
    }

    @Test fun preferenceDisabledSkipsAllGatewayCallsAndDoesNotMarkOptOut() {
        val gw = FakeGateway()
        val store = WorkspaceTrustCore.InMemoryPolicyStore(WorkspaceTrustCore.PolicyState(autoTrustEnabled = false))
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertFalse(report.trusted)
        assertEquals(0, gw.listCalls)
        assertEquals(0, gw.createCalls)
        assertEquals(0, gw.getTrustCalls)
        assertTrue(gw.trustPosts.isEmpty())
        assertFalse(store.load().userOptOut)
        assertEquals("disabled", store.load().lastOutcome)
    }

    @Test fun preferenceDisabledMidRunBeforeTrustPostIsHonored() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val gw = object : FakeGateway() {
            override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                val list = super.listWorkspaces()
                store.update { it.copy(autoTrustEnabled = false) }
                return list
            }
        }
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertTrue(gw.trustPosts.isEmpty())
        assertFalse(store.load().userOptOut)
    }

    @Test fun concurrentUntrustDuringEnsurePreventsTrustPostEvenIfOptOutArrivesAfterGetTrust() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val gw = object : FakeGateway() {
            override fun getTrust(workspaceId: String): Boolean {
                val value = super.getTrust(workspaceId)
                // 模拟并发 untrustDefaultWorkspace：在 getTrust 返回 false 后、POST trust 前落盘 userOptOut=true。
                store.update { it.copy(userOptOut = true, everAutoTrusted = true, observedRoot = root) }
                return value
            }
        }
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, report.outcome)
        assertTrue(gw.trustPosts.isEmpty())
        assertTrue(store.load().userOptOut)
    }

    @Test fun trustPostFailureOrHttpExceptionNeverMarksOptOutAndAllowsLaterRetry() {
        val gw = FakeGateway(trustWriteWorks = false)
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val clock = FakeClock()
        val failed = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertFalse(failed.trusted)
        assertEquals(WorkspaceTrustCore.Outcome.FAILED, failed.outcome)
        assertEquals(3, failed.attempts)
        assertEquals(3, gw.trustPosts.size)
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().everAutoTrusted)
        assertNull(store.load().observedRoot)

        // 下一次启动网络恢复后可正常自动信任，并触发首次提示。
        gw.trustWriteWorks = true
        val recovered = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertTrue(recovered.trusted)
        assertTrue(recovered.firstAutoTrust)
        assertFalse(store.load().userOptOut)
    }

    @Test fun transientTrustPostIoExceptionsRetryBoundedAndSucceedWithoutFalseOptOut() {
        var trustAttempts = 0
        val delegate = FakeGateway()
        val gw = object : WorkspaceTrustCore.Gateway {
            override fun listWorkspaces() = delegate.listWorkspaces()
            override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String) =
                delegate.createWorkspace(dirPath, name, idempotencyKey)
            override fun getTrust(workspaceId: String) = delegate.getTrust(workspaceId)
            override fun trustWorkspace(workspaceId: String): Boolean {
                trustAttempts++
                if (trustAttempts < 3) throw IOException("HTTP 500 transient")
                return delegate.trustWorkspace(workspaceId)
            }
        }
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val clock = FakeClock()
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_WROTE, report.outcome)
        assertEquals(3, report.attempts)
        assertEquals(3, trustAttempts)
        assertFalse(store.load().userOptOut)
    }

    @Test fun alreadyTrustedOnFirstObservationIsAdoptedWithoutNoticeAndLaterRevocationIsCaught() {
        val existingId = "wm_33333333-3333-4333-8333-333333333333"
        val gw = FakeGateway(
            items = mutableListOf(WorkspaceTrustCore.WorkspaceItem(existingId, root)),
            trust = mutableMapOf(existingId to true),
        )
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val r1 = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_EXISTING, r1.outcome)
        assertTrue(r1.trusted && !r1.wroteTrust)
        assertEquals(root, store.load().observedRoot)
        assertFalse(store.load().pendingFirstTrustNotice)
        assertTrue(gw.trustPosts.isEmpty())

        gw.trust[existingId] = false
        val r2 = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, r2.outcome)
        assertTrue(store.load().userOptOut)
        assertTrue(gw.trustPosts.isEmpty())
    }

    @Test fun differentObservedRootDoesNotFalsePositiveRevocationOnStorageFallbackSwitch() {
        val externalRoot = "/storage/emulated/0/Android/data/com.kimbox/files/workspace"
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(everAutoTrusted = true, observedRoot = externalRoot),
        )
        val gw = FakeGateway()
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_WROTE, report.outcome)
        assertTrue(report.trusted)
        assertFalse(store.load().userOptOut)
        assertEquals(root, store.load().observedRoot)
        assertEquals(1, gw.trustPosts.size)
    }

    @Test fun policyRunNeverTouchesUnrelatedDirectories() {
        val otherId = "wm_44444444-4444-4444-8444-444444444444"
        val gw = FakeGateway(
            items = mutableListOf(WorkspaceTrustCore.WorkspaceItem(otherId, "/sdcard/Download/other")),
            trust = mutableMapOf(otherId to false),
        )
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertTrue(report.trusted)
        assertEquals(1, gw.trustPosts.size)
        assertFalse(gw.getTrust(otherId))
        assertEquals(listOf(root, "/sdcard/Download/other"), gw.items.map { it.dirPath }.sortedBy { it != root })
    }

    @Test fun budgetExhaustionAbortsRetriesAndNeverKillsOrBlocksLiveEngineProcess() {
        val engineProcess = ProcessBuilder("sleep", "30").start()
        try {
            var fakeNow = 0L
            var factoryCalls = 0
            val budgetNs = 800_000_000L
            val store = WorkspaceTrustCore.InMemoryPolicyStore()
            val report = WorkspaceTrustCore.ensureWithPolicy(
                gatewayFactory = {
                    factoryCalls++
                    object : WorkspaceTrustCore.Gateway {
                        var listCalls = 0
                        override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                            listCalls++
                            // 与 HttpGateway 一致：单次阻塞 readTimeout 按剩余预算封顶
                            val stepMs = minOf(300L, (budgetNs - fakeNow) / 1_000_000L).coerceAtLeast(0L)
                            fakeNow += stepMs * 1_000_000L
                            throw IOException("simulated slow upstream")
                        }
                        override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String) =
                            throw AssertionError("must not create after list failure")
                        override fun getTrust(workspaceId: String) = throw AssertionError("unexpected")
                        override fun trustWorkspace(workspaceId: String) = throw AssertionError("unexpected trust POST")
                    }
                },
                rawDirPath = root,
                store = store,
                isEngineAlive = { engineProcess.isAlive },
                budgetMs = 800L,
                maxAttempts = 3,
                nanoClock = { fakeNow },
                sleeper = { ms -> fakeNow += ms * 1_000_000L },
            )
            assertFalse(report.trusted)
            assertEquals(WorkspaceTrustCore.Outcome.BUDGET_EXHAUSTED, report.outcome)
            assertTrue("budget overrun: ${report.durationMs}", report.durationMs <= 800L)
            assertEquals(800L, report.durationMs)
            assertEquals(1, factoryCalls)
            assertTrue(report.attempts in 1..2)
            assertFalse(store.load().userOptOut)
            assertTrue("engine process must still be alive", engineProcess.isAlive)
            assertTrue(WorkspaceTrustCore.shouldPublishEngineUi(true, false, true, engineProcess.isAlive))
        } finally {
            engineProcess.destroy()
            if (!engineProcess.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) engineProcess.destroyForcibly()
        }
    }

    @Test fun budgetExhaustedDuringBackoffDoesNotStartNewAttempt() {
        val clock = FakeClock()
        var listCalls = 0
        val gw = object : WorkspaceTrustCore.Gateway {
            override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                listCalls++
                clock.nowNs += 10_000_000L
                throw IOException("fail fast")
            }
            override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String) =
                throw AssertionError("unexpected create")
            override fun getTrust(workspaceId: String) = false
            override fun trustWorkspace(workspaceId: String) = true
        }
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val report = WorkspaceTrustCore.ensureWithPolicy(
            { gw }, root, store, budgetMs = 500L, nanoClock = clock.nanoClock, sleeper = clock.sleeper,
        )
        assertEquals(WorkspaceTrustCore.Outcome.BUDGET_EXHAUSTED, report.outcome)
        assertEquals(2, listCalls)
        assertEquals(2, report.attempts)
        assertEquals(500L, report.durationMs)
    }

    @Test fun engineDeathDuringBackoffStopsWithinOneHundredMsSlice() {
        val clock = FakeClock()
        val alive = AtomicBoolean(true)
        var listCalls = 0
        val gw = object : WorkspaceTrustCore.Gateway {
            override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                listCalls++
                throw IOException("engine http error")
            }
            override fun createWorkspace(dirPath: String, name: String, idempotencyKey: String) =
                throw AssertionError("unexpected create")
            override fun getTrust(workspaceId: String) = false
            override fun trustWorkspace(workspaceId: String) = throw AssertionError("unexpected trust POST")
        }
        val sleeper: (Long) -> Unit = { ms ->
            Thread.sleep(1) // 真实极短睡眠验证可中断退避路径，不靠长 sleep
            clock.nowNs += ms * 1_000_000L
            if (clock.nowNs >= 100_000_000L) alive.set(false)
        }
        val report = WorkspaceTrustCore.ensureWithPolicy(
            { gw }, root, WorkspaceTrustCore.InMemoryPolicyStore(),
            isEngineAlive = { alive.get() }, sleeper = sleeper, nanoClock = clock.nanoClock,
        )
        assertEquals(WorkspaceTrustCore.Outcome.ENGINE_INACTIVE, report.outcome)
        assertEquals(1, listCalls)
        assertTrue(report.durationMs <= 200L)
    }

    @Test fun throwingEnginePredicateAndInvalidInputsNeverInstantiateGateway() {
        var factoryCalls = 0
        val throwing = WorkspaceTrustCore.ensureWithPolicy(
            { factoryCalls++; FakeGateway() },
            root,
            WorkspaceTrustCore.InMemoryPolicyStore(),
            isEngineAlive = { throw IllegalStateException("predicate boom") },
        )
        assertEquals(WorkspaceTrustCore.Outcome.ENGINE_INACTIVE, throwing.outcome)

        for (badPath in listOf("/", "//", "///", "", "   ", "relative/workspace")) {
            val r = WorkspaceTrustCore.ensureWithPolicy(
                { factoryCalls++; FakeGateway() },
                badPath,
                WorkspaceTrustCore.InMemoryPolicyStore(),
            )
            assertFalse(r.trusted)
            assertEquals(0, r.attempts)
        }
        val zeroBudget = WorkspaceTrustCore.ensureWithPolicy(
            { factoryCalls++; FakeGateway() },
            root,
            WorkspaceTrustCore.InMemoryPolicyStore(),
            budgetMs = 0L,
        )
        assertEquals(WorkspaceTrustCore.Outcome.BUDGET_EXHAUSTED, zeroBudget.outcome)
        assertEquals(0, factoryCalls)
    }
    @Test fun switchOffDuringGetTrustInFlightPreventsTrustWriteProbe() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val gw = object : FakeGateway() {
            override fun getTrust(workspaceId: String): Boolean {
                store.update { WorkspaceTrustCore.disableAutoTrustState(it) }
                return trustPosts.isNotEmpty()
            }
        }
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertTrue(gw.trustPosts.isEmpty())
        assertFalse(report.wroteTrust)
        assertFalse(store.load().autoTrustEnabled)
        assertFalse(store.load().userOptOut)
    }

    @Test fun disableDuringGetTrustWhenAlreadyTrustedReportsServerTrustAccuratelyWithoutWrite() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_preexisting_1", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun getTrust(workspaceId: String): Boolean {
                val v = super.getTrust(workspaceId)
                store.update { WorkspaceTrustCore.disableAutoTrustState(it) }
                return v
            }
        }
        val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertTrue(report.trusted)
        assertFalse(report.wroteTrust)
        assertTrue(gw.trustPosts.isEmpty())
    }

    @Test fun preferenceReadFailureBeforeOrAfterGetTrustFailsClosedWithoutTrustPost() {
        for (failOnSecondRead in listOf(false, true)) {
            val store = WorkspaceTrustCore.InMemoryPolicyStore()
            val failReads = AtomicBoolean(false)
            val wrapped = object : WorkspaceTrustCore.PolicyStore {
                override fun load(): WorkspaceTrustCore.PolicyState {
                    if (failReads.get()) throw IOException("simulated prefs load failure")
                    return store.load()
                }
                override fun save(state: WorkspaceTrustCore.PolicyState): Boolean = store.save(state)
                override fun update(transform: (WorkspaceTrustCore.PolicyState) -> WorkspaceTrustCore.PolicyState): WorkspaceTrustCore.PolicyState {
                    if (failReads.get()) throw IOException("simulated prefs load failure")
                    return store.update(transform)
                }
            }
            val gw = object : FakeGateway() {
                override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                    val r = super.listWorkspaces()
                    if (!failOnSecondRead) failReads.set(true)
                    return r
                }
                override fun getTrust(workspaceId: String): Boolean {
                    val r = super.getTrust(workspaceId)
                    if (failOnSecondRead) failReads.set(true)
                    return r
                }
            }
            val report = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, wrapped)
            assertEquals(WorkspaceTrustCore.Outcome.FAILED, report.outcome)
            assertTrue(report.detail.orEmpty().startsWith("store_read_failed"))
            assertTrue(gw.trustPosts.isEmpty())
        }

        val brokenInitial = object : WorkspaceTrustCore.PolicyStore {
            override fun load(): WorkspaceTrustCore.PolicyState = throw IOException("disk broken")
            override fun save(state: WorkspaceTrustCore.PolicyState): Boolean = false
        }
        var factoryCalls = 0
        val r0 = WorkspaceTrustCore.ensureWithPolicy(
            { factoryCalls++; FakeGateway() }, root, brokenInitial,
        )
        assertEquals(WorkspaceTrustCore.Outcome.FAILED, r0.outcome)
        assertEquals(0, factoryCalls)
    }

    @Test fun policyStoreSaveFailureThrowsAndRevokeIntentFailureIsNotFakedAsPending() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        store.failSave = true
        try {
            store.update { it.copy(userOptOut = true) }
            fail("expected save failure to throw")
        } catch (_: IOException) {
            // expected
        }
        assertFalse(store.load().userOptOut)

        val gw = FakeGateway()
        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.FAILED, report.outcome)
        assertEquals("revocation_persist_failed", report.detail)
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)
        assertTrue(gw.untrustPosts.isEmpty())
    }

    @Test fun toggleDisableDoesNotConflateWithExplicitRevokeIntent() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        store.update { WorkspaceTrustCore.disableAutoTrustState(it) }
        val s1 = store.load()
        assertFalse(s1.autoTrustEnabled)
        assertFalse("toggle off is not a trust revocation opt-out", s1.userOptOut)
        assertFalse("toggle off must not enqueue revocation", s1.pendingRevocation)

        val gw = FakeGateway()
        val item = WorkspaceTrustCore.WorkspaceItem("wm_existing", root)
        gw.items.add(item)
        gw.trust[item.id] = true
        val r = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, r.outcome)
        assertTrue(gw.untrustPosts.isEmpty())
        assertTrue(gw.trustPosts.isEmpty())

        store.update { WorkspaceTrustCore.reEnableState(it) }
        val offline = WorkspaceTrustCore.revokeWithPolicy(null, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.REVOCATION_PENDING, offline.outcome)
        val s2 = store.load()
        assertTrue(s2.userOptOut)
        assertTrue(s2.pendingRevocation)
        assertTrue("revoke intent must not conflate with toggling autoTrustEnabled", s2.autoTrustEnabled)
        assertFalse(s2.pendingFirstTrustNotice)
    }

    @Test fun offlineRevokeThenNextEnginePassProcessesRevokeBeforeEnsureEvenWhenAutoTrustDisabled() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_srv_1", root)
        val gw = FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true))
        val store = WorkspaceTrustCore.InMemoryPolicyStore()

        val offline = WorkspaceTrustCore.revokeWithPolicy(null, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.REVOCATION_PENDING, offline.outcome)
        assertEquals(0, gw.listCalls)
        assertTrue(store.load().pendingRevocation && store.load().userOptOut)

        store.update { WorkspaceTrustCore.disableAutoTrustState(it) }
        val clock = FakeClock()
        val firstPass = WorkspaceTrustCore.ensureWithPolicy(
            { gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper,
        )
        assertEquals(WorkspaceTrustCore.Outcome.REVOKED, firstPass.outcome)
        assertFalse(firstPass.trusted)
        assertEquals(listOf(item.id), gw.untrustPosts)
        assertTrue("pending revoke must never fall through to auto trust POST", gw.trustPosts.isEmpty())
        assertFalse(gw.trust[item.id] == true)
        assertFalse(store.load().pendingRevocation)
        assertTrue(store.load().userOptOut)
        assertFalse(store.load().autoTrustEnabled)
        assertEquals("revoked", store.load().lastOutcome)

        // 后续启动：pending 已清且 userOptOut 保留，直接 OPTED_OUT，0 新增网关请求。
        val callsAfter = gw.listCalls
        val later = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, later.outcome)
        assertEquals(callsAfter, gw.listCalls)
        assertEquals(1, gw.untrustPosts.size)
    }

    @Test fun onlineRevokeFailureKeepsPendingObservableAndRetryableWithoutAutoTrusting() {
        for (mode in listOf("http_false", "exception", "still_true")) {
            val item = WorkspaceTrustCore.WorkspaceItem("wm_srv_2", root)
            val gw = FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true))
            gw.untrustWriteWorks = mode != "http_false"
            gw.untrustThrows = mode == "exception"
            val store = WorkspaceTrustCore.InMemoryPolicyStore()
            WorkspaceTrustCore.revokeWithPolicy(null, root, store)

            if (mode == "still_true") {
                // untrust POST 声称成功但服务端仍 trusted=true，必须靠 getTrust 复核拦住并保留 pending。
                val gwLying = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
                    override fun untrustWorkspace(workspaceId: String): Boolean {
                        untrustPosts.add(workspaceId)
                        trust[workspaceId] = true
                        return false
                    }
                }
                val clock = FakeClock()
                val r = WorkspaceTrustCore.ensureWithPolicy(
                    { gwLying }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper,
                )
                assertEquals(WorkspaceTrustCore.Outcome.FAILED, r.outcome)
                assertTrue(store.load().pendingRevocation)
                assertTrue(store.load().userOptOut)
                assertTrue(gwLying.trustPosts.isEmpty())
            } else {
                val clock = FakeClock()
                val r = WorkspaceTrustCore.ensureWithPolicy(
                    { gw }, root, store, nanoClock = clock.nanoClock, sleeper = clock.sleeper,
                )
                assertEquals(WorkspaceTrustCore.Outcome.FAILED, r.outcome)
                assertEquals(3, r.attempts)
                assertTrue(store.load().pendingRevocation)
                assertTrue(store.load().userOptOut)
                assertEquals("failed", store.load().lastOutcome)
                assertTrue(gw.trustPosts.isEmpty())
            }

            // 恢复后再次重试成功并清除 pending。
            gw.untrustThrows = false
            gw.untrustWriteWorks = true
            gw.trust[item.id] = true
            val retryStore = if (mode == "still_true") store else store
            val retry = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, retryStore)
            assertEquals(WorkspaceTrustCore.Outcome.REVOKED, retry.outcome)
            assertFalse(store.load().pendingRevocation)
            assertFalse(gw.trust[item.id] == true)
        }
    }

    @Test fun pendingRevocationBudgetExhaustionKeepsPendingAndDoesNotAffectEngineLivenessOrUiReady() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_slow", root)
        val clock = FakeClock()
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                clock.nowNs += 10_000_000_000L
                return super.listWorkspaces()
            }
        }
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        WorkspaceTrustCore.revokeWithPolicy(null, root, store)
        val report = WorkspaceTrustCore.ensureWithPolicy(
            { gw }, root, store, budgetMs = 100L, nanoClock = clock.nanoClock, sleeper = clock.sleeper,
        )
        assertEquals(WorkspaceTrustCore.Outcome.BUDGET_EXHAUSTED, report.outcome)
        assertTrue(store.load().pendingRevocation)
        assertTrue(gw.trustPosts.isEmpty())
        assertTrue(WorkspaceTrustCore.shouldPublishEngineUi(true, false, true, true))
    }

    @Test fun manualReEnableDuringOnlineRevokeBeforePostCancelsRevocation() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_cancel", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                val l = super.listWorkspaces()
                store.update { WorkspaceTrustCore.reEnableState(it) }
                return l
            }
        }
        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store)
        assertEquals("revocation_cancelled", report.detail)
        assertTrue(gw.untrustPosts.isEmpty())
        assertFalse(store.load().pendingRevocation)
        assertFalse(store.load().userOptOut)
        assertTrue(store.load().autoTrustEnabled)
    }

    @Test fun reEnableStateClearsQueuedOfflineRevokeAndAllowsFreshTrustWithoutFirstNoticeRepeat() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        WorkspaceTrustCore.revokeWithPolicy(null, root, store)
        assertTrue(store.load().pendingRevocation)
        store.update { WorkspaceTrustCore.reEnableState(it) }
        val s = store.load()
        assertFalse(s.pendingRevocation)
        assertFalse(s.userOptOut)
        assertTrue(s.autoTrustEnabled)

        val gw = FakeGateway()
        val r = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_WROTE, r.outcome)
        assertTrue(gw.untrustPosts.isEmpty())
        assertFalse(r.firstAutoTrust)
        assertFalse(store.load().pendingFirstTrustNotice)
    }

    @Test fun inFlightGetTrustConcurrentSwitchOffAndOfflineRevokeRacesNeverWriteTrust() {
        repeat(10) {
            val store = WorkspaceTrustCore.InMemoryPolicyStore()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val gw = object : FakeGateway() {
                override fun getTrust(workspaceId: String): Boolean {
                    entered.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    return super.getTrust(workspaceId)
                }
            }
            val worker = Thread {
                WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, budgetMs = 5_000L)
            }
            worker.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            // 模拟设置页并发：主线程先提交离线撤销（立即落盘 userOptOut/pending），另一线程关闭开关。
            val tToggle = Thread {
                store.update { WorkspaceTrustCore.disableAutoTrustState(it) }
            }
            tToggle.start()
            val revokeReport = WorkspaceTrustCore.revokeWithPolicy(null, root, store)
            assertEquals(WorkspaceTrustCore.Outcome.REVOCATION_PENDING, revokeReport.outcome)
            release.countDown()
            tToggle.join(2000)
            worker.join(3000)
            assertFalse("worker thread leaked", worker.isAlive)
            assertTrue(gw.trustPosts.isEmpty())
            assertTrue(store.load().userOptOut)
            // 在途 ensure 可能已在当前轮直接执行并确认了在线撤销（清 pending），或退出后留待下轮处理；
            // 两种收敛路径都必须满足：零 trust POST、保持 userOptOut，且若已清 pending 则服务端确实已撤销。
            if (!store.load().pendingRevocation) {
                assertTrue(gw.untrustPosts.isNotEmpty())
                assertFalse(gw.trust[gw.items.first().id] == true)
            }
        }
    }

    @Test fun concurrentToggleDisableAndRevokeIntentRacesKeepRevocationDurable() {
        repeat(20) {
            val store = WorkspaceTrustCore.InMemoryPolicyStore()
            val start = CountDownLatch(1)
            val t1 = Thread {
                start.await()
                store.update { WorkspaceTrustCore.disableAutoTrustState(it) }
            }
            val t2 = Thread {
                start.await()
                WorkspaceTrustCore.revokeWithPolicy(null, root, store)
            }
            t1.start(); t2.start()
            start.countDown()
            t1.join(2000); t2.join(2000)
            val st = store.load()
            assertTrue(st.userOptOut)
            assertTrue(st.pendingRevocation)
            assertFalse(st.autoTrustEnabled)

            // 并发完成后下一轮在线确保：即使开关关闭也先完成撤销，且不做 trust POST。
            val item = WorkspaceTrustCore.WorkspaceItem("wm_after_race", root)
            val gw = FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true))
            val r = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store)
            assertEquals(WorkspaceTrustCore.Outcome.REVOKED, r.outcome)
            assertTrue(gw.trustPosts.isEmpty())
            assertFalse(store.load().pendingRevocation)
        }
    }

    @Test fun reEnableAndFreshRevokeMaintainLastRevokeCancelledFlag() {
        val cancelled = WorkspaceTrustCore.reEnableState(
            WorkspaceTrustCore.PolicyState(
                userOptOut = true, pendingRevocation = true, lastRevokeCancelled = false,
            ),
        )
        assertTrue(cancelled.lastRevokeCancelled)
        assertFalse(cancelled.userOptOut)
        assertFalse(cancelled.pendingRevocation)

        // 单纯关闭自动开关不取消撤销意图，也不改变撤销取消标记。
        val toggledOff = WorkspaceTrustCore.disableAutoTrustState(cancelled)
        assertTrue(toggledOff.lastRevokeCancelled)
        assertFalse(toggledOff.autoTrustEnabled)

        val freshRevoke = WorkspaceTrustCore.revokeIntentState(cancelled, root)
        assertFalse(freshRevoke.lastRevokeCancelled)
        assertTrue(freshRevoke.userOptOut)
        assertTrue(freshRevoke.pendingRevocation)
    }

    @Test fun reEnableDuringRevokeConfirmGetDoesNotOverwriteOptOutOrBaseline() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_confirm_re", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(
                autoTrustEnabled = true, userOptOut = true, everAutoTrusted = true, pendingRevocation = true,
            ),
        )
        var untrustCalled = false
        var reEnableApplied = false
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun untrustWorkspace(workspaceId: String): Boolean {
                untrustCalled = true
                return super.untrustWorkspace(workspaceId)
            }
            override fun getTrust(workspaceId: String): Boolean {
                if (untrustCalled && !reEnableApplied) {
                    reEnableApplied = true
                    store.update { WorkspaceTrustCore.reEnableState(it) }
                }
                return super.getTrust(workspaceId)
            }
        }

        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, budgetMs = 5_000L)
        assertEquals(1, gw.untrustPosts.size)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertEquals("revocation_cancelled_after_untrust", report.detail)
        val after = store.load()
        assertFalse(after.userOptOut)
        assertFalse(after.pendingRevocation)
        assertTrue(after.autoTrustEnabled)
        // 撤销基线不得回填为 normalized root，否则下一次 ensure 会把在途窗口的 trusted=false 误判为外部撤销。
        assertNull(after.observedRoot)

        // 随后 MainActivity 发出的 ensure 必须能真正补做信任，证明用户最后意图收敛。
        val ensure = WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, budgetMs = 5_000L)
        assertEquals(WorkspaceTrustCore.Outcome.TRUSTED_WROTE, ensure.outcome)
        assertTrue(ensure.trusted)
        assertFalse(store.load().userOptOut)
    }

    @Test fun persistIntentFalseNeverReplaysCancelledOrCompletedRevoke() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_persist_once", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        // 模拟 ioLock 外首次落盘撤销意图。
        WorkspaceTrustCore.revokeWithPolicy(null, root, store)
        assertTrue(store.load().pendingRevocation)
        // 用户排队等 ioLock 期间手动恢复，随后旧请求获得锁。
        store.update { WorkspaceTrustCore.reEnableState(it) }
        val gw = FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true))

        val cancelled = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = false)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, cancelled.outcome)
        assertEquals("revocation_cancelled", cancelled.detail)
        assertTrue(gw.untrustPosts.isEmpty())
        assertEquals(0, gw.listCalls)
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)

        // 另一并发撤销已完成（userOptOut=true, pendingRevocation=false）时也不重放 POST untrust。
        store.update { WorkspaceTrustCore.revokeIntentState(it, root).copy(pendingRevocation = false) }
        val done = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = false)
        assertEquals(WorkspaceTrustCore.Outcome.OPTED_OUT, done.outcome)
        assertEquals("already_revoked", done.detail)
        assertTrue(gw.untrustPosts.isEmpty())

        // persistIntent=false 且撤销意图仍有效时，正常在线撤销一次并复核。
        store.update { WorkspaceTrustCore.revokeIntentState(it, root) }
        val active = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = false)
        assertEquals(WorkspaceTrustCore.Outcome.REVOKED, active.outcome)
        assertEquals(1, gw.untrustPosts.size)
        assertFalse(store.load().pendingRevocation)
        assertTrue(store.load().userOptOut)
    }

    @Test fun reEnableBetweenUntrustPostAndConfirmGetStopsRemainingRetry() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_post_window", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(autoTrustEnabled = true, userOptOut = true, pendingRevocation = true),
        )
        var cancelled = false
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun untrustWorkspace(workspaceId: String): Boolean {
                val r = super.untrustWorkspace(workspaceId)
                if (!cancelled) {
                    cancelled = true
                    store.update { WorkspaceTrustCore.reEnableState(it) }
                }
                // 服务端 untrust 尚未生效，confirm GET 仍 true，旧实现会进入 backoff 后重试。
                trust[workspaceId] = true
                return r
            }
        }

        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, budgetMs = 5_000L, maxAttempts = 3)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertEquals("revocation_cancelled", report.detail)
        assertEquals("在途取消后不得发出第二次 untrust POST", 1, gw.untrustPosts.size)
        assertEquals("取消后不得继续发确认 GET", 0, gw.getTrustCalls)
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)
    }

    @Test fun freshDirectPersistIntentTrueAfterReEnableUntrustsNormally() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_fresh_direct", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore(WorkspaceTrustCore.PolicyState(autoTrustEnabled = true))
        val reEnabled = store.update { WorkspaceTrustCore.reEnableState(it) }
        assertTrue(reEnabled.lastRevokeCancelled)

        val gw = FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true))
        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = true)
        assertEquals(WorkspaceTrustCore.Outcome.REVOKED, report.outcome)
        assertTrue(report.trusted.not())
        assertEquals(listOf(item.id), gw.untrustPosts)
        assertTrue(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)
        assertFalse(store.load().lastRevokeCancelled)
    }

    @Test fun pendingOnlyPersistIntentFalseWithoutPendingNeverCreatesIntentOrCallsGateway() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_pending_none", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(autoTrustEnabled = true, userOptOut = false, pendingRevocation = false),
        )
        val gw = FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true))
        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = false)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertEquals(0, gw.listCalls)
        assertTrue(gw.untrustPosts.isEmpty())
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)
    }

    @Test fun pendingOnlyPersistIntentFalseCancelledDuringListDoesZeroUntrust() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_pending_cancel_list", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(autoTrustEnabled = true, userOptOut = true, pendingRevocation = true, observedRoot = root),
        )
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun listWorkspaces(): List<WorkspaceTrustCore.WorkspaceItem> {
                val r = super.listWorkspaces()
                store.update { WorkspaceTrustCore.reEnableState(it) }
                return r
            }
        }
        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = false)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertTrue(gw.untrustPosts.isEmpty())
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)
    }

    @Test fun pendingOnlyPersistIntentFalseReEnableDuringConfirmGetPreservesLatestIntent() {
        val item = WorkspaceTrustCore.WorkspaceItem("wm_pending_confirm_re", root)
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(autoTrustEnabled = true, userOptOut = true, pendingRevocation = true, observedRoot = root),
        )
        var untrustSent = false
        val gw = object : FakeGateway(items = mutableListOf(item), trust = mutableMapOf(item.id to true)) {
            override fun untrustWorkspace(workspaceId: String): Boolean {
                untrustSent = true
                return super.untrustWorkspace(workspaceId)
            }
            override fun getTrust(workspaceId: String): Boolean {
                if (untrustSent) store.update { WorkspaceTrustCore.reEnableState(it) }
                return super.getTrust(workspaceId)
            }
        }
        val report = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, persistIntent = false)
        assertEquals(WorkspaceTrustCore.Outcome.DISABLED, report.outcome)
        assertEquals("revocation_cancelled_after_untrust", report.detail)
        assertFalse(store.load().userOptOut)
        assertFalse(store.load().pendingRevocation)
        assertNull(store.load().observedRoot)
    }

    @Test fun pendingRevokeNeverFollowsStorageFallbackOrCreatesAnotherWorkspace() {
        val original = WorkspaceTrustCore.WorkspaceItem("external", root)
        val fallback = WorkspaceTrustCore.WorkspaceItem("internal", "/internal/workspace")
        val gw = FakeGateway(mutableListOf(original, fallback), mutableMapOf("external" to true, "internal" to true))
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        WorkspaceTrustCore.revokeWithPolicy(null, root, store)
        WorkspaceTrustCore.ensureWithPolicy({ gw }, fallback.dirPath, store)
        WorkspaceTrustCore.revokeWithPolicy({ gw }, fallback.dirPath, store)
        assertTrue(store.load().pendingRevocation)
        assertEquals(root, store.load().observedRoot)
        assertTrue(gw.untrustPosts.isEmpty())
        gw.items.remove(original)
        WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store, maxAttempts = 1)
        assertEquals(0, gw.createCalls)
        assertTrue(store.load().pendingRevocation)
        gw.items.add(original)
        assertEquals(WorkspaceTrustCore.Outcome.REVOKED, WorkspaceTrustCore.ensureWithPolicy({ gw }, root, store).outcome)
        assertEquals(listOf(original.id), gw.untrustPosts)
        assertEquals(true, gw.trust[fallback.id])
        assertFalse(store.load().pendingRevocation)
    }

    @Test fun changedWorkspaceIdCannotConfirmPendingRevoke() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore(
            WorkspaceTrustCore.PolicyState(observedRoot = root, observedWorkspaceId = "original"))
        val gw = FakeGateway(mutableListOf(WorkspaceTrustCore.WorkspaceItem("replacement", root)))
        WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store, maxAttempts = 1)
        assertTrue(store.load().pendingRevocation)
        assertEquals("original", store.load().observedWorkspaceId)
        assertTrue(gw.untrustPosts.isEmpty())

        val retryStore = WorkspaceTrustCore.InMemoryPolicyStore()
        WorkspaceTrustCore.revokeWithPolicy(null, root, retryStore)
        assertNull(retryStore.load().observedWorkspaceId)
        val original = WorkspaceTrustCore.WorkspaceItem("original-discovered", root)
        val replacement = WorkspaceTrustCore.WorkspaceItem("replacement-same-root", root)
        val retryGw = FakeGateway(
            mutableListOf(original), mutableMapOf(original.id to true), untrustThrows = true,
        )
        val first = WorkspaceTrustCore.revokeWithPolicy(
            { retryGw }, root, retryStore, maxAttempts = 1, persistIntent = false,
        )
        assertEquals(WorkspaceTrustCore.Outcome.FAILED, first.outcome)
        assertEquals(original.id, retryStore.load().observedWorkspaceId)
        assertTrue(retryStore.load().pendingRevocation)

        retryGw.items.clear()
        retryGw.items.add(replacement)
        retryGw.trust[replacement.id] = true
        retryGw.untrustThrows = false
        retryGw.untrustPosts.clear()
        val blocked = WorkspaceTrustCore.revokeWithPolicy(
            { retryGw }, root, retryStore, maxAttempts = 1, persistIntent = false,
        )
        assertEquals(WorkspaceTrustCore.Outcome.FAILED, blocked.outcome)
        assertTrue(retryGw.untrustPosts.isEmpty())
        assertEquals(true, retryGw.trust[replacement.id])
        assertTrue(retryStore.load().pendingRevocation)

        retryGw.items.clear()
        retryGw.items.add(original)
        retryGw.trust[original.id] = true
        val recovered = WorkspaceTrustCore.revokeWithPolicy(
            { retryGw }, root, retryStore, maxAttempts = 1, persistIntent = false,
        )
        assertEquals(WorkspaceTrustCore.Outcome.REVOKED, recovered.outcome)
        assertEquals(listOf(original.id), retryGw.untrustPosts)
        assertEquals(true, retryGw.trust[replacement.id])
        assertFalse(retryStore.load().pendingRevocation)
    }

    @Test fun staleConfirmationCannotClearNewRevokeForSameDirectory() {
        val store = WorkspaceTrustCore.InMemoryPolicyStore()
        val gw = object : FakeGateway(mutableListOf(WorkspaceTrustCore.WorkspaceItem("original", root))) {
            override fun getTrust(workspaceId: String): Boolean {
                store.update { WorkspaceTrustCore.reEnableState(it) }
                WorkspaceTrustCore.revokeWithPolicy(null, root, store)
                return false
            }
        }
        val result = WorkspaceTrustCore.revokeWithPolicy({ gw }, root, store)
        assertNotEquals(WorkspaceTrustCore.Outcome.REVOKED, result.outcome)
        assertTrue(store.load().pendingRevocation)
    }
}
