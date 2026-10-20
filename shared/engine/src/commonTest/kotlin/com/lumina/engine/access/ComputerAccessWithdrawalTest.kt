package com.lumina.engine.access

import kotlin.test.Test
import kotlin.test.assertEquals

class ComputerAccessWithdrawalTest {
    @Test
    fun repeatedWithdrawalNeverCallsADestroyedHandleAgain() {
        var destroyed = false
        var nativeCalls = 0
        var releases = 0
        val withdrawal = ComputerAccessWithdrawal(
            withdraw = {
                check(!destroyed) { "Native handle has already been destroyed" }
                nativeCalls++
            },
            release = {
                releases++
                destroyed = true
            },
        )
        withdrawal.cancel()
        withdrawal.cancel()
        assertEquals(1, nativeCalls)
        assertEquals(1, releases)
    }

    @Test
    fun answerClosingTheHandleBeforeWithdrawalDoesNotThrowOrSkipRelease() {
        var releases = 0
        val withdrawal = ComputerAccessWithdrawal(
            withdraw = { throw IllegalStateException("Native handle has already been destroyed") },
            release = { releases++ },
        )
        withdrawal.cancel()
        withdrawal.cancel()
        assertEquals(1, releases)
    }
}
