package com.dimowner.audiorecorder.v2.data.migration

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers [RecordsStorageMigrationGate]: one automatic start per process, none after any run. */
class RecordsStorageMigrationGateTest {

    private val gate = RecordsStorageMigrationGate()

    @Test
    fun `automatic start is claimed once per process`() {
        assertTrue(gate.isAutomaticStartAllowed())
        assertTrue(gate.tryClaimAutomaticStart())
        assertFalse(gate.isAutomaticStartAllowed())
        repeat(4) { assertFalse(gate.tryClaimAutomaticStart()) }
    }

    @Test
    fun `no automatic start after a run started for a reason`() {
        gate.onRunStarted()
        assertFalse(gate.isAutomaticStartAllowed())
        assertFalse(gate.tryClaimAutomaticStart())
    }

    @Test
    fun `explicit request waits until a run starts`() {
        assertFalse(gate.isExplicitStartRequested())
        gate.requestExplicitStart()
        assertTrue(gate.isExplicitStartRequested())
        gate.onRunStarted()
        assertFalse(gate.isExplicitStartRequested())
    }

    @Test
    fun `explicit request is dropped when there is nothing to move`() {
        gate.requestExplicitStart()
        gate.clearExplicitStartRequest()
        assertFalse(gate.isExplicitStartRequested())
        // Dropping it starts nothing and spends nothing.
        assertTrue(gate.isAutomaticStartAllowed())
    }

    @Test
    fun `explicit request leaves the automatic start alone until a run starts`() {
        gate.requestExplicitStart()
        assertTrue(gate.isAutomaticStartAllowed())
    }

    @Test
    fun `only a start with a reason makes a run in progress start over`() {
        assertTrue(RecordsStorageMigrationService.isRerunRequestedBy(isAutomatic = false))
        assertFalse(RecordsStorageMigrationService.isRerunRequestedBy(isAutomatic = true))
    }
}
