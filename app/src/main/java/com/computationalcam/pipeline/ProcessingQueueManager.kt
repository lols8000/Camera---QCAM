package com.computationalcam.pipeline

import android.net.Uri
import android.util.Log
import com.computationalcam.camera.BurstFormat
import com.computationalcam.camera.BurstSessionPayload
import com.computationalcam.camera.CaptureMode
import com.computationalcam.camera.ColorProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.ArrayDeque
import java.util.Locale

enum class JobStatus {
    QUEUED,
    PROCESSING,
    COMPLETED,
    FAILED
}

data class ProcessingJob(
    val sessionId: String,
    val createdAtMs: Long,
    val mode: CaptureMode,
    val format: BurstFormat,
    val frameCount: Int,
    val status: JobStatus,
    val colorProfile: ColorProfile = ColorProfile.NATURAL,
    val zoomRatio: Float = 1.0f,
    val progress: Float = 0f,
    val stageLabel: String = "Na fila",
    val savedFiles: List<String> = emptyList(),
    val primaryPreviewUri: Uri? = null,
    val errorMessage: String? = null
)

/**
 * Thread-safe sequential processing queue with strict memory safety for 4 GB RAM devices:
 * - Strictly 1 active native processing job at a time (maxConcurrentNativeJobs = 1).
 * - Hard cap of MAX_PENDING_JOBS = 3 (active + waiting) so rapid consecutive clicks never OOM.
 * - Automatic Disk-Spill into cacheDir/fireraw_spill/<sessionId>/: when a burst finishes capturing
 *   while another burst is already being processed, raw ByteArrays are written to temporary files
 *   and freed from RAM immediately, then streamed back one frame at a time when its turn arrives.
 */
object ProcessingQueueManager {

    private const val TAG = "FireRAW-Queue"
    private const val SPILL_ROOT_DIR = "fireraw_spill"
    private const val MAX_HISTORY_ITEMS = 12
    const val MAX_PENDING_JOBS = 3

    private val lock = Any()
    private val pendingPayloads = ArrayDeque<BurstSessionPayload>()
    private var activeSessionId: String? = null
    private val inFlightDiskIoIds = mutableSetOf<String>()

    private val _jobs = MutableStateFlow<List<ProcessingJob>>(emptyList())
    val jobs: StateFlow<List<ProcessingJob>> = _jobs.asStateFlow()

    fun activeOrPendingCount(): Int = synchronized(lock) {
        pendingPayloads.size + (if (activeSessionId != null) 1 else 0) + inFlightDiskIoIds.size
    }

    fun canAcceptMoreWork(): Boolean = activeOrPendingCount() < MAX_PENDING_JOBS

    /**
     * Enqueues a burst session. Returns null if the queue already holds MAX_PENDING_JOBS (3)
     * active/pending shots (releasing the rejected payload's buffers safely).
     * When cacheDir != null and another job is already active/queued, spills frame ByteArrays
     * to disk immediately to keep Java/Native heap bounded on 4 GB RAM devices.
     */
    fun enqueue(payload: BurstSessionPayload, cacheDir: File? = null): ProcessingJob? {
        val shouldSpillToDisk: Boolean
        synchronized(lock) {
            val inFlight = pendingPayloads.size + (if (activeSessionId != null) 1 else 0) + inFlightDiskIoIds.size
            if (inFlight >= MAX_PENDING_JOBS) {
                payload.frames.forEach { it.releaseBuffers() }
                return null
            }
            shouldSpillToDisk = (inFlight > 0) && (cacheDir != null)
        }

        payload.queuedColorProfile = payload.colorProfile
        payload.enqueuedAtMonotonicMs = System.nanoTime() / 1_000_000L
        if (shouldSpillToDisk && cacheDir != null) {
            spillPayloadFramesToDisk(payload, cacheDir)
        }

        val job = ProcessingJob(
            sessionId = payload.sessionId,
            createdAtMs = payload.createdAtMs,
            mode = payload.mode,
            format = payload.format,
            frameCount = payload.frames.size,
            status = JobStatus.QUEUED,
            colorProfile = payload.queuedColorProfile,
            zoomRatio = payload.zoomRatio,
            progress = 0.02f,
            stageLabel = if (shouldSpillToDisk) {
                "Na fila em disco (${payload.frames.size}f • ${payload.queuedColorProfile.shortLabel})"
            } else {
                "Na fila (${payload.frames.size}f • ${payload.queuedColorProfile.shortLabel})"
            }
        )

        synchronized(lock) {
            pendingPayloads.addLast(payload)
        }
        _jobs.update { current ->
            (listOf(job) + current).take(MAX_HISTORY_ITEMS)
        }
        return job
    }

