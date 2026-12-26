package id.rakeepsake.data

import android.content.Context
import android.content.IntentSender
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import id.rakeepsake.cloud.CloudSettings
import id.rakeepsake.cloud.StorageProvider
import id.rakeepsake.cloud.data.CloudUpload
import id.rakeepsake.cloud.data.CloudUploadDao
import id.rakeepsake.cloud.data.UploadStateConverters
import id.rakeepsake.cloud.drive.DriveStorageProvider
import id.rakeepsake.cloud.drive.GoogleAuthManager
import id.rakeepsake.net.AppUpdater
import id.rakeepsake.net.PlatformApi
import id.rakeepsake.util.Storage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

@Immutable
@Entity(tableName = "accounts", indices = [Index(value = ["platform", "handle"], unique = true)])
data class Account(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val platform: String,
    val handle: String,
    val displayName: String,
    val avatarUrl: String? = null,
    val recordLive: Boolean = true,
    val watchPosts: Boolean = false,
    val notifyOnly: Boolean = false,
    val deleteAfterUpload: Boolean = false,
    val lastPostId: String? = null,
    val lastLiveAt: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val isFavorite: Boolean = false,
    val memberColorHex: String? = null,
)

@Immutable
@Entity(tableName = "posts", indices = [Index(value = ["postId"], unique = true)])
data class Post(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val postId: String,
    val accountId: Long = 0,
    val type: String = "VIDEO", // VIDEO | PHOTO | AUDIO
    val caption: String = "",
    val author: String = "",
    val remoteCreatedAt: Long = 0,
    val downloadedAt: Long = 0,
    val filePaths: String = "",
    val status: String = "QUEUED", // QUEUED | DOWNLOADING | DONE | FAILED
    val error: String? = null,
    val thumbUrl: String? = null,
    val sourceUrl: String = "",
)

@Immutable
@Entity(tableName = "recordings")
data class Recording(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val platform: String,
    val handle: String,
    val startedAt: Long,
    val endedAt: Long = 0,
    val filePath: String = "",
    val sizeBytes: Long = 0,
    val status: String = "RECORDING", // RECORDING | DONE | FAILED | STOPPED
    val error: String? = null,
)

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY isFavorite DESC, createdAt DESC, id DESC")
    fun all(): Flow<List<Account>>

    @Query("SELECT * FROM accounts ORDER BY isFavorite DESC, createdAt DESC, id DESC")
    suspend fun allOnce(): List<Account>

    @Query("UPDATE accounts SET isFavorite = :fav WHERE id = :id")
    suspend fun setFavorite(id: Long, fav: Boolean)

    @Query("UPDATE accounts SET recordLive = :recordLive WHERE id IN (:ids)")
    suspend fun setRecordLiveBulk(ids: List<Long>, recordLive: Boolean)

    @Query("UPDATE accounts SET watchPosts = :watchPosts WHERE id IN (:ids) AND platform IN ('TIKTOK', 'TWITTER', 'INSTAGRAM')")
    suspend fun setWatchPostsBulk(ids: List<Long>, watchPosts: Boolean)

    @Query("UPDATE accounts SET deleteAfterUpload = :deleteAfterUpload WHERE id IN (:ids)")
    suspend fun setDeleteAfterUploadBulk(ids: List<Long>, deleteAfterUpload: Boolean)

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun byId(id: Long): Account?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(account: Account): Long

    @Update
    suspend fun update(account: Account)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE accounts SET lastPostId = :postId WHERE id = :id")
    suspend fun setLastPostId(id: Long, postId: String)

    @Query("UPDATE accounts SET lastLiveAt = :at WHERE id = :id")
    suspend fun setLastLiveAt(id: Long, at: Long)

    @Query("UPDATE accounts SET avatarUrl = :avatarUrl WHERE id = :id")
    suspend fun setAvatarUrl(id: Long, avatarUrl: String)

    @Query("DELETE FROM accounts WHERE handle NOT IN (:keepHandles)")
    suspend fun keepOnly(keepHandles: List<String>)

    @Query("DELETE FROM accounts WHERE platform = :platform AND handle = :handle")
    suspend fun deleteByPlatformAndHandle(platform: String, handle: String)

    @Query("SELECT * FROM accounts WHERE platform = :platform AND LOWER(handle) = LOWER(:handle) LIMIT 1")
    suspend fun byPlatformAndHandle(platform: String, handle: String): Account?

    @Query("UPDATE accounts SET recordLive = :recordLive, watchPosts = :watchPosts, notifyOnly = :notifyOnly WHERE handle = :handle")
    suspend fun updateOptions(handle: String, recordLive: Boolean, watchPosts: Boolean, notifyOnly: Boolean)
}

