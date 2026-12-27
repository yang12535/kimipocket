package com.kimbox

/**
 * SemVer 2.0 版本解析与比较（纯 Kotlin，不依赖 Android / org.json，可直接跑 JVM 单测）。
 * 与旧实现的区别：不会把 "0.5.5-spdev.4" 的中间段 toIntOrNull() 失败截断成 0 而误判比 0.5.1 旧。
 */
data class SemVersion(
    val major: Long,
    val minor: Long,
    val patch: Long,
    val prerelease: List<String>,
) : Comparable<SemVersion> {
    val isPrerelease: Boolean get() = prerelease.isNotEmpty()

    /** 预发布通道名（首个标识符的前导字母部分，如 0.5.5-spdev.4 → "spdev"），正式版为 null */
    val channel: String?
        get() = prerelease.firstOrNull()
            ?.takeWhile { it.isLetter() }
            ?.lowercase()
            ?.ifBlank { null }

    override fun compareTo(other: SemVersion): Int {
        if (major != other.major) return if (major > other.major) 1 else -1
        if (minor != other.minor) return if (minor > other.minor) 1 else -1
        if (patch != other.patch) return if (patch > other.patch) 1 else -1
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1 // 同核心版本正式版高于预发布版
        if (other.prerelease.isEmpty()) return -1
        for (i in 0 until minOf(prerelease.size, other.prerelease.size)) {
            val c = compareIdentifier(prerelease[i], other.prerelease[i])
            if (c != 0) return c
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun equals(other: Any?): Boolean =
        other is SemVersion && compareTo(other) == 0

    override fun hashCode(): Int {
        var result = major.hashCode()
        result = 31 * result + minor.hashCode()
        result = 31 * result + patch.hashCode()
        result = 31 * result + prerelease.hashCode()
        return result
    }

    companion object {
        private val IDENT_RE = Regex("^[0-9A-Za-z-]+$")

        fun parse(raw: String): SemVersion? {
            val text = raw.trim().removePrefix("v").removePrefix("V")
            if (text.isEmpty() || text.any { it.isWhitespace() }) return null
            val plusIdx = text.indexOf('+')
            val coreAndPre: String
            if (plusIdx >= 0) {
                val build = text.substring(plusIdx + 1)
                if (!isValidDotIdentifiers(build)) return null
                coreAndPre = text.substring(0, plusIdx)
            } else {
                coreAndPre = text
            }
            val dashIdx = coreAndPre.indexOf('-')
            val core = if (dashIdx >= 0) coreAndPre.substring(0, dashIdx) else coreAndPre
            val pre = if (dashIdx >= 0) coreAndPre.substring(dashIdx + 1) else null
            val coreParts = core.split('.')
            if (coreParts.size !in 1..3) return null
            val nums = LongArray(3) { 0L }
            for (i in coreParts.indices) {
                val part = coreParts[i]
                if (part.isEmpty() || part.any { !it.isDigit() }) return null
                nums[i] = part.toLongOrNull() ?: return null
            }
            val prerelease: List<String> = if (pre != null) {
                if (!isValidDotIdentifiers(pre)) return null
                pre.split('.')
            } else emptyList()
            return SemVersion(nums[0], nums[1], nums[2], prerelease)
        }

        private fun isValidDotIdentifiers(s: String): Boolean {
            if (s.isEmpty()) return false
            return s.split('.').all { it.isNotEmpty() && IDENT_RE.matches(it) }
        }

        private fun compareIdentifier(a: String, b: String): Int {
            val aNum = a.all { it.isDigit() }
            val bNum = b.all { it.isDigit() }
            if (aNum && bNum) {
                val na = a.trimStart('0').ifEmpty { "0" }
                val nb = b.trimStart('0').ifEmpty { "0" }
                if (na.length != nb.length) return if (na.length < nb.length) -1 else 1
                return na.compareTo(nb)
            }
            if (aNum != bNum) return if (aNum) -1 else 1 // 数字标识符 < 字母数字标识符
            return a.compareTo(b)
        }
    }
}

/** 更新通道与「是否可提示升级」的纯决策规则，防止跨通道降级或把旧版当新版推给用户。 */
object UpdatePolicy {
    private val ciVersion = Regex("^[vV]?\\d+\\.\\d+\\.\\d+-ci-[0-9a-f]{12}\\+([1-9]\\d*)$")

    data class Candidate(
        val version: String,
        val url: String,
        val notes: String,
        val tags: List<String>,
        val prerelease: Boolean = false,
    )

    data class Selection(
        val candidate: Candidate,
        val isUpgrade: Boolean,
        val isCurrentAheadOfOnline: Boolean,
    )

    /** 纯版本序比较：latest 严格高于 current 才返回 true；解析失败一律按不更新处理 */
    fun isNewerVersion(latest: String, current: String): Boolean {
        val a = SemVersion.parse(latest) ?: return false
        val b = SemVersion.parse(current) ?: return false
        return compareVersions(latest, a, current, b) > 0
    }

    private fun compareVersions(aName: String, a: SemVersion, bName: String, b: SemVersion): Int {
        if (a.channel == "ci" && b.channel == "ci" &&
            a.major == b.major && a.minor == b.minor && a.patch == b.patch
        ) {
            // CI 的 SHA 用于定位源码。同一基线的更新顺序跟随 APK 的 versionCode。
            val aCode = ciVersion.matchEntire(aName.trim())?.groupValues?.get(1)?.toLongOrNull()
            val bCode = ciVersion.matchEntire(bName.trim())?.groupValues?.get(1)?.toLongOrNull()
            if (aCode != null || bCode != null) return (aCode ?: 0L).compareTo(bCode ?: 0L)
        }
        return a.compareTo(b)
    }

    /**
     * 通道策略：
     * - 正式版安装包：只接受正式版候选（不把 prerelease 推给正式版用户）。
     * - 预发布安装包（如 spdev）：可接受正式版（如 spdev 晋升正式版）与同预发布通道的更新（如 spdev.4 → spdev.10）；
     *   不跨到其它预发布标签通道（避免 spdev 被塞 beta/rc 等未预期通道）。
     */
    fun channelMatches(current: SemVersion, candidate: SemVersion, candidateGithubPrerelease: Boolean = false): Boolean {
        // GitHub prerelease 标志与 SemVer 预发布标签共同决定候选是否为「非正式版」：
        // 正式用户只收 GitHub prerelease=false 且标签无预发布后缀的正式版；
        // 预发布用户可收正式版（GitHub prerelease=false 且无预发布后缀，如 spdev 晋升正式版），
        // 或同预发布通道的预发布标签候选；标签为正式版但 GitHub 勾选 prerelease 的候选无通道归属，不自动推给任何人。
        if (!candidate.isPrerelease && !candidateGithubPrerelease) {
            // CI 基于当前已发布版本构建。它的 versionCode 高于这个正式基线。
            return current.channel != "ci" || candidate > current.copy(prerelease = emptyList())
        }
        return current.isPrerelease && current.channel != null &&
            candidate.isPrerelease && current.channel == candidate.channel
    }

    fun isUpgradeAvailable(currentVersion: String, candidateVersion: String, candidateGithubPrerelease: Boolean = false): Boolean {
        val cur = SemVersion.parse(currentVersion) ?: return false
        val cand = SemVersion.parse(candidateVersion) ?: return false
        return channelMatches(cur, cand, candidateGithubPrerelease) &&
            compareVersions(candidateVersion, cand, currentVersion, cur) > 0
    }

    /**
     * 从候选集中挑出 SemVer 最高且通道匹配的一个，并标明它对当前版本是否构成升级。
     * 即使候选都旧于当前版本也会返回最高项，但 isUpgrade=false，UI 只显示「本机版本比线上新」，绝不给下载升级提示。
     */
    fun selectBest(currentVersion: String, candidates: List<Candidate>): Selection? {
        val cur = SemVersion.parse(currentVersion) ?: return null
        var best: Pair<SemVersion, Candidate>? = null
        for (c in candidates) {
            val sv = SemVersion.parse(c.version) ?: continue
            if (!channelMatches(cur, sv, c.prerelease)) continue
            if (best == null || compareVersions(c.version, sv, best.second.version, best.first) > 0) best = sv to c
        }
        val (bestVer, bestCand) = best ?: return null
        val order = compareVersions(bestCand.version, bestVer, currentVersion, cur)
        return Selection(
            candidate = bestCand,
            isUpgrade = order > 0,
            isCurrentAheadOfOnline = order < 0,
        )
    }
}