    fun pollNextPayload(): BurstSessionPayload? {
        val next = synchronized(lock) {
            if (pendingPayloads.isEmpty()) {
                activeSessionId = null
                null
            } else {
                val polled = pendingPayloads.removeFirst()
                activeSessionId = polled.sessionId
                polled
            }
        } ?: return null

        // Restore/verify immutable colorProfileId from cacheDir spill metadata when spilled to disk
        next.spillDirPath?.let { dirPath ->
            val metaFile = File(dirPath, "job_meta.json")
            if (metaFile.exists()) {
                runCatching {
                    val text = metaFile.readText(Charsets.UTF_8)
                    val match = Regex("\"colorProfileId\"\\s*:\\s*(-?\\d+)").find(text)
                    val code = match?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (code != null) {
                        next.queuedColorProfile = ColorProfile.fromCode(code)
                    }
                }
            }
        }
        return next
    }

    /**
     * Transitions a session from the Native C++ lane to the dedicated Disk I/O lane
     * so the Native lane can immediately begin processing the next queued photo while
     * still counting this session toward MAX_PENDING_JOBS until MediaStore persistence finishes.
     */
    fun markHandedToDiskIo(sessionId: String) {
        synchronized(lock) {
            if (activeSessionId == sessionId) {
                activeSessionId = null
            }
            inFlightDiskIoIds.add(sessionId)
        }
    }

    fun markWorkerIdle(sessionId: String) {
        synchronized(lock) {
            if (activeSessionId == sessionId) {
                activeSessionId = null
            }
            inFlightDiskIoIds.remove(sessionId)
        }
    }

    fun hasPendingWork(): Boolean = synchronized(lock) {
        pendingPayloads.isNotEmpty()
    }

    fun markProcessing(sessionId: String, progress: Float, stageLabel: String) {
        updateJob(sessionId) {
            it.copy(
                status = JobStatus.PROCESSING,
                progress = progress.coerceIn(0f, 1f),
                stageLabel = stageLabel
            )
        }
    }

    fun markCompleted(sessionId: String, result: SavedBurstResult) {
        markWorkerIdle(sessionId)
        val summary = buildString {
            if (result.dngCount > 0) append("${result.dngCount} DNG")
            if (result.jpegCount > 0) {
                if (isNotEmpty()) append(" + ")
                append("${result.jpegCount} JPG")
            }
            if (result.jsonSaved) {
                if (isNotEmpty()) append(" + ")
                append("JSON")
            }
        }.ifEmpty { "Salvo" }

        updateJob(sessionId) {
            it.copy(
                status = JobStatus.COMPLETED,
                progress = 1f,
                stageLabel = summary,
                savedFiles = result.savedFileNames,
                primaryPreviewUri = result.primaryPreviewUri
            )
        }
    }

    fun markFailed(sessionId: String, error: String) {
        markWorkerIdle(sessionId)
        updateJob(sessionId) {
            it.copy(
                status = JobStatus.FAILED,
                progress = 1f,
                stageLabel = "Erro ao salvar",
                errorMessage = error
            )
        }
    }

    fun deleteSpillDir(payload: BurstSessionPayload) {
        val dirPath = payload.spillDirPath ?: return
        payload.spillDirPath = null
        runCatching {
            File(dirPath).deleteRecursively()
        }
    }

