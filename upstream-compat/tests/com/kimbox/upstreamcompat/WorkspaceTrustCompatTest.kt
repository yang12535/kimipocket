package com.kimbox.upstreamcompat

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class WorkspaceTrustCompatTest {
    private open class FakeGateway(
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
}
