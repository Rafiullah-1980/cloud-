package com.phonecloud

/** Tuning numbers for the scheduler. Times are in milliseconds unless the name says _S (seconds). */
object Sched {
    const val HB_INTERVAL_MS = 3000L      // worker sends "still working" this often
    const val HB_TIMEOUT_MS = 15000L      // no heartbeat for this long = worker is dead, task goes back
    const val ALIVE_MS = 20000L           // worker counts as online if it was seen within this time
    const val TARGET_S = 8.0              // aim for chunks that take about this long on the phone that gets them
    const val PROBE_S = 2.0               // the very first chunk of a job type on a phone is a short probe
    const val MIN_CHUNK_S = 0.5           // do not cut chunks smaller than this (except at the tail)
    const val RAMP = 8.0                  // a chunk may be at most this many times bigger than the previous one
    const val RESCUE_MIN_MS = 5000L       // do not duplicate a task before it has run this long
    const val MAX_COPIES = 2              // a task runs on at most this many phones at once
    const val DEFAULT_ATTEMPTS = 3
    const val COOLDOWN_MS = 60000L        // a phone that failed several tasks in a row rests this long
    const val COOLDOWN_AFTER_FAILS = 3
    const val RETENTION_MS = 24L * 3600L * 1000L
}
