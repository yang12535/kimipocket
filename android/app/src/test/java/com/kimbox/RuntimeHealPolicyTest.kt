package com.kimbox

import org.junit.Assert.*
import org.junit.Test

class RuntimeHealPolicyTest {
    private val linkerLog = "node: CANNOT LINK EXECUTABLE \"./node\": cannot locate symbol \"SSL_CTX_new\" referenced by \"libnode.so\""
    private val engineModuleLog = """
        node:internal/modules/cjs/loader:1200
          throw err;
        Error: Cannot find module '../build/Release/pty.node'
            at Module._resolveFilename (node:internal/modules/cjs/loader:1145:15)
            at require (node:internal/modules/helpers:188:16)
            at Object.<anonymous> (/data/data/com.kimbox/files/usr/lib/node_modules/@moonshot-ai/kimi-code/node_modules/node-pty/lib/index.js:12:15) {
          code: 'MODULE_NOT_FOUND',
          requireStack: [ '/data/data/com.kimbox/files/usr/lib/node_modules/@moonshot-ai/kimi-code/dist/main.mjs' ]
        }
    """.trimIndent()

    @Test fun linkerErrorNeedsNonZeroExitAndRepeatedFastFailures() {
        assertFalse(RuntimeHealPolicy.shouldSelfHeal(0, 5, 1000, linkerLog))
        assertFalse(RuntimeHealPolicy.shouldSelfHeal(1, 1, 1000, linkerLog))
        assertFalse(RuntimeHealPolicy.shouldSelfHeal(1, 2, 121_000, linkerLog))
        assertTrue(RuntimeHealPolicy.shouldSelfHeal(1, 2, 3000, linkerLog))
    }

    @Test fun workspaceScriptModuleNotFoundNeverTriggersWipe() {
        val userLog = """
            Error: Cannot find module 'lodash-es'
                at Function.Module._resolveFilename (node:internal/modules/cjs/loader:1145:15)
                at Object.<anonymous> (/storage/emulated/0/Android/data/com.kimbox/files/workspace/index.js:1:18) {
              code: 'MODULE_NOT_FOUND',
              requireStack: [ '/storage/emulated/0/Android/data/com.kimbox/files/workspace/index.js' ]
            }
        """.trimIndent()
        assertFalse(RuntimeHealPolicy.isEngineLoadError(userLog))
        assertFalse(RuntimeHealPolicy.shouldSelfHeal(1, 4, 1000, userLog))
        assertFalse(RuntimeHealPolicy.isEngineLoadError("user script printed MODULE_NOT_FOUND text"))
    }

    @Test fun engineInternalModuleFailureQualifies() {
        assertTrue(RuntimeHealPolicy.isEngineLoadError(engineModuleLog))
        assertTrue(RuntimeHealPolicy.shouldSelfHeal(1, 2, 5000, engineModuleLog))
    }

    @Test fun installedPackagesExtractsOnlyInstalledEntries() {
        val status = """
            Package: bash
            Status: install ok installed
            Version: 5.2

            Package: removed-pkg
            Status: deinstall ok config-files
            Version: 1.0

            Package: curl
            Status: install ok installed
            Version: 8.0
        """.trimIndent()
        assertEquals(listOf("bash", "curl"), RuntimeHealPolicy.installedPackages(status))
    }
}