@Dao
interface PostDao {
    @Query("SELECT * FROM posts WHERE status != 'DELETED' ORDER BY CASE WHEN status IN ('QUEUED', 'DOWNLOADING') THEN 1 ELSE 0 END DESC, downloadedAt DESC, id DESC LIMIT :limit")
    fun recent(limit: Int = 200): Flow<List<Post>>

    @Query("SELECT * FROM posts")
    suspend fun allOnce(): List<Post>

    @Query("SELECT * FROM posts WHERE status != 'DELETED' ORDER BY id DESC")
    suspend fun activeAndDoneOnce(): List<Post>

    @Query("SELECT * FROM posts WHERE postId = :postId LIMIT 1")
    suspend fun byPostId(postId: String): Post?

    @Query("SELECT * FROM posts WHERE status = :status")
    suspend fun byStatus(status: String): List<Post>

    @Query("SELECT COUNT(*) FROM posts WHERE status = 'FAILED'")
    fun countFailedFlow(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(post: Post): Long

    @Query("UPDATE posts SET status = :status, error = :error, filePaths = :filePaths, downloadedAt = :downloadedAt WHERE postId = :postId")
    suspend fun updateResult(postId: String, status: String, error: String?, filePaths: String, downloadedAt: Long)

    @Query("UPDATE posts SET accountId = :accountId, type = :type, caption = :caption, author = :author, sourceUrl = :sourceUrl WHERE postId = :postId")
    suspend fun updateResolvedMeta(postId: String, accountId: Long, type: String, caption: String, author: String, sourceUrl: String)

    @Query("UPDATE posts SET filePaths = :filePaths, type = :type WHERE postId = :postId")
    suspend fun updateFilePathsAndType(postId: String, filePaths: String, type: String)

    @Query("UPDATE posts SET status = :status WHERE postId = :postId")
    suspend fun setStatus(postId: String, status: String)

    @Query("UPDATE posts SET status = 'QUEUED', error = NULL WHERE postId IN (:postIds)")
    suspend fun requeueForRetry(postIds: List<String>)

    @Query("DELETE FROM posts WHERE postId = :postId")
    suspend fun deleteByPostId(postId: String)

    @Query("UPDATE posts SET status = 'DELETED', filePaths = '' WHERE id = :id")
    suspend fun markDeleted(id: Long)

    @Query("UPDATE posts SET status = 'DELETED', filePaths = '' WHERE postId = :postId")
    suspend fun markDeletedByPostId(postId: String)

    @Query("UPDATE posts SET status = 'DELETED', filePaths = ''")
    suspend fun markAllDeleted()

    @Query("DELETE FROM posts WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM posts")
    suspend fun deleteAll()
}

@Dao
interface RecordingDao {
    @Query("SELECT * FROM recordings ORDER BY startedAt DESC LIMIT :limit")
    fun recent(limit: Int = 200): Flow<List<Recording>>

    @Query("SELECT * FROM recordings ORDER BY startedAt DESC")
    suspend fun allOnce(): List<Recording>

    @Query("SELECT * FROM recordings WHERE status = 'RECORDING'")
    fun active(): Flow<List<Recording>>

    @Query("SELECT * FROM recordings WHERE id = :id")
    suspend fun byId(id: Long): Recording?

    @Insert
    suspend fun insert(rec: Recording): Long

    @Query("UPDATE recordings SET endedAt = :endedAt, filePath = :filePath, sizeBytes = :sizeBytes, status = :status, error = :error WHERE id = :id")
    suspend fun finish(id: Long, endedAt: Long, filePath: String, sizeBytes: Long, status: String, error: String?)

    @Query("UPDATE recordings SET sizeBytes = :sizeBytes WHERE id = :id")
    suspend fun setSize(id: Long, sizeBytes: Long)

