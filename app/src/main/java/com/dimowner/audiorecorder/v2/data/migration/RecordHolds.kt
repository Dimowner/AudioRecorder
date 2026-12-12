package com.dimowner.audiorecorder.v2.data.migration

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records whose file something is working on by its path, such as finalizing a recording or
 * decoding its waveform. [RecordsStorageMover] leaves a held record where it is, whoever asked
 * for the move: the storage migration and [RecordsPublisher] alike.
 *
 * Take the hold **before** reading the record's path. The mover re-points a row only under the same
 * lock [hold] takes, so once [hold] returns, the path read afterwards stays valid until [release].
 */
@Singleton
class RecordHolds @Inject constructor() {

    private val lock = Any()

    /** Number of outstanding holds per record id. Guarded by [lock]. */
    private val counts = HashMap<Long, Int>()

    /** Holds nest, so one piece of work can hand over to the next without a gap in between. */
    fun hold(recordId: Long) {
        if (recordId < 0) return
        synchronized(lock) { counts.merge(recordId, 1, Int::plus) }
    }

    /** Ends one [hold]. */
    fun release(recordId: Long) {
        if (recordId < 0) return
        synchronized(lock) {
            val count = counts[recordId] ?: return
            if (count > 1) counts[recordId] = count - 1 else counts.remove(recordId)
        }
    }

    fun isHeld(recordId: Long): Boolean = synchronized(lock) { counts.containsKey(recordId) }

    /**
     * Runs [block] unless [recordId] is held, with no [hold] able to start until it returns.
     * Keep [block] short: [hold] waits for it.
     *
     * @return what [block] returned, or null when the record is held.
     */
    fun <T : Any> ifNotHeld(recordId: Long, block: () -> T): T? = synchronized(lock) {
        if (counts.containsKey(recordId)) null else block()
    }
}
