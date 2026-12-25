package com.bunch.global.job

/** Internal signal published inside a transaction when an immediate job is newly enqueued. */
data class AsyncJobEnqueuedEvent(val jobType: String)
