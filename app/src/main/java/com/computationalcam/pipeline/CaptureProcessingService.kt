package com.computationalcam.pipeline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

/**
 * Foreground Service (dataSync) orchestrating strict 4-lane concurrency:
 *  - Lane 3 (FireRawDispatchers.nativeLane): strictly 1 active C++ native job at a time
 *    (maxConcurrentNativeJobs = 1 via sequentialNativeMutex + single-threaded dispatcher).
 *  - Lane 2 (FireRawDispatchers.diskIoLane): dedicated single-threaded low-priority Disk I/O lane
 *    handling Bitmap.compress(JPEG, 95) + MediaStore + JSON persistence without stalling the Native lane.
 *  - Bounded in-flight Bitmap handoff (Semaphore(1)) guarantees 4 GB RAM safety on Redmi 12 while
 *    overlapping Photo N's flash write with Photo N+1's C++ burst alignment/merge!
 */
class CaptureProcessingService : Service() {

    companion object {
        private const val TAG = "FireRAW-Service"
        private const val CHANNEL_ID = "fireraw_capture_processing"
        private const val ERROR_CHANNEL_ID = "fireraw_capture_errors"
        private const val NOTIFICATION_ID = 4101
        private const val ERROR_NOTIFICATION_ID = 4102

        // Global mutex guarantees strictly 1 concurrent native burst job across service & fallback
        private val sequentialNativeMutex = Mutex()
        // Bounds in-flight completed full-res Bitmaps waiting for eMMC Disk I/O to 1 (4 GB RAM safety)
        private val diskIoHandoffSemaphore = Semaphore(1)

        private val fallbackNativeScope = CoroutineScope(SupervisorJob() + FireRawDispatchers.nativeLane)
        private val sharedDiskIoScope = CoroutineScope(SupervisorJob() + FireRawDispatchers.diskIoLane)
        private var fallbackJob: Job? = null
        @Volatile
        private var lastDiskIoJob: Job? = null

        fun startForQueuedWork(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CaptureProcessingService::class.java)
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "startForegroundService indisponível (${t.javaClass.simpleName}: ${t.message}); usando worker nativo sequencial de contingência."
                )
                launchFallbackWorker(appCtx)
            }
        }

        private fun launchFallbackWorker(appContext: Context) {
            if (fallbackJob?.isActive == true) return
            fallbackJob = fallbackNativeScope.launch {
                val saver = MediaStoreSaver(appContext)
                val mainHandler = Handler(Looper.getMainLooper())
                while (true) {
                    val payload = ProcessingQueueManager.pollNextPayload() ?: run {
                        lastDiskIoJob?.join()
                        ProcessingQueueManager.pollNextPayload()
                    } ?: break
                    val tQueueWaitMs = if (payload.enqueuedAtMonotonicMs > 0L) {
                        ((System.nanoTime() / 1_000_000L) - payload.enqueuedAtMonotonicMs).coerceAtLeast(0L)
                    } else {
                        0L
                    }
                    var prepared: PreparedBurstArtifacts? = null
                    sequentialNativeMutex.withLock {
                        try {
                            ProcessingQueueManager.markProcessing(
                                sessionId = payload.sessionId,
                                progress = 0.06f,
                                stageLabel = "Processando ${payload.mode.label} (${payload.frames.size}f)..."
                            )
                            prepared = saver.processNativeStage(payload, tQueueWaitMs) { progress, label ->
                                ProcessingQueueManager.markProcessing(payload.sessionId, progress, label)
                            }
                        } catch (t: Throwable) {
                            val errDetail = "${t.javaClass.simpleName}: ${t.message ?: "Erro desconhecido"}"
                            Log.e(TAG, "Erro no worker fallback #${payload.sessionId}: $errDetail", t)
                            ProcessingQueueManager.markFailed(payload.sessionId, errDetail)
                            payload.frames.forEach { it.releaseBuffers() }
                            ProcessingQueueManager.deleteSpillDir(payload)
                            mainHandler.post {
                                runCatching {
                                    Toast.makeText(
                                        appContext,
                                        "Falha ao processar ${payload.mode.label}: ${t.message ?: t.javaClass.simpleName}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }

                    val artifacts = prepared ?: continue
                    diskIoHandoffSemaphore.acquire()
                    ProcessingQueueManager.markHandedToDiskIo(payload.sessionId)
                    lastDiskIoJob = sharedDiskIoScope.launch {
                        try {
                            val result = saver.persistArtifactsOnDiskIoLane(artifacts) { progress, label ->
                                ProcessingQueueManager.markProcessing(payload.sessionId, progress, label)
                            }
                            ProcessingQueueManager.markCompleted(payload.sessionId, result)
                        } catch (t: Throwable) {
                            val errDetail = "${t.javaClass.simpleName}: ${t.message ?: "Erro ao gravar JPEG"}"
                            Log.e(TAG, "Erro DiskIoLane fallback #${payload.sessionId}: $errDetail", t)
                            ProcessingQueueManager.markFailed(payload.sessionId, errDetail)
                            mainHandler.post {
                                runCatching {
                                    Toast.makeText(
                                        appContext,
                                        "Falha ao salvar ${payload.mode.label}: ${t.message ?: t.javaClass.simpleName}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        } finally {
                            artifacts.recycleBitmaps()
                            payload.frames.forEach { it.releaseBuffers() }
                            ProcessingQueueManager.deleteSpillDir(payload)
                            diskIoHandoffSemaphore.release()
                        }
                    }
                }
            }
        }
    }

    private val nativeServiceScope = CoroutineScope(SupervisorJob() + FireRawDispatchers.nativeLane)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerJob: Job? = null
    private lateinit var saver: MediaStoreSaver

    override fun onCreate() {
        super.onCreate()
        saver = MediaStoreSaver(applicationContext)
        ensureNotificationChannels()
        sharedDiskIoScope.launch {
            ProcessingQueueManager.cleanupOrphanedSpillDirs(applicationContext.cacheDir)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("Processando rajada em segundo plano...", 0, indeterminate = true)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground falhou no Android 15+: ${t.message}; drenando fila via fallback nativo.")
            launchFallbackWorker(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        launchDrainLoop()
        return START_NOT_STICKY
    }

    private fun launchDrainLoop() {
        if (workerJob?.isActive == true) return
        workerJob = nativeServiceScope.launch {
            while (true) {
                val payload = ProcessingQueueManager.pollNextPayload() ?: run {
                    // Wait for any in-flight MediaStore write, then re-poll in case a new burst
                    // was enqueued while DiskIoLane was finishing.
                    lastDiskIoJob?.join()
                    ProcessingQueueManager.pollNextPayload()
                } ?: break
                val tQueueWaitMs = if (payload.enqueuedAtMonotonicMs > 0L) {
                    ((System.nanoTime() / 1_000_000L) - payload.enqueuedAtMonotonicMs).coerceAtLeast(0L)
                } else {
                    0L
                }

                var prepared: PreparedBurstArtifacts? = null
                sequentialNativeMutex.withLock {
                    try {
                        ProcessingQueueManager.markProcessing(
                            sessionId = payload.sessionId,
                            progress = 0.06f,
                            stageLabel = "Preparando ${payload.frames.size} frames (${payload.mode.label})..."
                        )
                        updateNotification(
                            "Processando ${payload.mode.label} (#${payload.sessionId})...",
                            8,
                            indeterminate = false
                        )

                        prepared = saver.processNativeStage(payload, tQueueWaitMs) { progress, label ->
                            ProcessingQueueManager.markProcessing(payload.sessionId, progress, label)
                            updateNotification(label, (progress * 100).toInt(), indeterminate = false)
                        }
                    } catch (t: Throwable) {
                        val errDetail = "${t.javaClass.simpleName}: ${t.message ?: "Erro desconhecido no processamento"}"
                        Log.e(
                            TAG,
                            "ERRO CRÍTICO na raia nativa sessão #${payload.sessionId} " +
                                "(mode=${payload.mode}, frames=${payload.frames.size}): $errDetail",
                            t
                        )
                        ProcessingQueueManager.markFailed(payload.sessionId, errDetail)
                        payload.frames.forEach { it.releaseBuffers() }
                        ProcessingQueueManager.deleteSpillDir(payload)
                        postErrorNotification(payload.mode.label, errDetail)
                        showErrorToast("Falha ao processar ${payload.mode.label}: ${t.message ?: t.javaClass.simpleName}")
                    }
                }

                val artifacts = prepared ?: continue

                // Hand off Bitmap encoding & MediaStore persistence to Lane 2 (FireRAW-DiskIoLane)
                // so Lane 3 can immediately advance to the next queued burst if any!
                diskIoHandoffSemaphore.acquire()
                ProcessingQueueManager.markHandedToDiskIo(payload.sessionId)
                lastDiskIoJob = sharedDiskIoScope.launch {
                    try {
                        val result = saver.persistArtifactsOnDiskIoLane(artifacts) { progress, label ->
                            ProcessingQueueManager.markProcessing(payload.sessionId, progress, label)
                            updateNotification(label, (progress * 100).toInt(), indeterminate = false)
                        }
                        ProcessingQueueManager.markCompleted(payload.sessionId, result)
                    } catch (t: Throwable) {
                        val errDetail = "${t.javaClass.simpleName}: ${t.message ?: "Erro ao salvar no MediaStore"}"
                        Log.e(
                            TAG,
                            "ERRO CRÍTICO na raia DiskIoLane sessão #${payload.sessionId}: $errDetail",
                            t
                        )
                        ProcessingQueueManager.markFailed(payload.sessionId, errDetail)
                        postErrorNotification(payload.mode.label, errDetail)
                        showErrorToast("Falha ao salvar ${payload.mode.label}: ${t.message ?: t.javaClass.simpleName}")
                    } finally {
                        artifacts.recycleBitmaps()
                        payload.frames.forEach { it.releaseBuffers() }
                        ProcessingQueueManager.deleteSpillDir(payload)
                        diskIoHandoffSemaphore.release()
                    }
                }
            }

            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    private fun ensureNotificationChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val processingChannel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_processing),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_processing_desc)
            setShowBadge(false)
        }
        val errorChannel = NotificationChannel(
            ERROR_CHANNEL_ID,
            "Erros de Processamento FireRAW",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Alertas caso alguma etapa da fusão ou salvamento JPEG falhe"
        }
        manager.createNotificationChannel(processingChannel)
        manager.createNotificationChannel(errorChannel)
    }

    private fun buildNotification(text: String, progressPercent: Int, indeterminate: Boolean): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, progressPercent.coerceIn(0, 100), indeterminate)
            .build()
    }

    private fun updateNotification(text: String, progressPercent: Int, indeterminate: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text, progressPercent, indeterminate))
    }

    private fun postErrorNotification(modeLabel: String, errorDetail: String) {
        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(this, ERROR_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("${getString(R.string.app_name)}: Erro em $modeLabel")
                .setContentText(errorDetail)
                .setStyle(NotificationCompat.BigTextStyle().bigText(errorDetail))
                .setAutoCancel(true)
                .build()
            manager.notify(ERROR_NOTIFICATION_ID, notif)
        }.onFailure {
            Log.e(TAG, "Falha ao exibir notificação de erro: ${it.message}", it)
        }
    }

    private fun showErrorToast(message: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        nativeServiceScope.cancel()
        super.onDestroy()
    }
}
