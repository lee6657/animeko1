@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package me.him188.ani.app.torrent.anitorrent

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import me.him188.ani.app.torrent.anitorrent.session.*
import me.him188.ani.app.torrent.api.HttpFileDownloader
import me.him188.ani.app.torrent.api.TorrentDownloaderConfig
import me.him188.ani.app.torrent.api.files.FilePriority
import me.him188.ani.app.torrent.api.peer.PeerInfo
import me.him188.ani.bt.*
import me.him188.ani.utils.coroutines.IO_
import me.him188.ani.utils.io.SystemPath
import me.him188.ani.utils.logging.error
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

actual val isLocalAnitorrentAvailable: Boolean = true

internal actual fun createAnitorrentTorrentDownloader(
    rootDataDirectory: SystemPath,
    httpFileDownloader: HttpFileDownloader,
    torrentDownloaderConfig: TorrentDownloaderConfig,
    parentCoroutineContext: CoroutineContext,
): AnitorrentTorrentDownloader<*, *> = IosDownloader(
    rootDataDirectory, httpFileDownloader, torrentDownloaderConfig, parentCoroutineContext,
)

private class IosDownloader(
    directory: SystemPath,
    http: HttpFileDownloader,
    config: TorrentDownloaderConfig,
    context: CoroutineContext,
) : AnitorrentTorrentDownloader<IosHandle, AddInfo>(directory, http, context) {
    override val native = IosSession(scope) { id -> dispatchToSession(id) { it.onTorrentRemoved() } }

    init {
        try {
            native.applyConfig(config)
        } catch (e: Throwable) {
            native.close()
            throw e
        }
        scope.launch(Dispatchers.IO_) {
            val center = NSNotificationCenter.defaultCenter
            val observer = center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, null) {
                native.requestSave()
            }
            try {
                while (isActive) {
                    for (session in openSessions.value.values) {
                        try {
                            val update = native.poll(session.handleId) ?: continue
                            if (update.ready) session.onTorrentChecked()
                            for (index in update.completed) session.onPieceFinished(index)
                            session.onStatsUpdate(update)
                            if (update.finished) session.onTorrentFinished()
                        } catch (e: Exception) {
                            AnitorrentTorrentDownloader.logger.error(e) { "iOS torrent update failed" }
                        }
                    }
                    delay(300)
                }
            } finally {
                center.removeObserver(observer)
                native.close()
            }
        }
    }
}

private class AddInfo : TorrentAddInfo {
    var magnet: String? = null
    var file: String? = null
    var resume: String? = null
    override fun setMagnetUri(uri: String) { magnet = uri }
    override fun setTorrentFilePath(absolutePath: String) { file = absolutePath }
    override fun setResumeDataPath(absolutePath: String) { resume = absolutePath }
}

private class IosSession(private val scope: CoroutineScope, val onRemoved: (Long) -> Unit) :
    SynchronizedObject(), TorrentManagerSession<IosHandle, AddInfo> {
    private var engine: COpaquePointer? = checkNotNull(ani_create()) { "Cannot start libtorrent" }
    private val handles = mutableMapOf<Long, IosHandle>()
    private var nextId = 1L

    fun <T> use(block: (COpaquePointer) -> T): T = synchronized(this) {
        block(checkNotNull(engine) { "Torrent engine closed" })
    }

    override fun createTorrentHandle() = synchronized(this) { IosHandle(this, nextId++) }
    override fun createTorrentAddInfo() = AddInfo()

    override fun startDownload(handle: IosHandle, addInfo: AddInfo, saveDir: Path) = use { ptr ->
        check(ani_add(ptr, handle.id, addInfo.magnet, addInfo.file, saveDir.toString(), addInfo.resume) != 0) {
            ani_error(ptr)?.toKString() ?: "Failed to start torrent"
        }
        handles[handle.id] = handle
        true
    }

    override fun releaseHandle(handle: IosHandle) {
        handle.valid = false
        // The common session waits for onRemoved before allowing cache deletion.
        scope.launch(Dispatchers.IO_) {
            synchronized(this@IosSession) {
                handles.remove(handle.id)
                engine?.let { ani_remove(it, handle.id) }
            }
        }.invokeOnCompletion { onRemoved(handle.id) }
    }

    fun requestSave(id: Long? = null) {
        scope.launch(Dispatchers.IO_) {
            synchronized(this@IosSession) {
                val ptr = engine ?: return@synchronized
                if (id == null) handles.keys.forEach { ani_save(ptr, it) }
                else if (id in handles) ani_save(ptr, id)
            }
        }
    }

    override fun resume() = Unit // Started unpaused.
    override fun applyConfig(config: TorrentDownloaderConfig) = use { ptr ->
        check(ani_config(ptr, config.userAgent, config.peerFingerprint, config.downloadRateLimitBytes,
            config.uploadRateLimitBytes, config.shareRatioLimit) != 0) { "Failed to configure libtorrent" }
    }

    fun poll(id: Long): Update? = use { ptr ->
        val handle = handles[id] ?: return@use null
        val stats = ani_poll(ptr, id)?.pointed ?: error(ani_error(ptr)?.toKString() ?: "Torrent failed")
        val previous = handle.state
        val state = TorrentHandleState.entries.getOrNull(stats.state)
        handle.state = state
        val ready = stats.has_metadata != 0 && (state == TorrentHandleState.DOWNLOADING ||
            state == TorrentHandleState.FINISHED || state == TorrentHandleState.SEEDING)
        Update(stats, ready && previous != state, previous != state &&
            (state == TorrentHandleState.FINISHED || state == TorrentHandleState.SEEDING))
    }

    fun close() {
        val old = synchronized(this) {
            handles.values.forEach { it.valid = false }
            handles.clear()
            engine.also { engine = null }
        }
        old?.let { ani_destroy(it) }
    }
}

