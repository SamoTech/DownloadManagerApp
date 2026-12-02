package com.example.downloadmanager.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.example.downloadmanager.R
import com.example.downloadmanager.activity.MainActivity
import com.example.downloadmanager.extraction.BrowserSessionBridge
import com.example.downloadmanager.extraction.UnifiedExtractionRouter
import com.example.downloadmanager.extraction.UrlNormalizer
import com.example.downloadmanager.manager.DownloadManager
import com.example.downloadmanager.manager.MusicDownloadManager
import com.example.downloadmanager.manager.TorrentDownloadManager
import com.example.downloadmanager.manager.VideoDownloadManager
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import com.example.downloadmanager.model.DownloadDatabase
import com.example.downloadmanager.model.DownloadItem
import com.example.downloadmanager.model.DownloadRepository
import com.example.downloadmanager.model.DownloadStatus
import com.example.downloadmanager.model.DownloadType
import com.example.downloadmanager.utils.DownloadRecoveryWorker
import com.example.downloadmanager.utils.DownloadStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class DownloadService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val publicationMutex = Mutex()
    private lateinit var repository: DownloadRepository
    private lateinit var notificationManager: NotificationManager
    private lateinit var prefs: SharedPreferences
    private lateinit var connectivityManager: ConnectivityManager

    lateinit var downloadManager: DownloadManager
        private set
    lateinit var torrentDownloadManager: TorrentDownloadManager
        private set
    lateinit var musicDownloadManager: MusicDownloadManager
        private set
    lateinit var videoDownloadManager: VideoDownloadManager
        private set

    private val activeDownloadIds = ConcurrentHashMap.newKeySet<Long>()
    private val queueMutex = Mutex()
    @Volatile
    private var isInForeground = false
    private var transferWakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val TAG = "DownloadService"
        const val CHANNEL_ID = "download_channel"
        const val COMPLETE_CHANNEL_ID = "download_complete_channel"
        const val FOREGROUND_NOTIFICATION_ID = 1
        const val MAX_AUTO_RETRIES = 3

        const val ACTION_START_DOWNLOAD = "com.example.downloadmanager.START_DOWNLOAD"
        const val ACTION_PAUSE_DOWNLOAD = "com.example.downloadmanager.PAUSE_DOWNLOAD"
        const val ACTION_RESUME_DOWNLOAD = "com.example.downloadmanager.RESUME_DOWNLOAD"
        const val ACTION_CANCEL_DOWNLOAD = "com.example.downloadmanager.CANCEL_DOWNLOAD"
        const val ACTION_RETRY_DOWNLOAD = "com.example.downloadmanager.RETRY_DOWNLOAD"
        const val ACTION_PROCESS_QUEUE = "com.example.downloadmanager.PROCESS_QUEUE"
        const val ACTION_START_SEEDING = "com.example.downloadmanager.START_SEEDING"
        const val ACTION_STOP_SEEDING = "com.example.downloadmanager.STOP_SEEDING"

        const val EXTRA_DOWNLOAD_ID = "extra_download_id"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_FILENAME = "extra_filename"
        const val EXTRA_SAVE_PATH = "extra_save_path"
        const val EXTRA_DOWNLOAD_TYPE = "extra_download_type"

        private val runningInProcessIds = ConcurrentHashMap.newKeySet<Long>()

        fun isDownloadActivelyRunning(id: Long): Boolean {
            return runningInProcessIds.contains(id)
        }

        internal fun markDownloadRunningForTest(id: Long, running: Boolean) {
            if (running) {
                runningInProcessIds.add(id)
            } else {
                runningInProcessIds.remove(id)
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            serviceScope.launch {
                enforceNetworkPolicyAndProcessQueue()
            }
        }

        override fun onLost(network: Network) {
            serviceScope.launch {
                enforceNetworkPolicyAndProcessQueue()
            }
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            serviceScope.launch { enforceNetworkPolicyAndProcessQueue() }
        }
    }

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "use_mobile_data" || key == "max_concurrent_downloads" || key == "auto_resume_failed" || key == DownloadRecoveryWorker.CHARGING_ONLY_KEY) {
            serviceScope.launch {
                enforceNetworkPolicyAndProcessQueue()
            }
        } else if (key == "enable_seeding" && !prefs.getBoolean("enable_seeding", true)) {
            serviceScope.launch {
                torrentDownloadManager.shutdownSeeding()
                demoteForegroundIfIdle()
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): DownloadService = this@DownloadService
    }

    override fun onCreate() {
        super.onCreate()
        val database = DownloadDatabase.getDatabase(application)
        repository = DownloadRepository(database.downloadDao())
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        downloadManager = DownloadManager(application, repository)
        torrentDownloadManager = TorrentDownloadManager(application, repository)
        musicDownloadManager = MusicDownloadManager(application, repository)
        videoDownloadManager = VideoDownloadManager(application, repository)

        createNotificationChannels()

        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
        ContextCompat.registerReceiver(this, powerReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)

        // Recover any leftover DOWNLOADING rows from previous process death into QUEUED
        serviceScope.launch {
            recoverInterruptedDownloadsOnStart()
            processQueue()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let {
            val downloadId = it.getLongExtra(EXTRA_DOWNLOAD_ID, -1L)
            when (it.action) {
                ACTION_START_DOWNLOAD -> {
                    if (downloadId != -1L) {
                        serviceScope.launch {
                            val existing = repository.getDownloadById(downloadId)
                            if (existing != null && existing.status != DownloadStatus.QUEUED && existing.status != DownloadStatus.DOWNLOADING) {
                                repository.updateStatus(downloadId, DownloadStatus.QUEUED, null)
                            }
                            processQueue()
                        }
                    } else {
                        val url = it.getStringExtra(EXTRA_URL) ?: return@let
                        val filename = it.getStringExtra(EXTRA_FILENAME) ?: downloadManager.getFilenameFromUrl(url)
                        val savePath = it.getStringExtra(EXTRA_SAVE_PATH) ?: downloadManager.getDefaultDownloadPath()
                        val typeStr = it.getStringExtra(EXTRA_DOWNLOAD_TYPE)
                        val downloadType = if (!typeStr.isNullOrBlank()) {
                            runCatching { DownloadType.valueOf(typeStr) }.getOrDefault(DownloadType.DIRECT)
                        } else {
                            @Suppress("DEPRECATION")
                            (it.getSerializableExtra(EXTRA_DOWNLOAD_TYPE) as? DownloadType) ?: DownloadType.DIRECT
                        }
                        val item = DownloadItem(
                            url = url,
                            filename = filename,
                            savePath = savePath,
                            downloadType = downloadType,
                            status = DownloadStatus.QUEUED,
                            magnetUri = if (url.startsWith("magnet:", ignoreCase = true)) url else null
                        )
                        startNewDownload(item)
                    }
                }
                ACTION_PAUSE_DOWNLOAD -> if (downloadId != -1L) pauseDownload(downloadId)
                ACTION_RESUME_DOWNLOAD -> if (downloadId != -1L) resumeDownload(downloadId)
                ACTION_CANCEL_DOWNLOAD -> if (downloadId != -1L) cancelDownload(downloadId)
                ACTION_RETRY_DOWNLOAD -> if (downloadId != -1L) retryDownload(downloadId)
                ACTION_START_SEEDING -> if (downloadId != -1L) startSeeding(downloadId)
                ACTION_STOP_SEEDING -> if (downloadId != -1L) stopSeeding(downloadId)
                ACTION_PROCESS_QUEUE -> serviceScope.launch { processQueue() }
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached (fgsType=$fgsType). Safely deferring active transfers.")
        serviceScope.launch {
            val idsToDefer = activeDownloadIds.toList()
            for (id in idsToDefer) {
                val item = repository.getDownloadById(id)
                stopManagerForDownload(id, item?.downloadType)
                repository.updateStatus(
                    id = id,
                    status = DownloadStatus.QUEUED,
                    error = "Deferred by system background limit — queued for resume"
                )
            }
            DownloadRecoveryWorker.enqueueRecovery(this@DownloadService)
            demoteForegroundIfIdle()
            stopSelf(startId)
        }
    }

    private suspend fun recoverInterruptedDownloadsOnStart() {
        val allItems = repository.getAllDownloadsList()
        for (item in allItems) {
            if (item.status == DownloadStatus.DOWNLOADING &&
                !activeDownloadIds.contains(item.id) &&
                !isDownloadActivelyRunning(item.id)
            ) {
                repository.updateStatus(
                    id = item.id,
                    status = DownloadStatus.QUEUED,
                    error = "Queued for resume"
                )
            }
        }
    }

    private fun getMaxConcurrentDownloads(): Int {
        val rawValue = try {
            prefs.getInt("max_concurrent_downloads", 3)
        } catch (_: ClassCastException) {
            prefs.getString("max_concurrent_downloads", "3")?.toIntOrNull() ?: 3
        }
        return rawValue.coerceIn(1, 10)
    }

    private fun isMobileDataAllowed(): Boolean {
        return prefs.getBoolean("use_mobile_data", true)
    }

    private fun isAutoResumeEnabled(): Boolean {
        return prefs.getBoolean("auto_resume_failed", true)
    }

    private enum class NetworkEligibility {
        ELIGIBLE,
        NO_NETWORK,
        WAITING_FOR_WIFI,
        WAITING_FOR_CHARGE;

        fun message(context: Context): String = context.getString(when (this) {
            WAITING_FOR_WIFI -> R.string.download_waiting_for_wifi
            WAITING_FOR_CHARGE -> R.string.download_waiting_for_charge
            else -> R.string.download_waiting_for_network
        })
    }

    private fun checkNetworkEligibility(): NetworkEligibility {
        if (prefs.getBoolean(DownloadRecoveryWorker.CHARGING_ONLY_KEY, false)) {
            val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if ((battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) == 0) {
                return NetworkEligibility.WAITING_FOR_CHARGE
            }
        }
        return try {
            val activeNetwork = connectivityManager.activeNetwork ?: return NetworkEligibility.NO_NETWORK
            val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
                ?: return NetworkEligibility.NO_NETWORK
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return NetworkEligibility.NO_NETWORK
            }
            val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!isMobileDataAllowed() && !isUnmetered) {
                NetworkEligibility.WAITING_FOR_WIFI
            } else {
                NetworkEligibility.ELIGIBLE
            }
        } catch (e: Exception) {
            NetworkEligibility.ELIGIBLE
        }
    }

    private suspend fun enforceNetworkPolicyAndProcessQueue() {
        val eligibility = checkNetworkEligibility()
        if (eligibility != NetworkEligibility.ELIGIBLE && activeDownloadIds.isNotEmpty()) {
            val runningIds = activeDownloadIds.toList()
            for (id in runningIds) {
                val item = repository.getDownloadById(id)
                if (item?.status != DownloadStatus.DOWNLOADING) continue
                stopManagerForDownload(id, item.downloadType)
                if (repository.getDownloadById(id)?.status == DownloadStatus.DOWNLOADING) {
                    repository.updateStatus(id, DownloadStatus.QUEUED, eligibility.message(this))
                }
            }
            DownloadRecoveryWorker.enqueueRecovery(this)
            demoteForegroundIfIdle()
            return
        }
        processQueue()
    }

    private fun ensureForegroundStarted() {
        acquireTransferWakeLock()
        if (isInForeground) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    createForegroundNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(FOREGROUND_NOTIFICATION_ID, createForegroundNotification())
            }
            isInForeground = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not promote service to foreground: ${e.message}")
        }
    }

    private fun acquireTransferWakeLock() {
        runCatching {
            if (transferWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                transferWakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "LucaDownloadManager:TransferWakeLock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            val wl = transferWakeLock
            if (wl != null && !wl.isHeld) {
                wl.acquire(15 * 60 * 1000L)
            }
        }
    }

    private fun releaseTransferWakeLock() {
        runCatching {
            val wl = transferWakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
            }
        }
    }

    private fun demoteForegroundIfIdle() {
        val hasSeeding = TorrentDownloadManager.hasAnyActiveSeeding()
        if (activeDownloadIds.isEmpty() && !hasSeeding) {
            releaseTransferWakeLock()
            if (isInForeground) {
                try {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    notificationManager.cancel(FOREGROUND_NOTIFICATION_ID)
                } catch (_: Exception) {}
                isInForeground = false
            }
        }
    }

    fun startSeeding(downloadId: Long) {
        serviceScope.launch {
            val item = repository.getDownloadById(downloadId) ?: return@launch
            if (item.status != DownloadStatus.COMPLETED) return@launch
            if (item.downloadType != DownloadType.TORRENT && item.downloadType != DownloadType.MAGNET) return@launch
            ensureForegroundStarted()
            val seedJob = torrentDownloadManager.startSeeding(
                downloadItem = item,
                announceTrackers = true,
                enforcePreferences = true
            )
            seedJob.invokeOnCompletion {
                demoteForegroundIfIdle()
            }
        }
    }

    fun stopSeeding(downloadId: Long) {
        serviceScope.launch {
            torrentDownloadManager.stopSeeding(downloadId)
            demoteForegroundIfIdle()
        }
    }

    fun getActiveSeedStats(downloadId: Long): TorrentDownloadManager.SeedSessionStats? {
        return torrentDownloadManager.getSeedSessionStats(downloadId)
    }

    fun startNewDownload(item: DownloadItem, onIdCreated: ((Long) -> Unit)? = null) {
        serviceScope.launch {
            val rawUrl = item.url.trim()
            val effectiveUrl = if (UrlNormalizer.isCustomAppScheme(rawUrl)) {
                UrlNormalizer.extractFallbackUrlFromAppScheme(rawUrl) ?: rawUrl
            } else if (UrlNormalizer.isShortenedOrTrackingRedirect(rawUrl)) {
                val quickClient = OkHttpClient.Builder()
                    .cookieJar(BrowserSessionBridge.createSessionCookieJar())
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()
                val enableWv = prefs.getBoolean("headless_sniffer_fallback", true)
                UnifiedExtractionRouter(
                    context = application,
                    httpClient = quickClient,
                    desktopUserAgent = VideoDownloadManager.DESKTOP_USER_AGENT,
                    botUserAgent = VideoDownloadManager.DISCORD_BOT_USER_AGENT
                ).resolveCanonicalUrlHybrid(rawUrl, enableWebViewFallback = enableWv)
            } else {
                rawUrl
            }

            val resolvedType = if (item.downloadType == DownloadType.DIRECT) {
                when (com.example.downloadmanager.utils.UrlClassifier.classify(effectiveUrl).kind) {
                    com.example.downloadmanager.utils.UrlClassifier.SourceKind.MUSIC_PLATFORM,
                    com.example.downloadmanager.utils.UrlClassifier.SourceKind.DIRECT_AUDIO -> DownloadType.MUSIC
                    com.example.downloadmanager.utils.UrlClassifier.SourceKind.VIDEO_PLATFORM,
                    com.example.downloadmanager.utils.UrlClassifier.SourceKind.HLS_PLAYLIST -> DownloadType.VIDEO
                    com.example.downloadmanager.utils.UrlClassifier.SourceKind.MAGNET -> DownloadType.MAGNET
                    com.example.downloadmanager.utils.UrlClassifier.SourceKind.TORRENT_FILE -> DownloadType.TORRENT
                    else -> DownloadType.DIRECT
                }
            } else {
                item.downloadType
            }
            val normalizedIsAudio = item.isAudioOnly || resolvedType == DownloadType.MUSIC
            val targetUrlNorm = (item.videoUrl ?: effectiveUrl).trim()
            val existingActive = repository.getAllDownloadsList().firstOrNull { existing ->
                (existing.status == DownloadStatus.QUEUED || existing.status == DownloadStatus.DOWNLOADING) &&
                    existing.isAudioOnly == normalizedIsAudio &&
                    existing.savePath == item.savePath &&
                    ((existing.videoUrl ?: existing.url).trim().equals(targetUrlNorm, ignoreCase = true) ||
                        existing.url.trim().equals(targetUrlNorm, ignoreCase = true))
            }
            if (existingActive != null) {
                onIdCreated?.invoke(existingActive.id)
                processQueue()
                return@launch
            }

            val queuedItem = item.copy(
                url = effectiveUrl,
                downloadType = resolvedType,
                isAudioOnly = normalizedIsAudio,
                status = DownloadStatus.QUEUED,
                errorMessage = null
            )
            val id = runCatching {
                when (queuedItem.downloadType) {
                    DownloadType.TORRENT, DownloadType.MAGNET ->
                        torrentDownloadManager.startTorrentDownload(queuedItem, queuedItem.selectedFiles)
                    DownloadType.VIDEO ->
                        videoDownloadManager.startVideoDownload(queuedItem)
                    DownloadType.MUSIC ->
                        musicDownloadManager.startMusicDownload(queuedItem)
                    DownloadType.DIRECT ->
                        downloadManager.startDownload(queuedItem)
                }
            }.getOrElse { repository.insert(queuedItem) }
            onIdCreated?.invoke(id)
            processQueue()
        }
    }

    suspend fun processQueue() {
        queueMutex.withLock {
            val allItems = repository.getAllDownloadsList()
            val queuedItems = allItems
                .filter { it.status == DownloadStatus.QUEUED && !activeDownloadIds.contains(it.id) }
                .sortedBy { it.addedDate.time }

            if (queuedItems.isEmpty()) {
                demoteForegroundIfIdle()
                return
            }

            val eligibility = checkNetworkEligibility()
            if (eligibility != NetworkEligibility.ELIGIBLE) {
                val waitingMessage = eligibility.message(this)
                for (queued in queuedItems) {
                    if (queued.errorMessage != waitingMessage) {
                        repository.updateStatus(
                            id = queued.id,
                            status = DownloadStatus.QUEUED,
                            error = waitingMessage
                        )
                    }
                }
                DownloadRecoveryWorker.enqueueRecovery(this)
                demoteForegroundIfIdle()
                return
            }

            val maxConcurrent = getMaxConcurrentDownloads()
            for (candidate in queuedItems) {
                if (activeDownloadIds.size >= maxConcurrent) break
                if (activeDownloadIds.add(candidate.id)) {
                    runningInProcessIds.add(candidate.id)
                    ensureForegroundStarted()
                    serviceScope.launch {
                        executeDownload(candidate.id)
                    }
                }
            }
        }
    }

    private suspend fun stopManagerForDownload(id: Long, downloadType: DownloadType?) {
        activeDownloadIds.remove(id)
        runningInProcessIds.remove(id)
        when (downloadType) {
            DownloadType.TORRENT, DownloadType.MAGNET -> torrentDownloadManager.stopAndAwait(id)
            DownloadType.MUSIC -> musicDownloadManager.stopAndAwait(id)
            DownloadType.VIDEO -> videoDownloadManager.stopAndAwait(id)
            DownloadType.DIRECT -> downloadManager.stopAndAwait(id)
            null -> {
                downloadManager.stopAndAwait(id)
                torrentDownloadManager.stopAndAwait(id)
                musicDownloadManager.stopAndAwait(id)
                videoDownloadManager.stopAndAwait(id)
            }
        }
    }

    private suspend fun executeDownload(downloadId: Long) {
        runningInProcessIds.add(downloadId)
        try {
            val item = repository.getDownloadById(downloadId) ?: return
            if (item.status != DownloadStatus.QUEUED && item.status != DownloadStatus.DOWNLOADING) {
                return
            }

            repository.updateStatus(
                id = downloadId,
                status = DownloadStatus.DOWNLOADING,
                error = null
            )
            val activeItem = repository.getDownloadById(downloadId) ?: item.copy(status = DownloadStatus.DOWNLOADING)

            val onProgressCallback: (Long, Long, Int, Long) -> Unit = { downloaded, total, progress, speed ->
                serviceScope.launch {
                    repository.updateProgress(downloadId, progress, downloaded, speed)
                    updateDownloadNotification(downloadId, activeItem.filename, progress, speed)
                }
            }

            var completedForPublication: DownloadItem? = null
            val onCompleteCallback: (DownloadItem) -> Unit = { completedForPublication = it }

            val onErrorCallback: (DownloadItem, String) -> Unit = { failedItem, errorMsg ->
                serviceScope.launch {
                    handleWorkerFailure(failedItem.id, errorMsg)
                }
            }

            val job = when (activeItem.downloadType) {
                DownloadType.TORRENT, DownloadType.MAGNET -> {
                    torrentDownloadManager.downloadTorrent(
                        downloadItem = activeItem,
                        onProgress = { downloaded, total, progress, speed, peers, seeds, uploadSpeed ->
                            serviceScope.launch {
                                repository.updateTorrentProgress(
                                    id = downloadId,
                                    progress = progress,
                                    downloadedSize = downloaded,
                                    totalSize = total,
                                    speed = speed,
                                    peers = peers,
                                    seeds = seeds,
                                    uploadSpeed = uploadSpeed
                                )
                                updateDownloadNotification(downloadId, activeItem.filename, progress, speed)
                            }
                        },
                        onComplete = onCompleteCallback,
                        onError = onErrorCallback
                    )
                }
                DownloadType.MUSIC -> {
                    musicDownloadManager.downloadMusic(
                        downloadItem = activeItem,
                        onProgress = onProgressCallback,
                        onComplete = onCompleteCallback,
                        onError = onErrorCallback
                    )
                }
                DownloadType.VIDEO -> {
                    videoDownloadManager.downloadVideo(
                        downloadItem = activeItem,
                        onProgress = onProgressCallback,
                        onComplete = onCompleteCallback,
                        onError = onErrorCallback
                    )
                }
                DownloadType.DIRECT -> {
                    downloadManager.downloadFile(
                        downloadItem = activeItem,
                        onProgress = onProgressCallback,
                        onComplete = onCompleteCallback,
                        onError = onErrorCallback
                    )
                }
            }

            job.join()
            completedForPublication?.let { completed ->
                val publishFailed = publicationMutex.withLock {
                    if (repository.getDownloadById(completed.id)?.status != DownloadStatus.COMPLETED) return@let
                    try {
                        DownloadStorage.publishCompleted(this, completed)
                        false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not publish completed download ${completed.id}", e)
                        true
                    }
                }
                showCompletionNotification(completed.id, completed.filename, publishFailed)
                if ((completed.downloadType == DownloadType.TORRENT || completed.downloadType == DownloadType.MAGNET) &&
                    torrentDownloadManager.isSeedingEnabled()
                ) {
                    startSeeding(completed.id)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Unhandled error in executeDownload($downloadId)", e)
            handleWorkerFailure(downloadId, e.message ?: "Download failed")
        } finally {
            activeDownloadIds.remove(downloadId)
            runningInProcessIds.remove(downloadId)
            processQueue()
        }
    }

    private suspend fun handleWorkerFailure(id: Long, error: String) {
        val current = repository.getDownloadById(id) ?: return
        if (current.status == DownloadStatus.PAUSED || current.status == DownloadStatus.CANCELLED) {
            return
        }

        // Video and Music managers already perform internal chunked/segment retries, URL refresh, and
        // format fallback internally. Cap outer full restarts to 1 so failed streams never loop from 0%.
        val maxRetriesForType = when (current.downloadType) {
            DownloadType.VIDEO, DownloadType.MUSIC -> 1
            else -> MAX_AUTO_RETRIES
        }
        val isTransient = isRetryableError(error)
        if (isAutoResumeEnabled() && isTransient && current.retryCount < maxRetriesForType) {
            val nextRetry = current.retryCount + 1
            repository.update(
                current.copy(
                    status = DownloadStatus.QUEUED,
                    retryCount = nextRetry,
                    downloadSpeed = 0,
                    uploadSpeed = 0,
                    eta = 0,
                    errorMessage = "Retrying ($nextRetry/$maxRetriesForType)..."
                )
            )
            notificationManager.cancel(id.toInt() + 1000)
            delay(1500L * nextRetry)
            processQueue()
        } else {
            repository.update(
                current.copy(
                    status = DownloadStatus.FAILED,
                    downloadSpeed = 0,
                    uploadSpeed = 0,
                    eta = 0,
                    errorMessage = error
                )
            )
            showErrorNotification(id, current.filename, error)
        }
    }

    private fun isRetryableError(error: String): Boolean {
        val lower = error.lowercase(Locale.US)
        val nonRetryableIndicators = listOf(
            "unsupported",
            "drm",
            "encrypted",
            "live hls",
            "unsafe",
            "traversal",
            "invalid url",
            "checksum mismatch",
            "sha-256 mismatch",
            "alternate-source match rejected",
            "requires sign-in",
            "disabled in settings",
            "tracker unreachable",
            "no peers returned",
            "empty bittorrent swarm",
            "please select at least one file",
            "http 403",
            "http 410",
            "403:",
            "410:",
            "stalled at byte",
            "unrecognized",
            "no playable",
            "could not extract"
        )
        if (nonRetryableIndicators.any { lower.contains(it) }) {
            return false
        }
        return true
    }

    fun pauseDownload(id: Long) {
        serviceScope.launch {
            val item = repository.getDownloadById(id) ?: return@launch
            stopManagerForDownload(id, item.downloadType)
            repository.updateStatus(id, DownloadStatus.PAUSED, null)
            notificationManager.cancel(id.toInt() + 1000)
            processQueue()
        }
    }

    fun resumeDownload(id: Long) {
        serviceScope.launch {
            val item = repository.getDownloadById(id) ?: return@launch
            stopManagerForDownload(id, item.downloadType)
            repository.updateStatus(id, DownloadStatus.QUEUED, null)
            processQueue()
        }
    }

    fun cancelDownload(id: Long) {
        serviceScope.launch {
            val item = repository.getDownloadById(id) ?: return@launch
            stopManagerForDownload(id, item.downloadType)
            cleanupStagingFilesForItem(item)
            repository.updateStatus(id, DownloadStatus.CANCELLED, null)
            notificationManager.cancel(id.toInt() + 1000)
            processQueue()
        }
    }

    fun retryDownload(id: Long) {
        serviceScope.launch {
            val item = repository.getDownloadById(id) ?: return@launch
            stopManagerForDownload(id, item.downloadType)
            repository.update(
                item.copy(
                    status = DownloadStatus.QUEUED,
                    retryCount = 0,
                    downloadSpeed = 0,
                    uploadSpeed = 0,
                    eta = 0,
                    errorMessage = null
                )
            )
            processQueue()
        }
    }

    fun deleteDownload(id: Long, deleteFile: Boolean = false) {
        serviceScope.launch {
            val item = repository.getDownloadById(id)
            if (item != null) stopManagerForDownload(id, item.downloadType)
            publicationMutex.withLock {
                if (item != null) {
                    cleanupStagingFilesForItem(item)
                    if (deleteFile) {
                        runCatching {
                            val baseDir = File(item.savePath)
                            val cleanName = com.example.downloadmanager.utils.TorrentPathSafety.validateComponent(item.filename)
                            val target = com.example.downloadmanager.utils.TorrentPathSafety.resolveContainedFile(baseDir, cleanName)
                            if (target.exists()) {
                                val markerFile = File(target, com.example.downloadmanager.utils.TorrentPathSafety.TORRENT_IDENTITY_MARKER)
                                val ownedByOtherJob = if (markerFile.exists()) {
                                    val markerText = runCatching { markerFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
                                    markerText.startsWith("job:") && markerText.substringBefore("|") != "job:${item.id}"
                                } else {
                                    false
                                }
                                if (!ownedByOtherJob) {
                                    if (target.isDirectory) target.deleteRecursively() else target.delete()
                                }
                            }
                        }
                    }
                }
                DownloadStorage.removeRecord(this@DownloadService, id, deleteFile)
                repository.delete(id)
            }
            notificationManager.cancel(id.toInt() + 1000)
            processQueue()
        }
    }

    fun pauseAllDownloads() {
        serviceScope.launch {
            val allItems = repository.getAllDownloadsList()
            for (item in allItems) {
                if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                    stopManagerForDownload(item.id, item.downloadType)
                    repository.updateStatus(item.id, DownloadStatus.PAUSED, null)
                    notificationManager.cancel(item.id.toInt() + 1000)
                }
            }
            demoteForegroundIfIdle()
        }
    }

    fun resumeAllDownloads() {
        serviceScope.launch {
            val allItems = repository.getAllDownloadsList()
            for (item in allItems) {
                if (item.status == DownloadStatus.PAUSED) {
                    repository.updateStatus(item.id, DownloadStatus.QUEUED, null)
                }
            }
            processQueue()
        }
    }

    private fun cleanupStagingFilesForItem(item: DownloadItem) {
        try {
            val dir = File(item.savePath)
            if (dir.exists() && dir.isDirectory) {
                val staged = File(dir, ".${item.filename}.part.${item.id}")
                if (staged.exists()) staged.delete()
                val legacyTemp = File(dir, "${item.filename}.tmp")
                if (legacyTemp.exists()) legacyTemp.delete()
                val torrentStaging = File(dir, ".luca_torrent_staging_${item.id}")
                if (torrentStaging.exists()) torrentStaging.deleteRecursively()
                if (item.downloadType == DownloadType.TORRENT || item.downloadType == DownloadType.MAGNET) {
                    runCatching {
                        val cleanName = com.example.downloadmanager.utils.TorrentPathSafety.validateComponent(item.filename)
                        val jobFolder = com.example.downloadmanager.utils.TorrentPathSafety.resolveContainedFile(dir, cleanName)
                        if (jobFolder.exists() && jobFolder.isDirectory) {
                            val markerFile = File(jobFolder, com.example.downloadmanager.utils.TorrentPathSafety.TORRENT_IDENTITY_MARKER)
                            val ownedByOtherJob = if (markerFile.exists()) {
                                val markerText = runCatching { markerFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
                                markerText.startsWith("job:") && markerText.substringBefore("|") != "job:${item.id}"
                            } else {
                                false
                            }
                            if (!ownedByOtherJob) {
                                val innerStaging = File(jobFolder, com.example.downloadmanager.utils.TorrentPathSafety.STAGING_DIR_NAME)
                                if (innerStaging.exists()) innerStaging.deleteRecursively()
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed cleaning staging files for ${item.id}: ${e.message}")
        }
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0) return "0 B/s"
        val kb = bytesPerSecond / 1024.0
        val mb = kb / 1024.0
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.2f MB/s", mb)
        } else {
            String.format(Locale.US, "%.0f KB/s", kb)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val downloadChannel = NotificationChannel(
                CHANNEL_ID,
                "Active Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows download progress"
                setShowBadge(false)
            }

            val completeChannel = NotificationChannel(
                COMPLETE_CHANNEL_ID,
                "Completed Downloads",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when downloads complete"
            }

            notificationManager.createNotificationChannel(downloadChannel)
            notificationManager.createNotificationChannel(completeChannel)
        }
    }

    private fun createForegroundNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Download service active")
            .setSmallIcon(R.drawable.ic_download)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun areNotificationsEnabled(): Boolean {
        return prefs.getBoolean("enable_notifications", prefs.getBoolean("show_notifications", true))
    }

    private fun updateDownloadNotification(id: Long, title: String, progress: Int, speed: Long) {
        if (!areNotificationsEnabled()) return
        val speedText = formatSpeed(speed)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("$progress% • $speedText")
            .setSmallIcon(R.drawable.ic_download)
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setSilent(true)
            .build()

        notificationManager.notify(id.toInt() + 1000, notification)
    }

    private fun showCompletionNotification(id: Long, title: String, publishFailed: Boolean = false) {
        notificationManager.cancel(id.toInt() + 1000)
        if (!areNotificationsEnabled()) return

        val pendingIntent = PendingIntent.getActivity(
            this,
            id.toInt(),
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, COMPLETE_CHANNEL_ID)
            .setContentTitle(if (publishFailed) getString(R.string.download_saved_in_app) else "Download Complete")
            .setContentText(title)
            .setSmallIcon(R.drawable.ic_download)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(id.toInt() + 2000, notification)
    }

    private fun showErrorNotification(id: Long, title: String, error: String) {
        notificationManager.cancel(id.toInt() + 1000)
        if (!areNotificationsEnabled()) return

        val notification = NotificationCompat.Builder(this, COMPLETE_CHANNEL_ID)
            .setContentTitle("Download Failed: $title")
            .setContentText(error)
            .setSmallIcon(R.drawable.ic_cancel)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(id.toInt() + 3000, notification)
    }

    override fun onDestroy() {
        releaseTransferWakeLock()
        runningInProcessIds.clear()
        runCatching {
            if (::torrentDownloadManager.isInitialized) {
                torrentDownloadManager.shutdownSeeding()
            }
        }
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        runCatching { unregisterReceiver(powerReceiver) }
        prefs.unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        serviceScope.cancel()
        super.onDestroy()
    }
}
