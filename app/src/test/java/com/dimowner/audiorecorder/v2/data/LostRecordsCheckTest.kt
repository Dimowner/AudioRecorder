package com.dimowner.audiorecorder.v2.data

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LostRecordsCheckTest {

    private val recordsDataSource = mockk<RecordsDataSource>()
    private val prefs = mockk<PrefsV2>()
    private lateinit var check: LostRecordsCheck

    private val week = 7L * 24 * 60 * 60 * 1000
    private val now = 100L * week

    /** What [PrefsV2.lastLostRecordsCheckTime] holds, and has been set to. */
    private var storedTime = 0L

    @Before
    fun setUp() {
        every { prefs.isDatabaseMigratedToRoom } returns true
        every { prefs.lastLostRecordsCheckTime } answers { storedTime }
        every { prefs.lastLostRecordsCheckTime = any() } answers { storedTime = firstArg() }
        coEvery { recordsDataSource.getLostRecordIds() } returns emptyList()
        check = LostRecordsCheck(recordsDataSource, prefs)
    }

    @Test
    fun `the interval is a week`() {
        assertEquals(week, LOST_RECORDS_CHECK_INTERVAL_MS)
    }

    @Test
    fun `walks the library when it never has, and remembers when`() = runBlocking {
        storedTime = 0L
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(3L, 5L)

        assertTrue(check.checkIfDue(now))

        assertEquals(now, storedTime)
        assertEquals(listOf(3L, 5L), check.pendingLostRecordIds)
    }

    @Test
    fun `does nothing the day after a walk`() = runBlocking {
        storedTime = now - 24L * 60 * 60 * 1000

        assertFalse(check.checkIfDue(now))

        coVerify(exactly = 0) { recordsDataSource.getLostRecordIds() }
        assertEquals("the stored time stays the time of the last walk", now - 24L * 60 * 60 * 1000, storedTime)
        assertTrue(check.pendingLostRecordIds.isEmpty())
    }

    @Test
    fun `does nothing a millisecond short of a week`() = runBlocking {
        storedTime = now - week + 1

        assertFalse(check.checkIfDue(now))

        coVerify(exactly = 0) { recordsDataSource.getLostRecordIds() }
    }

    @Test
    fun `walks the library once a whole week has passed`() = runBlocking {
        storedTime = now - week

        assertTrue(check.checkIfDue(now))

        coVerify(exactly = 1) { recordsDataSource.getLostRecordIds() }
        assertEquals(now, storedTime)
    }

    @Test
    fun `walks the library when the clock was set back since the last walk`() = runBlocking {
        // Otherwise a stored time in the future would hold the next walk off until the clock caught up.
        storedTime = now + 30L * 24 * 60 * 60 * 1000

        assertTrue(check.checkIfDue(now))

        assertEquals("the stored time is put right", now, storedTime)
    }

    @Test
    fun `finding nothing is remembered too, so the next look is a week away`() = runBlocking {
        storedTime = 0L

        assertTrue(check.checkIfDue(now))
        assertFalse(check.checkIfDue(now + 1000))

        assertTrue(check.pendingLostRecordIds.isEmpty())
        coVerify(exactly = 1) { recordsDataSource.getLostRecordIds() }
    }

    @Test
    fun `a walk that is cut short is not remembered, so it is tried at the next start`() = runBlocking {
        storedTime = 0L
        coEvery { recordsDataSource.getLostRecordIds() } throws CancellationException("scope cancelled")

        val isCancelled = try {
            check.checkIfDue(now)
            false
        } catch (e: CancellationException) {
            true
        }

        assertTrue("cancellation must not be swallowed", isCancelled)
        assertEquals(0L, storedTime)
        verify(exactly = 0) { prefs.lastLostRecordsCheckTime = any() }
    }

    @Test
    fun `runSafely swallows a failure and leaves the time alone`() = runBlocking {
        storedTime = 0L
        coEvery { recordsDataSource.getLostRecordIds() } throws IllegalStateException("db closed")

        check.runSafely(now)

        assertEquals(0L, storedTime)
        assertTrue(check.pendingLostRecordIds.isEmpty())
    }

    @Test
    fun `runSafely lets cancellation through`() = runBlocking {
        coEvery { recordsDataSource.getLostRecordIds() } throws CancellationException("scope cancelled")

        val isCancelled = try {
            check.runSafely(now)
            false
        } catch (e: CancellationException) {
            true
        }

        assertTrue(isCancelled)
    }

    @Test
    fun `what was found waits until it is cleared`() = runBlocking {
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(7L)
        check.checkIfDue(now)
        assertEquals(listOf(7L), check.pendingLostRecordIds)

        check.clearPending()

        assertTrue(check.pendingLostRecordIds.isEmpty())
    }

    @Test
    fun `a later walk replaces what an earlier one found`() = runBlocking {
        coEvery { recordsDataSource.getLostRecordIds() } returnsMany listOf(listOf(7L), listOf(8L, 9L))
        check.checkIfDue(now)

        assertTrue(check.checkIfDue(now + week))

        assertEquals(listOf(8L, 9L), check.pendingLostRecordIds)
    }

    @Test
    fun `a walk is made once however many times the app starts that week`() = runBlocking {
        for (start in 0 until 5) check.runSafely(now + start * 60_000L)

        coVerify(exactly = 1) { recordsDataSource.getLostRecordIds() }
    }
    @Test
    fun `dismissed records are not offered again, the others still are`() {
        check.dismiss(listOf(7L, 9L))

        assertEquals(listOf(8L), check.notDismissed(listOf(7L, 8L, 9L)))
    }

    @Test
    fun `dismissing clears what the walk found`() = runBlocking {
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(7L, 8L)
        check.checkIfDue(now)

        check.dismiss(listOf(7L, 8L))

        assertTrue(check.pendingLostRecordIds.isEmpty())
    }

    @Test
    fun `nothing is dismissed at first`() {
        assertEquals(listOf(1L, 2L), check.notDismissed(listOf(1L, 2L)))
    }
    @Test
    fun `dismissing one record keeps the others the walk found`() = runBlocking {
        // The Home screen's dialog shows only the active record: the rest must still reach Records.
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(7L, 8L, 9L)
        check.checkIfDue(now)

        check.dismiss(listOf(8L))

        assertEquals(listOf(7L, 9L), check.pendingLostRecordIds)
    }

    @Test
    fun `reviewed records are handed over and count as dismissed`() = runBlocking {
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(7L, 8L)
        check.checkIfDue(now)

        check.review(listOf(7L))

        assertEquals(listOf(7L), check.idsToReview)
        assertEquals(listOf(8L), check.pendingLostRecordIds)
        assertTrue(check.notDismissed(listOf(7L)).isEmpty())
    }

    @Test
    fun `nothing is handed over before a review`() {
        assertTrue(check.idsToReview.isEmpty())
    }
    @Test
    fun `waits for the legacy database import before walking`() = runBlocking {
        // MainActivity imports the V1 database in the background after the check is scheduled: a
        // walk over a half-filled library would be stored as a whole one.
        every { prefs.isDatabaseMigratedToRoom } returns false

        assertFalse(check.checkIfDue(now))

        coVerify(exactly = 0) { recordsDataSource.getLostRecordIds() }
        assertEquals("tried again at the next start", 0L, storedTime)
    }

    @Test
    fun `a record found present again is forgotten but not dismissed`() = runBlocking {
        coEvery { recordsDataSource.getLostRecordIds() } returns listOf(7L, 8L)
        check.checkIfDue(now)

        check.forget(listOf(7L))

        assertEquals(listOf(8L), check.pendingLostRecordIds)
        assertEquals("offered again should it go missing again", listOf(7L), check.notDismissed(listOf(7L)))
    }
}
