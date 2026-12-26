package com.ricky.mapsinstinct

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareGenerationGateTest {
    @Test fun newShareInvalidatesPreviousWork() {
        val gate = ShareGenerationGate()
        val first = gate.next()
        assertTrue(gate.isCurrent(first))
        val second = gate.next()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
    }

    @Test fun cancelInvalidatesWorkWithoutStartingNewWork() {
        val gate = ShareGenerationGate()
        val work = gate.next()
        gate.invalidate()
        assertFalse(gate.isCurrent(work))
    }
}
