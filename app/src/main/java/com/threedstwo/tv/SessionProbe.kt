package com.threedstwo.tv

import com.threedstwo.tv.core.session.ConnectionState

/** Read-only snapshot of the running session for automated (instrumented) tests and diagnostics. */
object SessionProbe {
    @Volatile var state: ConnectionState = ConnectionState.DISCONNECTED
    @Volatile var presentedFrames = 0L
    @Volatile var decodedFrames = 0L
    @Volatile var timedOutLatchReports = 0L
    @Volatile var lateLatchReports = 0L
    @Volatile var decodeErrors = 0L
    @Volatile var surfaceWidth = 0

    /** Diagnosis: ignore the compositor's reports (they are still recorded). */
    @Volatile var ignoreLatchReports = false
    /** Diagnosis: per frame token (mod [LOG]): posted, report received, report handled (System.nanoTime()). */
    const val LOG = 1024
    val postedAt = java.util.concurrent.atomic.AtomicLongArray(LOG)
    val reportedAt = java.util.concurrent.atomic.AtomicLongArray(LOG)
    val handledAt = java.util.concurrent.atomic.AtomicLongArray(LOG)
}
