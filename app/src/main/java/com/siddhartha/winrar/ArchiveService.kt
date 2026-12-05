package com.siddhartha.winrar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

data class TaskProgressState(
    val isRunning: Boolean = false,
    val statusText: String = "",
    val progress: Int = 0,
    val finishedMessage: String? = null
)

class ArchiveService : Service() {

    companion object {
        const val CHANNEL_ID = "sidd_winrar_tasks_channel"
        const val NOTIF_ID = 1001

        const val ACTION_EXTRACT = "ACTION_EXTRACT"
        const val ACTION_SPLIT = "ACTION_SPLIT"
        const val ACTION_MERGE = "ACTION_MERGE"
        const val ACTION_STOP = "ACTION_STOP"

        const val EXTRA_PATHS = "EXTRA_PATHS"
        const val EXTRA_DEST_DIR = "EXTRA_DEST_DIR"
        const val EXTRA_DELETE_SOURCE = "EXTRA_DELETE_SOURCE"
        const val EXTRA_SINGLE_FOLDER = "EXTRA_SINGLE_FOLDER"
        const val EXTRA_SPLIT_RAW = "EXTRA_SPLIT_RAW"

        private val _state = MutableStateFlow(TaskProgressState())
        val state: StateFlow<TaskProgressState> = _state
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null

    @Volatile
    private var cancelledFlag = false

    private var lastNotifTimeMs = 0L
    private var lastNotifProgress = -1

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY

        if (action == ACTION_STOP) {
            cancelledFlag = true
            currentJob?.cancel()
            _state.value = TaskProgressState(
                isRunning = false,
                finishedMessage = "Operación detenida por el usuario"
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val paths = intent.getStringArrayListExtra(EXTRA_PATHS) ?: return START_NOT_STICKY
        val destDirPath = intent.getStringExtra(EXTRA_DEST_DIR) ?: ""
        val deleteSource = intent.getBooleanExtra(EXTRA_DELETE_SOURCE, false)
        val singleFolder = intent.getBooleanExtra(EXTRA_SINGLE_FOLDER, false)
        val splitRaw = intent.getStringExtra(EXTRA_SPLIT_RAW) ?: "1G"

        cancelledFlag = false
        lastNotifTimeMs = 0L
        lastNotifProgress = -1
        startForeground(NOTIF_ID, buildNotification("Iniciando tarea...", 0))

        currentJob?.cancel()
        currentJob = serviceScope.launch {
            var okCount = 0
            var failCount = 0
            val errors = mutableListOf<String>()
            val total = paths.size

            for ((index, path) in paths.withIndex()) {
                if (cancelledFlag) break
                val file = File(path)
                val prefix = "[${index + 1}/$total]"

                when (action) {
                    ACTION_EXTRACT -> {
                        val destBase = if (destDirPath.isNotBlank()) {
                            File(destDirPath)
                        } else {
                            file.parentFile ?: File("/storage/emulated/0")
                        }

                        updateProgress("$prefix Extrayendo ${file.name}", 0, forceNotification = true)

                        try {
                            val result = ArchiveExtractor.extractFiles(
                                files = listOf(file),
                                destRoot = destBase,
                                singleFolderMode = singleFolder,
                                isCancelled = { cancelledFlag }
                            ) { currentName, pct ->
                                updateProgress("$prefix Extrayendo $currentName ($pct%)", pct)
                            }

                            if (!cancelledFlag && result.okCount > 0 && result.errorCount == 0) {
                                okCount++
                                if (deleteSource && file.exists()) {
                                    file.delete()
                                }
                            } else if (!cancelledFlag) {
                                failCount++
                                result.errors.firstOrNull()?.let { errors.add(it) }
                            }
                        } catch (e: Exception) {
                            if (!cancelledFlag) {
                                failCount++
                                errors.add("${file.name}: ${e.localizedMessage ?: "error al extraer"}")
                            }
                        }
                    }

                    ACTION_SPLIT -> {
                        val baseDir = file.parentFile ?: File("/storage/emulated/0")
                        val chunkBytes = FileEngine.parseSplitBytes(splitRaw)
                        val tag = FileEngine.formatSizeTag(splitRaw)
                        updateProgress("$prefix Partiendo ${file.name}", 0, forceNotification = true)
                        val success = try {
                            FileEngine.splitFile(
                                sourceFile = file,
                                baseDir = baseDir,
                                chunkSizeBytes = chunkBytes,
                                sizeTag = tag,
                                rawCommand = splitRaw,
                                isCancelled = { cancelledFlag },
                                onProgress = { pct -> updateProgress("$prefix Partiendo ${file.name}", pct) }
                            )
                        } catch (e: Exception) {
                            false
                        }
                        if (success) okCount++ else failCount++
                    }

                    ACTION_MERGE -> {
                        updateProgress("$prefix Uniendo ${file.name}", 0, forceNotification = true)
                        val success = try {
                            FileEngine.mergeParts(
                                firstPartFile = file,
                                deletePartsAfter = deleteSource,
                                isCancelled = { cancelledFlag },
                                onProgress = { pct -> updateProgress("$prefix Uniendo ${file.name}", pct) }
                            )
                        } catch (e: Exception) {
                            false
                        }
                        if (success) okCount++ else failCount++
                    }
                }
            }

            val summary = if (cancelledFlag) {
                "Proceso detenido"
            } else if (failCount == 0) {
                "Completado ($okCount/$total)"
            } else {
                val detail = errors.firstOrNull()?.let { "\n$it" } ?: ""
                "Finalizado: $okCount OK, $failCount con error$detail"
            }

            _state.value = TaskProgressState(
                isRunning = false,
                statusText = summary,
                progress = 100,
                finishedMessage = summary
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun updateProgress(status: String, progress: Int, forceNotification: Boolean = false) {
        val clamped = progress.coerceIn(0, 100)
        _state.value = TaskProgressState(
            isRunning = true,
            statusText = status,
            progress = clamped
        )

        val now = System.currentTimeMillis()
        val progressChanged = clamped != lastNotifProgress
        val enoughTimePassed = (now - lastNotifTimeMs) >= 250L

        if (forceNotification || (progressChanged && enoughTimePassed) || clamped == 100) {
            lastNotifTimeMs = now
            lastNotifProgress = clamped
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIF_ID, buildNotification(status, clamped))
        }
    }

    private fun buildNotification(text: String, progress: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ArchiveService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, false)
            .addAction(android.R.drawable.ic_delete, getString(R.string.btn_stop), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Tareas de ${getString(R.string.app_name)}",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
