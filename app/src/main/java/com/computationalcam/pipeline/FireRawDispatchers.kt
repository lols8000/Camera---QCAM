package com.computationalcam.pipeline

import android.os.Process
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/**
 * Strict 4-Lane Concurrency Architecture for MediaTek Helio G88 (2x A75 + 6x A55, 4 GB RAM):
 *
 *  - Lane 1 (Camera2 & ImageReader): Dedicated HandlerThreads at Process.THREAD_PRIORITY_URGENT_DISPLAY (-8).
 *    Only copies RAW_SENSOR buffers and closes Image immediately (zero JNI / zero disk I/O).
 *  - Lane 2 (diskIoLane): Dedicated single-threaded dispatcher at Process.THREAD_PRIORITY_BACKGROUND (+10)
 *    for cacheDir disk-spill, Bitmap.compress(JPEG, 95), MediaStore writes, and thumbnail decoding.
 *  - Lane 3 (nativeLane): Dedicated single-threaded dispatcher at Process.THREAD_PRIORITY_BACKGROUND (+10)
 *    driving the persistent C++20 WorkerPool (4 workers at nice +8), guaranteeing maxConcurrentNativeJobs = 1.
 *  - Lane 4 (UI / Main Thread): Never blocked by capture, native work, or flash I/O.
 */
object FireRawDispatchers {

    const val CAMERA_THREAD_PRIORITY: Int = Process.THREAD_PRIORITY_URGENT_DISPLAY

    val diskIoLane: CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "FireRAW-DiskIoLane").apply {
            isDaemon = true
        }
    }.asCoroutineDispatcher()

    val nativeLane: CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }, "FireRAW-NativeLane").apply {
            isDaemon = true
        }
    }.asCoroutineDispatcher()
}
