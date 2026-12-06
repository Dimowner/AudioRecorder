package com.dimowner.audiorecorder.v2.startup

/** Runs every job but those in [disabled], and remembers the order they were asked for. */
class FakeStartupJobGuard(var disabled: Set<StartupJob> = emptySet()) : StartupJobGuard {

    val asked = mutableListOf<StartupJob>()

    override suspend fun run(job: StartupJob, block: suspend () -> Unit): Boolean {
        asked += job
        if (job in disabled) return false
        block()
        return true
    }
}