    @Query("DELETE FROM recordings")
    suspend fun deleteAll()
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE accounts ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE accounts ADD COLUMN memberColorHex TEXT")
        db.execSQL("ALTER TABLE posts ADD COLUMN thumbUrl TEXT")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE posts ADD COLUMN sourceUrl TEXT NOT NULL DEFAULT ''")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `cloud_upload` (
                `localPath` TEXT NOT NULL,
                `displayName` TEXT NOT NULL,
                `mimeType` TEXT NOT NULL,
                `sizeBytes` INTEGER NOT NULL,
                `state` TEXT NOT NULL,
                `remoteId` TEXT,
                `sessionUri` TEXT,
                `attempts` INTEGER NOT NULL,
                `lastError` TEXT,
                `updatedAt` INTEGER NOT NULL,
                PRIMARY KEY(`localPath`)
            )
            """.trimIndent(),
        )
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE accounts ADD COLUMN deleteAfterUpload INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE cloud_upload ADD COLUMN accountEmail TEXT")
    }
}

@Database(
    entities = [Account::class, Post::class, Recording::class, CloudUpload::class],
    version = 6,
    exportSchema = false,
)
@TypeConverters(UploadStateConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accounts(): AccountDao
    abstract fun posts(): PostDao
    abstract fun recordings(): RecordingDao
    abstract fun cloudUploads(): CloudUploadDao
}

@OptIn(FlowPreview::class)
@Stable
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val db: AppDatabase = Room.databaseBuilder(appContext, AppDatabase::class.java, "rakeepsake.db")
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
        .fallbackToDestructiveMigration()
        .build()

    val settings: SettingsStore = SettingsStore(appContext)
    val cloudSettings: CloudSettings = CloudSettings(appContext)
    val googleAuthManager: GoogleAuthManager by lazy {
        GoogleAuthManager(appContext, cloudSettings, db.cloudUploads())
    }
    val storageProvider: StorageProvider by lazy {
        DriveStorageProvider(appContext, cloudSettings, db.cloudUploads(), googleAuthManager)
    }
    val updater: AppUpdater by lazy { AppUpdater(appContext, settings) }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // StateFlow hangat bersama di memori: semua tab berbagi 1 sumber tanpa re-kueri DB/MediaStore ulang!
    val accountsFlow: StateFlow<List<Account>> = db.accounts().all()
        .stateIn(ioScope, SharingStarted.Eagerly, emptyList())

    val recentPostsFlow: StateFlow<List<Post>> = db.posts().recent(300)
        .stateIn(ioScope, SharingStarted.Eagerly, emptyList())

    val failedPostsCountFlow: StateFlow<Int> = db.posts().countFailedFlow()
        .stateIn(ioScope, SharingStarted.Eagerly, 0)

    val settingsFlow: StateFlow<SettingsStore.Snapshot> = settings.snapshotFlow
        .stateIn(ioScope, SharingStarted.Eagerly, SettingsStore.Snapshot())

    val cloudSettingsFlow: StateFlow<CloudSettings.Snapshot> = cloudSettings.snapshotFlow
        .stateIn(ioScope, SharingStarted.Eagerly, CloudSettings.Snapshot())

    val cloudUploadsFlow: StateFlow<List<CloudUpload>> = db.cloudUploads().all()
        .stateIn(ioScope, SharingStarted.Eagerly, emptyList())

    private val _libraryEntries = MutableStateFlow<List<Storage.LibEntry>?>(null)
    val libraryEntries: StateFlow<List<Storage.LibEntry>?> = _libraryEntries.asStateFlow()

    private val _freeBytes = MutableStateFlow(0L)
    val freeBytes: StateFlow<Long> = _freeBytes.asStateFlow()

    private val _totalBytes = MutableStateFlow(0L)
    val totalBytes: StateFlow<Long> = _totalBytes.asStateFlow()

    private val _internalTempBytes = MutableStateFlow(Storage.InternalStorageBreakdown(0L, 0L))
    val internalTempBytes: StateFlow<Storage.InternalStorageBreakdown> = _internalTempBytes.asStateFlow()

    private val _pendingDeleteUris = MutableStateFlow<Set<String>>(emptySet())
    val pendingDeleteUris: StateFlow<Set<String>> = _pendingDeleteUris.asStateFlow()

    private val undoSignals = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    private data class AvatarSyncAttempt(val atMs: Long, val succeeded: Boolean)

    private val refreshRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val avatarSyncMutex = Mutex()
    private val avatarAttempts = ConcurrentHashMap<Long, AvatarSyncAttempt>()

    init {
        ioScope.launch {
            kotlinx.coroutines.delay(250L)
            runCatching {
                Storage.cleanupStaleTempDownloads(
                    appContext,
                    excludeFileNames = id.rakeepsake.work.DownloadWorker.activeTempFileNames.toSet(),
                )
            }
            runCatching {
                Storage.repairMislabeledVideoFiles(appContext, this@AppContainer)
            }
            reloadLibraryNow()
        }
        ioScope.launch {
            delay(1500L)
            syncAvatarsInternal()
        }
        ioScope.launch {
            refreshRequests.debounce(350L).collect {
                reloadLibraryNow()
            }
        }
        runCatching {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    refreshRequests.tryEmit(Unit)
                }
            }
            val cr = appContext.contentResolver
            cr.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
            cr.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
            cr.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
        }
    }

    fun refreshLibrary() {
        ioScope.launch { reloadLibraryNow() }
    }

    /** Memicu penyegaran avatar akun yang kosong atau token URL CDN-nya kedaluwarsa di latar belakang. */
    fun syncAvatarsAsync(forceAccountIds: Set<Long> = emptySet()) {
        ioScope.launch { syncAvatarsInternal(forceAccountIds) }
    }

    suspend fun syncAvatarsInternal(forceAccountIds: Set<Long> = emptySet()) {
        avatarSyncMutex.withLock {
            runCatching {
                val nowMs = System.currentTimeMillis()
                val nowSec = nowMs / 1000L
                val accounts = db.accounts().allOnce()
                val twitterCookie = runCatching { settings.twitterSession.first() }.getOrNull()
                val instagramCookie = runCatching { settings.instagramSession.first() }.getOrNull()
                var fetched = 0
                for (acc in accounts) {
                    val forced = acc.id in forceAccountIds
                    val stale = PlatformApi.isAvatarUrlExpiredOrBlank(acc.avatarUrl, nowSec)
                    if (!forced && !stale) continue
                    val last = avatarAttempts[acc.id]
                    val minIntervalMs = when {
                        forced -> 15_000L
                        last?.succeeded == true -> 10 * 60_000L
                        else -> 30_000L
                    }
                    if (last != null && nowMs - last.atMs < minIntervalMs) continue
                    if (fetched > 0) delay(200L)

                    val freshAvatar = runCatching {
                        PlatformApi.fetchAccountAvatar(
                            acc.platform,
                            acc.handle,
                            twitterCookie = twitterCookie,
                            instagramCookie = instagramCookie,
                        )
                    }.onFailure { t ->
                        android.util.Log.w("AppContainer", "Gagal ambil avatar @${acc.handle}: ${t.message}")
                    }.getOrNull()

                    val validFresh = !freshAvatar.isNullOrBlank() &&
                        !PlatformApi.isAvatarUrlExpiredOrBlank(freshAvatar, System.currentTimeMillis() / 1000L)
                    avatarAttempts[acc.id] = AvatarSyncAttempt(System.currentTimeMillis(), validFresh)
                    if (!freshAvatar.isNullOrBlank() && freshAvatar != acc.avatarUrl) {
                        db.accounts().setAvatarUrl(acc.id, freshAvatar)
                        android.util.Log.i("AppContainer", "Avatar diperbarui untuk @${acc.handle}")
                    }
                    fetched++
                }
            }.onFailure { e ->
                android.util.Log.w("AppContainer", "Sinkronisasi avatar gagal: ${e.message}")
            }
        }
    }

    private fun reloadLibraryNow() {
        runCatching {
            _totalBytes.value = Storage.totalBytes()
            _freeBytes.value = Storage.freeBytes()
            _libraryEntries.value = Storage.queryLibrary(appContext)
            _internalTempBytes.value = Storage.measureInternalTempBytes(appContext)
        }
    }

    /** Jadwalkan hapus berkas di ioScope aplikasi agar tidak pernah batal saat tab/layar ditutup sebelum undo selesai. */
    fun scheduleLibraryDeleteWithUndo(
        entry: Storage.LibEntry,
        undoTimeoutMs: Long = 4_500L,
        onNeedsSystemConsent: (IntentSender) -> Unit = {},
        onDeleted: () -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        val uriKey = entry.uri.toString()
        undoSignals.remove(uriKey)?.complete(true)
        val signal = CompletableDeferred<Boolean>()
        undoSignals[uriKey] = signal
        _pendingDeleteUris.value = _pendingDeleteUris.value + uriKey

        ioScope.launch {
            var undone = false
            try {
                undone = withTimeoutOrNull(undoTimeoutMs) { signal.await() } == true
            } finally {
                undoSignals.remove(uriKey, signal)
            }
            if (undone) {
                _pendingDeleteUris.value = _pendingDeleteUris.value - uriKey
                return@launch
            }
            withContext(NonCancellable) {
                var consentRequested = false
                try {
                    val removed = Storage.deleteEntry(appContext, entry.uri, entry.name, entry.relativeDir)
                    if (removed) {
                        finalizeDeletedLibraryEntries(listOf(entry))
                        withContext(Dispatchers.Main) { onDeleted() }
                    } else {
                        withContext(Dispatchers.Main) { onError("Gagal menghapus '${entry.name}'") }
                    }
                } catch (sec: SecurityException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val pi = runCatching {
                            MediaStore.createDeleteRequest(appContext.contentResolver, listOf(entry.uri))
                        }.getOrNull()
                        if (pi != null) {
                            consentRequested = true
                            withContext(Dispatchers.Main) { onNeedsSystemConsent(pi.intentSender) }
                        }
                    }
                    if (!consentRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sec is android.app.RecoverableSecurityException) {
                        consentRequested = true
                        withContext(Dispatchers.Main) { onNeedsSystemConsent(sec.userAction.actionIntent.intentSender) }
                    }
                    if (!consentRequested) {
                        withContext(Dispatchers.Main) { onError("Izin hapus ditolak sistem untuk '${entry.name}'") }
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) { onError("Gagal menghapus '${entry.name}'") }
                } finally {
                    _pendingDeleteUris.value = _pendingDeleteUris.value - uriKey
                    if (!consentRequested) reloadLibraryNow()
                }
            }
        }
    }

    fun cancelPendingDelete(uriKey: String) {
        undoSignals.remove(uriKey)?.complete(true)
        _pendingDeleteUris.value = _pendingDeleteUris.value - uriKey
    }

    /** Segera eksekusi hapus tertunda (mis. saat meninggalkan aplikasi) agar berkas tidak tertahan di disk. */
    fun flushPendingDeletesNow() {
        for ((_, deferred) in undoSignals) {
            deferred.complete(false)
        }
    }

    fun clearPendingDeleteUiState() {
        _pendingDeleteUris.value = emptySet()
    }

    suspend fun finalizeDeletedLibraryEntries(entries: List<Storage.LibEntry>) {
        if (entries.isEmpty()) return
        runCatching {
            val cloudDao = db.cloudUploads()
            val posts = db.posts().allOnce()
            for (entry in entries) {
                val uriStr = entry.uri.toString()
                cloudDao.deleteByLocalPath(uriStr)
                for (p in posts) {
                    if (p.status == "DELETED") continue
                    val rawId = p.postId.removePrefix("tt_${p.author}_").removePrefix("manual_")
                    val match = entry.name.contains(p.postId) ||
                        (rawId.length >= 8 && entry.name.contains(rawId)) ||
                        (p.filePaths.isNotBlank() && (p.filePaths.contains(entry.name) || p.filePaths.contains(uriStr)))
                    if (match) db.posts().markDeleted(p.id)
                }
            }
        }
        Storage.pruneRaKeepsakeEmptyDirs(appContext)
        reloadLibraryNow()
    }

    suspend fun syncDeletedPostsWithStorage() {
        runCatching {
            val entriesRemaining = Storage.queryLibrary(appContext)
            val remainingNames = entriesRemaining.map { it.name }.toSet()
            val remainingUris = entriesRemaining.map { it.uri.toString() }.toSet()
            val posts = db.posts().allOnce()
            for (p in posts) {
                if (p.status == "DELETED") continue
                val rawId = p.postId.removePrefix("tt_${p.author}_").removePrefix("manual_")
                val stillThere = remainingNames.any { it.contains(p.postId) || (rawId.length >= 8 && it.contains(rawId)) } ||
                    remainingUris.any { p.filePaths.contains(it) } ||
                    remainingNames.any { p.filePaths.isNotBlank() && p.filePaths.contains(it) }
                if (!stillThere) {
                    db.posts().markDeleted(p.id)
                }
            }
            val cloudDao = db.cloudUploads()
            for (row in cloudDao.allOnce()) {
                if (row.localPath !in remainingUris) {
                    val stillExists = runCatching {
                        appContext.contentResolver.openFileDescriptor(Uri.parse(row.localPath), "r")?.use { true } ?: false
                    }.getOrDefault(false)
                    if (!stillExists) {
                        cloudDao.deleteByLocalPath(row.localPath)
                    }
                }
            }
        }
    }

    suspend fun cleanupInternalTempFilesNow(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val activeNames = id.rakeepsake.work.DownloadWorker.activeTempFileNames.toSet()
        val res = Storage.cleanupStaleTempDownloads(
            appContext,
            excludeFileNames = activeNames,
            maxAgeMs = 0L,
        )
        Storage.pruneRaKeepsakeEmptyDirs(appContext)
        reloadLibraryNow()
        res
    }
}
