package com.kimbox

import org.junit.Assert.*
import org.junit.Test

class AppVersionTest {
    @Test fun spdevIsNotConsideredOlderThanStable051() {
        assertFalse(UpdatePolicy.isNewerVersion("0.5.1", "0.5.5-spdev.4"))
        assertTrue(UpdatePolicy.isNewerVersion("0.5.5-spdev.4", "0.5.1"))
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.1"))
    }

    @Test fun prereleaseNumericSequenceComparesNumerically() {
        assertTrue(UpdatePolicy.isNewerVersion("0.5.5-spdev.10", "0.5.5-spdev.4"))
        assertFalse(UpdatePolicy.isNewerVersion("0.5.5-spdev.4", "0.5.5-spdev.10"))
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.5-spdev.10"))
    }

    @Test fun multiDigitMinorAndPatchVersions() {
        assertTrue(UpdatePolicy.isNewerVersion("0.5.10", "0.5.9"))
        assertTrue(UpdatePolicy.isNewerVersion("0.10.0", "0.9.99"))
        assertTrue(UpdatePolicy.isNewerVersion("1.0.0", "0.99.99"))
    }

    @Test fun prereleaseToSameVersionFormalIsUpgradeButNotReverse() {
        assertTrue(UpdatePolicy.isNewerVersion("0.5.5", "0.5.5-spdev.4"))
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.5"))
        assertFalse(UpdatePolicy.isNewerVersion("0.5.5-spdev.4", "0.5.5"))
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5", "0.5.5-spdev.4"))
    }

    @Test fun formalChannelNeverAutoOffersPrerelease() {
        assertTrue(UpdatePolicy.isNewerVersion("0.5.6-spdev.1", "0.5.5"))
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5", "0.5.6-spdev.1"))
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.6-beta.1"))
    }

    @Test fun semverOrgPrecedenceExamples() {
        val ordered = listOf(
            "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
            "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0",
        )
        for (i in 0 until ordered.size - 1) {
            assertTrue("${ordered[i]} < ${ordered[i + 1]}", UpdatePolicy.isNewerVersion(ordered[i + 1], ordered[i]))
        }
    }

    @Test fun buildMetadataAndVPrefixDoNotBreakComparison() {
        assertEquals(SemVersion.parse("v0.5.5"), SemVersion.parse("0.5.5+build.7"))
        assertFalse(UpdatePolicy.isNewerVersion("v0.5.5+build2", "0.5.5+build1"))
        assertTrue(UpdatePolicy.isNewerVersion("v0.5.6", "0.5.5"))
    }

    @Test fun manualBuildNumbersOnlyChangeTheDisplayName() {
        val stable = "0.6.0"
        val first = "$stable+ci.1"
        val next = "$stable+ci.2"
        assertEquals(SemVersion.parse(stable), SemVersion.parse(next))
        for (from in listOf(stable, first, next)) {
            for (to in listOf(stable, first, next)) {
                assertFalse(UpdatePolicy.isNewerVersion(to, from))
                assertFalse(UpdatePolicy.isUpgradeAvailable(from, to))
            }
            assertFalse(UpdatePolicy.isUpgradeAvailable(from, "0.6.1-spdev.1", true))
            assertTrue(UpdatePolicy.isUpgradeAvailable(from, "0.6.1"))
        }
        val published = listOf(UpdatePolicy.Candidate("v0.6.0", "", "", emptyList()))
        val result = requireNotNull(UpdatePolicy.selectBest(next, published))
        assertFalse(result.isCurrentAheadOfOnline)
        assertFalse(result.isUpgrade)
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.6.1-spdev.1+ci.3", "0.6.1-spdev.2", true))
    }

    @Test fun malformedVersionsNeverReportUpgrade() {
        for (bad in listOf("", "latest", "0.5.", "0.5.5-", "1.2.3-..", "0.5.5+")) {
            assertNull(bad, SemVersion.parse(bad))
            assertFalse(UpdatePolicy.isNewerVersion(bad, "0.5.1"))
            assertFalse(UpdatePolicy.isNewerVersion("0.5.1", bad))
            assertFalse(UpdatePolicy.isUpgradeAvailable(bad, "9.9.9"))
        }
    }

    @Test fun selectBestHonoursChannelAndNeverUpgradesToOlderVersion() {
        val mixed = listOf(
            UpdatePolicy.Candidate("0.5.1", "u1", "", emptyList()),
            UpdatePolicy.Candidate("0.5.5-spdev.4", "u2", "", emptyList()),
            UpdatePolicy.Candidate("0.5.5-spdev.10", "u3", "", emptyList()),
            UpdatePolicy.Candidate("0.5.6-beta.1", "u4", "", emptyList()),
        )
        val spdevSel = UpdatePolicy.selectBest("0.5.5-spdev.4", mixed)!!
        assertEquals("0.5.5-spdev.10", spdevSel.candidate.version)
        assertTrue(spdevSel.isUpgrade)

        val formalSel = UpdatePolicy.selectBest("0.5.1", mixed)!!
        assertEquals("0.5.1", formalSel.candidate.version)
        assertFalse(formalSel.isUpgrade)
        assertFalse(formalSel.isCurrentAheadOfOnline)

        val downgradeCase = UpdatePolicy.selectBest(
            "0.5.5-spdev.4",
            listOf(UpdatePolicy.Candidate("0.5.1", "u1", "", emptyList())),
        )!!
        assertEquals("0.5.1", downgradeCase.candidate.version)
        assertFalse(downgradeCase.isUpgrade)
        assertTrue(downgradeCase.isCurrentAheadOfOnline)
    }

    @Test fun formalUsersNeverReceiveFormallyTaggedGithubPrerelease() {
        val githubRcFormalTag = UpdatePolicy.Candidate("0.6.0", "rc", "", emptyList(), prerelease = true)
        val stable = UpdatePolicy.Candidate("0.5.6", "stable", "", emptyList(), prerelease = false)
        val sel = UpdatePolicy.selectBest("0.5.5", listOf(githubRcFormalTag, stable))!!
        assertEquals("0.5.6", sel.candidate.version)
        assertTrue(sel.isUpgrade)

        // 即使线上只有 GitHub 标记为 prerelease 的正式标签候选，正式用户也绝不提示升级
        val onlyRc = UpdatePolicy.selectBest("0.5.5", listOf(githubRcFormalTag))
        assertTrue(onlyRc == null || !onlyRc.isUpgrade)
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5", "0.6.0", candidateGithubPrerelease = true))
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.5.5", "0.6.0", candidateGithubPrerelease = false))
        // 正式标签 + GitHub prerelease 且无 SemVer 后缀的候选不归属 spdev 预发布通道
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.6.0", candidateGithubPrerelease = true))
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.5", candidateGithubPrerelease = true))
    }

    @Test fun spdevPrereleaseFlagPolicyIsConsistentWithSemverChannel() {
        // spdev 用户可晋升真正的正式版（GitHub prerelease=false）
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.5", candidateGithubPrerelease = false))
        // 同通道 spdev 预发布标签按标签通道识别（即便发布者漏勾/多勾 GitHub prerelease 复选框）
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.5-spdev.10", candidateGithubPrerelease = true))
        assertTrue(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.5-spdev.10", candidateGithubPrerelease = false))
        // 仍不跨其它预发布通道
        assertFalse(UpdatePolicy.isUpgradeAvailable("0.5.5-spdev.4", "0.5.6-beta.1", candidateGithubPrerelease = true))
    }
}