// Copy all native data before dispatch: callbacks can synchronously change priorities.
private class Update(stats: ani_stats, val ready: Boolean, val finished: Boolean) : TorrentStats {
    val completed = IntArray(stats.count) { stats.completed!![it] }
    override val total = stats.total
    override val totalDone = stats.total_done
    override val allTimeUpload = stats.all_upload
    override val allTimeDownload = stats.all_download
    override val downloadPayloadRate = stats.download_rate.toLong()
    override val uploadPayloadRate = stats.upload_rate.toLong()
    override val progress = stats.progress
    override val totalPayloadDownload = stats.payload_download
    override val totalPayloadUpload = stats.payload_upload
}

private class IosHandle(private val session: IosSession, override val id: Long) : TorrentHandle {
    @Volatile var valid = true
    @Volatile var state: TorrentHandleState? = null
    override val isValid get() = valid
    override fun getState() = state
    override fun postStatusUpdates() = Unit // Polled with the piece bitmap.
    override fun postSaveResume() = session.requestSave(id)
    override fun resume() = session.use { ani_resume(it, id) }
    override fun setFilePriority(index: Int, priority: FilePriority) = session.use {
        val value = when (priority) {
            FilePriority.IGNORE -> 0
            FilePriority.LOW -> 1
            FilePriority.NORMAL -> 4
            FilePriority.HIGH -> 7
        }
        ani_priority(it, id, index, value)
    }
    override fun reloadFile() = session.use { ptr ->
        val info = checkNotNull(ani_metadata(ptr, id)).pointed
        val title = checkNotNull(info.name).toKString()
        val count = info.pieces
        val length = info.piece_length.toLong()
        val last = info.last_size.toLong()
        val files = List(info.files) { index ->
            val file = checkNotNull(ani_file_at(ptr, id, index)).pointed
            object : TorrentFileInfo {
                override val size = file.size
                override val path = checkNotNull(file.path).toKString()
                override val name = path.substringAfterLast('/')
            }
        }
        object : TorrentDescriptor {
            override val name = title
            override val fileCount = files.size
            override val numPieces = count
            override val pieceLength = length
            override val lastPieceSize = last
            override fun fileAtOrNull(index: Int): TorrentFileInfo? = files.getOrNull(index)
        }
    }
    override fun getPeers(): List<PeerInfo> = emptyList()
    override fun setPieceDeadline(index: Int, deadline: Int) = session.use { ani_deadline(it, id, index, deadline) }
    override fun clearPieceDeadlines() = session.use { ani_deadline(it, id, -1, 0) }
    override fun addTracker(tracker: String, tier: Short, failLimit: Short) = session.use {
        ani_tracker(it, id, tracker, tier.toInt(), failLimit.toInt())
    }
    override fun getMagnetUri() = session.use { ani_magnet(it, id)?.toKString() }
}
