package com.looker.droidify.utility

import java.io.InputStream

fun InputStream.getProgress(
    minIntervalNanos: Long = DEFAULT_PROGRESS_INTERVAL_NANOS,
    callback: (Long) -> Unit,
): InputStream = ProgressInputStream(this, minIntervalNanos, callback)

private const val DEFAULT_PROGRESS_INTERVAL_NANOS = 100_000_000L

private class ProgressInputStream(
    private val inputStream: InputStream,
    private val minIntervalNanos: Long,
    private val callback: (Long) -> Unit,
) : InputStream() {
    private var count = 0L
    private var lastNotifyNanos = 0L
    private var lastNotifiedCount = -1L

    private fun maybeNotify(force: Boolean = false) {
        val now = System.nanoTime()
        if (force || now - lastNotifyNanos >= minIntervalNanos) {
            if (count != lastNotifiedCount) {
                lastNotifyNanos = now
                lastNotifiedCount = count
                callback(count)
            }
        }
    }

    override fun read(): Int {
        val result = inputStream.read()
        if (result >= 0) {
            count += 1L
            maybeNotify()
        } else {
            maybeNotify(force = true)
        }
        return result
    }

    override fun read(b: ByteArray): Int {
        val n = inputStream.read(b)
        if (n > 0) {
            count += n
            maybeNotify()
        } else if (n < 0) {
            maybeNotify(force = true)
        }
        return n
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = inputStream.read(b, off, len)
        if (n > 0) {
            count += n
            maybeNotify()
        } else if (n < 0) {
            maybeNotify(force = true)
        }
        return n
    }

    override fun skip(n: Long): Long {
        val skipped = inputStream.skip(n)
        if (skipped > 0) {
            count += skipped
            maybeNotify()
        }
        return skipped
    }

    override fun available(): Int {
        return inputStream.available()
    }

    override fun close() {
        maybeNotify(force = true)
        inputStream.close()
        super.close()
    }
}
