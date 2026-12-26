package com.looker.droidify.work

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.looker.droidify.datastore.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import java.io.IOException
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AutoBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    sealed interface BackupOutcome {
        data object Success : BackupOutcome
        data object TransientFailure : BackupOutcome
        data object PermanentFailure : BackupOutcome
    }

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val backupMutex = Mutex()
    @Volatile
    private var loaded = false

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _treeUri = MutableStateFlow<String?>(null)
    val treeUri: StateFlow<String?> = _treeUri.asStateFlow()

    private val json = Json {
        encodeDefaults = true
        prettyPrint = false
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            _enabled.value = prefs.getBoolean(KEY_ENABLED, false)
            _treeUri.value = prefs.getString(KEY_TREE_URI, null)
            loaded = true
        }
    }

    suspend fun initialize() {
        if (loaded) return
        withContext(Dispatchers.IO) {
            ensureLoaded()
        }
    }

    fun isEnabled(): Boolean {
        ensureLoaded()
        return _enabled.value && !_treeUri.value.isNullOrBlank()
    }

    fun setEnabled(enabled: Boolean) {
        ensureLoaded()
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        _enabled.value = enabled
    }

    suspend fun setTreeUri(uri: Uri?) = withContext(Dispatchers.IO) {
        ensureLoaded()
        val oldRaw = _treeUri.value
        val newRaw = uri?.toString()
        if (oldRaw != null && oldRaw != newRaw) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(oldRaw),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: SecurityException) {
                Log.w(TAG, "Failed to persist URI permission", e)
            }
        }
        prefs.edit().putString(KEY_TREE_URI, newRaw).apply()
        _treeUri.value = newRaw
    }

    fun getFolderDisplayName(rawUri: String? = _treeUri.value): String? {
        ensureLoaded()
        if (rawUri.isNullOrBlank()) return null
        val segment = Uri.parse(rawUri).lastPathSegment ?: return rawUri
        return segment.substringAfter(':', segment)
    }

    internal fun filterBackupEntries(
        entries: List<Triple<String, String, String?>>,
    ): List<Pair<String, String>> = buildList {
        for ((name, docId, mimeType) in entries) {
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) continue
            if (BACKUP_FILE_REGEX.matches(name)) {
                add(name to docId)
            }
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun performBackup(settings: Settings): BackupOutcome = withContext(Dispatchers.IO) {
        backupMutex.withLock {
            ensureLoaded()
            val rawUri = _treeUri.value
            if (!_enabled.value) return@withLock BackupOutcome.Success
            if (rawUri.isNullOrBlank()) return@withLock BackupOutcome.PermanentFailure

            val treeUri = Uri.parse(rawUri)
            val resolver = context.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val treeDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)

            val dateStr = LocalDate.now().toString()
            val todayFileName = "$BACKUP_PREFIX$dateStr$BACKUP_SUFFIX"

            try {
                val rawEntries = mutableListOf<Triple<String, String, String?>>()
                resolver.query(
                    childrenUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    ),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val docId = cursor.getString(idIdx) ?: continue
                        val name = cursor.getString(nameIdx) ?: continue
                        val mimeType = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) {
                            cursor.getString(mimeIdx)
                        } else {
                            null
                        }
                        rawEntries.add(Triple(name, docId, mimeType))
                    }
                }
                val existingBackups = filterBackupEntries(rawEntries)

                val existingTodayDocId = existingBackups.firstOrNull { it.first == todayFileName }?.second
                val targetDocUri = if (existingTodayDocId != null) {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, existingTodayDocId)
                } else {
                    DocumentsContract.createDocument(resolver, treeDocUri, "application/json", todayFileName)
                } ?: return@withLock BackupOutcome.PermanentFailure

                resolver.openOutputStream(targetDocUri, "wt")?.use { out ->
                    json.encodeToStream(settings, out)
                } ?: return@withLock BackupOutcome.TransientFailure

                // Prune oldest backups beyond MAX_BACKUPS (keep today's file + newest N-1)
                existingBackups
                    .filter { it.first != todayFileName }
                    .sortedByDescending { it.first }
                    .drop(MAX_BACKUPS - 1)
                    .forEach { (_, docId) ->
                        runCatching {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            DocumentsContract.deleteDocument(resolver, docUri)
                        }.onFailure { e ->
                            Log.w(TAG, "Failed to prune old backup $docId", e)
                        }
                    }

                Log.i(TAG, "Auto-backup written to $todayFileName")
                BackupOutcome.Success
            } catch (e: SecurityException) {
                Log.e(TAG, "Auto-backup permission lost", e)
                BackupOutcome.PermanentFailure
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "Auto-backup folder invalid", e)
                BackupOutcome.PermanentFailure
            } catch (e: IOException) {
                Log.w(TAG, "Auto-backup transient I/O failure", e)
                BackupOutcome.TransientFailure
            } catch (e: Exception) {
                Log.e(TAG, "Auto-backup failed", e)
                BackupOutcome.TransientFailure
            }
        }
    }

    companion object {
        private const val TAG = "AutoBackupManager"
        private const val PREFS_NAME = "auto_backup_prefs"
        private const val KEY_ENABLED = "auto_backup_enabled"
        private const val KEY_TREE_URI = "auto_backup_tree_uri"
        private const val BACKUP_PREFIX = "droidify-backup-"
        private const val BACKUP_SUFFIX = ".json"
        private const val MAX_BACKUPS = 7
        private val BACKUP_FILE_REGEX = Regex("""^droidify-backup-\d{4}-\d{2}-\d{2}\.json$""")
    }
}