    fun cleanupOrphanedSpillDirs(cacheDir: File?) {
        val root = cacheDir?.let { File(it, SPILL_ROOT_DIR) } ?: return
        if (!root.exists()) return
        val activeIds = synchronized(lock) {
            buildSet {
                activeSessionId?.let { add(it) }
                inFlightDiskIoIds.forEach { add(it) }
                pendingPayloads.forEach { add(it.sessionId) }
            }
        }
        root.listFiles()?.forEach { child ->
            if (child.name !in activeIds) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    fun clearForTesting() {
        synchronized(lock) {
            pendingPayloads.clear()
            activeSessionId = null
            inFlightDiskIoIds.clear()
        }
        _jobs.value = emptyList()
    }

    private fun spillPayloadFramesToDisk(payload: BurstSessionPayload, cacheDir: File) {
        val sessionDir = File(File(cacheDir, SPILL_ROOT_DIR), payload.sessionId)
        try {
            if (!sessionDir.exists()) sessionDir.mkdirs()
            payload.spillDirPath = sessionDir.absolutePath
            var spilledBytes = 0L

            payload.frames.forEach { frame ->
                frame.primaryBuffer?.let { bytes ->
                    // Score deferred sharpness while bytes are still in RAM so we never read spill files twice
                    if (frame.sharpnessScore < 0.0) {
                        frame.sharpnessScore = when (frame.format) {
                            BurstFormat.RAW_SENSOR -> NativePipelineBridge.computeRawSharpness(
                                rawBytes = bytes,
                                width = frame.width,
                                height = frame.height,
                                rowStrideBytes = frame.rowStrideBytes,
                                cfaArrangement = payload.lensInfo.cfaArrangement
                            )
                            BurstFormat.YUV_420_888 -> NativePipelineBridge.computeLumaSharpness(
                                yBytes = bytes,
                                width = frame.width,
                                height = frame.height,
                                rowStrideBytes = frame.rowStrideBytes
                            )
                            BurstFormat.JPEG -> bytes.size.toDouble()
                        }
                    }
                    val file = File(sessionDir, "f_${frame.index}_p.bin")
                    file.writeBytes(bytes)
                    frame.spillPrimaryPath = file.absolutePath
                    frame.primaryBuffer = null
                    spilledBytes += bytes.size
                }
                frame.uPlane?.let { bytes ->
                    val file = File(sessionDir, "f_${frame.index}_u.bin")
                    file.writeBytes(bytes)
                    frame.spillUPath = file.absolutePath
                    frame.uPlane = null
                    spilledBytes += bytes.size
                }
                frame.vPlane?.let { bytes ->
                    val file = File(sessionDir, "f_${frame.index}_v.bin")
                    file.writeBytes(bytes)
                    frame.spillVPath = file.absolutePath
                    frame.vPlane = null
                    spilledBytes += bytes.size
                }
            }

            // Persist immutable job snapshot metadata alongside spilled frame binaries
            val metaJson = String.format(
                Locale.US,
                "{\"sessionId\":\"%s\",\"colorProfileId\":%d,\"colorProfileName\":\"%s\",\"zoomRatio\":%.3f,\"mode\":\"%s\"}",
                payload.sessionId,
                payload.colorProfile.code,
                payload.colorProfile.name,
                payload.zoomRatio,
                payload.mode.name
            )
            File(sessionDir, "job_meta.json").writeText(metaJson, Charsets.UTF_8)

            runCatching {
                Log.i(
                    TAG,
                    "DiskSpill sessão #${payload.sessionId}: ${spilledBytes / (1024 * 1024)} MB movidos para cacheDir " +
                        "(colorProfile=${payload.colorProfile.name}[${payload.colorProfile.code}], zoom=${payload.zoomRatio}x)"
                )
            }
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "DiskSpill falhou (mantendo em RAM): ${t.message}") }
        }
    }

    private fun updateJob(sessionId: String, transform: (ProcessingJob) -> ProcessingJob) {
        _jobs.update { list ->
            list.map { job -> if (job.sessionId == sessionId) transform(job) else job }
        }
    }
}
