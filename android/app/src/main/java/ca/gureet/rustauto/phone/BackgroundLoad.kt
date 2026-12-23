package ca.gureet.rustauto.phone

import java.util.concurrent.ExecutorService

/**
 * Loads things on [worker] and hands them over on the main thread, until
 * [close]. A load can finish after the session has ended; its result is
 * dropped, because using it could ask for another load from a worker that
 * has shut down, which closes the app.
 *
 * Pure Kotlin, unit tested on the JVM. Main thread only.
 */
internal class BackgroundLoad(
    private val worker: ExecutorService,
    /** Runs something on the main thread. */
    private val onMain: (() -> Unit) -> Unit,
) {
    private var closed = false

    /** Runs [load] on [worker], then [use] with its result on the main thread. Does nothing once closed. */
    fun <T> run(load: () -> T, use: (T) -> Unit) {
        if (closed) return
        worker.execute {
            val loaded = load()
            onMain { if (!closed) use(loaded) }
        }
    }

    fun close() {
        closed = true
        worker.shutdownNow()
    }
}
