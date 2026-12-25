package com.kimbox

import org.junit.Assert.*
import org.junit.Test

class EngineRecoveryPolicyTest {
    @Test fun stoppedEngineIsRecoveredOnFirstForegroundReturn() {
        assertTrue(EngineRecoveryPolicy.shouldAutoRecover(false, false, null, 1000L))
    }

    @Test fun activeOrRunningEngineIsNotRestartedAutomatically() {
        assertFalse(EngineRecoveryPolicy.shouldAutoRecover(true, false, null, 1000L))
        assertFalse(EngineRecoveryPolicy.shouldAutoRecover(false, true, null, 1000L))
    }

    @Test fun immediateCallbacksAreThrottledButLaterReturnRetries() {
        assertFalse(EngineRecoveryPolicy.shouldAutoRecover(false, false, 1000L, 1000L + 500L))
        assertFalse(EngineRecoveryPolicy.shouldAutoRecover(false, false, 1000L, 1000L + 9_999L))
        assertTrue(EngineRecoveryPolicy.shouldAutoRecover(false, false, 1000L, 1000L + 10_000L))
    }

    @Test fun clockRollbackDoesNotLockOutRecovery() {
        assertTrue(EngineRecoveryPolicy.shouldAutoRecover(false, false, 50_000L, 10_000L))
    }
}
