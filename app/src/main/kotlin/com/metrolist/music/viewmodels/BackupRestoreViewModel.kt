/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.viewmodels

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.metrolist.innertube.utils.parseCookieString
import com.metrolist.innertube.utils.sha1
import com.metrolist.music.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.metrolist.music.catalog.VkExclusions
import com.metrolist.music.constants.DataSyncIdKey
import com.metrolist.music.constants.InnerTubeCookieKey
import com.metrolist.music.constants.VisitorDataKey
import com.metrolist.music.db.InternalDatabase
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.ArtistEntity
import com.metrolist.music.db.entities.Song
import com.metrolist.music.db.entities.SongEntity
import com.metrolist.music.extensions.div
import com.metrolist.music.extensions.tryOrNull
import com.metrolist.music.extensions.zipInputStream
import com.metrolist.music.extensions.zipOutputStream
import com.metrolist.music.playback.MusicService
import com.metrolist.music.playback.MusicService.Companion.PERSISTENT_QUEUE_FILE
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.reportException
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.zip.ZipEntry
import javax.inject.Inject

data class BackupPreviewInfo(
    val hasAuthData: Boolean = false,
    val accountName: String? = null,
    val accountEmail: String? = null,
    val accountImageUrl: String? = null,
    val cookie: String? = null,
)

data class CsvImportState(
    val previewRows: List<List<String>> = emptyList(),
    val artistColumnIndex: Int = 0,
    val titleColumnIndex: Int = 1,
    val urlColumnIndex: Int = -1,
    val hasHeader: Boolean = true,
)

data class ConvertedSongLog(
    val title: String,
    val artists: String,
)

@HiltViewModel
class BackupRestoreViewModel @Inject constructor(
    val database: MusicDatabase,
) : ViewModel() {
    private val accountFiles = setOf(VkExclusions.XML, "$SAVED_TRACKS.xml", "like_owners.xml")

    fun backup(context: Context, uri: Uri, onSaved: (() -> Unit)? = null) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    transferLock.withLock { writeBackup(context.applicationContext, uri) }
                }
            }.onSuccess {
                if (onSaved != null) onSaved()
                else Toast.makeText(context, R.string.backup_create_success, Toast.LENGTH_SHORT).show()
            }.onFailure {
                reportException(it)
                Toast.makeText(context, R.string.backup_create_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun checkpoint() {
        database.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { cursor ->
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) { "Could not checkpoint the library" }
        }
    }

    private suspend fun writeBackup(context: Context, uri: Uri) {
        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val settings = context.filesDir / "datastore" / SETTINGS_FILENAME
        BackupStaging(context.noBackupFilesDir).use { stage ->
            // No content-provider I/O or database waits under the account lock.
            // If a heart or an account changes while the snapshot is being made,
            // capture it again before opening the user's destination.
            val captured = (1..3).any {
                val start = context.dataStore.data.first()
                val revision = synchronized(VkExclusions) {
                    check(!VkExclusions.restoring)
                    settings.copyTo(stage.file(SETTINGS_FILENAME), overwrite = true)
                    VkExclusions.openForBackup(context).use { xml ->
                        stage.file(VkExclusions.XML).outputStream().use { xml.copyTo(it) }
                    }
                    for (name in listOf(SAVED_TRACKS, "like_owners")) {
                        check(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().commit())
                        val file = prefsDir / "$name.xml"
                        val dest = stage.file(file.name)
                        if (file.isFile) file.copyTo(dest, overwrite = true) else dest.delete()
                    }
                    VkExclusions.revision
                }
                checkpoint()
                val db = database.openHelper.writableDatabase
                db.beginTransactionNonExclusive()
                try {
                    File(checkNotNull(db.path)).copyTo(stage.file(InternalDatabase.DB_NAME), overwrite = true)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                val end = context.dataStore.data.first()
                start[com.metrolist.music.constants.VkAccessTokenKey] == end[com.metrolist.music.constants.VkAccessTokenKey] &&
                    start[com.metrolist.music.constants.VkUserIdKey] == end[com.metrolist.music.constants.VkUserIdKey] &&
                    revision == VkExclusions.revision
            }
            check(captured) { "Account changed during backup" }
            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { stream ->
                stream.buffered().zipOutputStream().use { zip ->
                    fun put(path: String, file: File) {
                        zip.putNextEntry(ZipEntry(path))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                    put(SETTINGS_FILENAME, stage.file(SETTINGS_FILENAME))
                    put(InternalDatabase.DB_NAME, stage.file(InternalDatabase.DB_NAME))
                    for (name in accountFiles) {
                        val file = stage.file(name)
                        if (file.isFile) put(PREFS_PREFIX + name, file)
                    }
                    sharedPrefsFiles(context).filter { it.name !in accountFiles }
                        .forEach { put(PREFS_PREFIX + it.name, it) }
                    com.metrolist.music.utils.PlaylistCovers.allFiles(context)
                        .forEach { put(COVERS_PREFIX + it.name, it) }
                }
            }
        }
    }

    // Parse the staged protobuf. Editing context.dataStore after replacing its
    // file would put the old account's cached preferences back on disk.
    private suspend fun prepareSettings(file: File, clearAuthData: Boolean) {
        val job = SupervisorJob()
        try {
            val staged = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
            staged.data.first()
            if (clearAuthData) staged.edit { preferences ->
                preferences.remove(InnerTubeCookieKey)
                preferences.remove(VisitorDataKey)
                preferences.remove(DataSyncIdKey)
            }
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private fun checkDatabase(file: File, currentVersion: Int) {
        android.database.sqlite.SQLiteDatabase.openDatabase(
            file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
        ).use { db ->
            check(db.version in 1..currentVersion)
            db.rawQuery("PRAGMA quick_check(1)", null).use {
                check(it.moveToFirst() && it.getString(0) == "ok")
            }
            db.rawQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('song','playlist','event')", null).use {
                check(it.moveToFirst() && it.getInt(0) == 3)
            }
        }
    }

    private fun checkXml(file: File) {
        file.inputStream().buffered().use { stream ->
            val parser = android.util.Xml.newPullParser()
            parser.setInput(stream, "UTF-8")
            check(parser.nextTag() == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "map")
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) Unit
        }
    }

    fun restore(context: Context, uri: Uri, clearAuthData: Boolean = false) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    transferLock.withLock { restoreBackup(context.applicationContext, uri, clearAuthData) }
                }
            }.onFailure {
                reportException(it)
                Timber.tag("RESTORE").e(it, "Restore failed")
                Toast.makeText(context, R.string.restore_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun restoreBackup(context: Context, uri: Uri, clearAuthData: Boolean) {
        val intent = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        BackupStaging(context.noBackupFilesDir).use { stage ->
            val files = checkNotNull(context.contentResolver.openInputStream(uri)).use {
                stage.unpack(it, SETTINGS_FILENAME, InternalDatabase.DB_NAME)
            }
            val live = database.openHelper.writableDatabase
            val path = checkNotNull(live.path)
            checkDatabase(files.getValue(InternalDatabase.DB_NAME), live.version)
            prepareSettings(files.getValue(SETTINGS_FILENAME), clearAuthData)
            val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
            val targets = linkedMapOf<File, File?>()
            for ((name, file) in files) {
                if (name.startsWith(COVERS_PREFIX)) {
                    targets[com.metrolist.music.utils.PlaylistCovers.dir(context) / file.name] = file
                } else if (name.startsWith(PREFS_PREFIX)) {
                    checkXml(file)
                    targets[prefsDir / file.name] = file
                }
            }
            // An older archive must not inherit another profile's exclusions,
            // aliases, account attribution, stale XML recovery file or WAL.
            for (name in accountFiles) targets[prefsDir / name] = files[PREFS_PREFIX + name]
            for (xml in targets.keys.filter { it.parentFile == prefsDir }) {
                targets[File(xml.path + ".bak")] = null
            }
            for (suffix in listOf("-wal", "-shm", "-journal")) targets[File(path + suffix)] = null
            targets[context.filesDir / PERSISTENT_QUEUE_FILE] = null
            targets[File(path)] = files.getValue(InternalDatabase.DB_NAME)
            targets[context.filesDir / "datastore" / SETTINGS_FILENAME] = files.getValue(SETTINGS_FILENAME)
            // Only now can any live file move. Leave the old profile intact on
            // validation failures, including a bad last entry in the ZIP.
            try {
                stage.install(targets, before = {
                    synchronized(VkExclusions) {
                        VkExclusions.beginRestore()
                        for (name in accountFiles) {
                            check(context.getSharedPreferences(name.removeSuffix(".xml"), Context.MODE_PRIVATE).edit().commit())
                        }
                    }
                    checkpoint()
                    context.stopService(Intent(context, MusicService::class.java))
                    database.close()
                }, finish = { context.startActivity(intent) })
            } catch (failure: Throwable) {
                VkExclusions.abortRestore()
                throw failure
            }
        }
        Runtime.getRuntime().exit(0)
    }

    fun previewBackup(context: Context, uri: Uri): BackupPreviewInfo {
        return runCatching {
            context.applicationContext.contentResolver.openInputStream(uri)?.use { raw ->
                raw.zipInputStream().use { inputStream ->
                    var entry = tryOrNull { inputStream.nextEntry }
                    while (entry != null) {
                        if (entry.name == SETTINGS_FILENAME) {
                            val bytes = inputStream.readBytes()
                            val content = bytes.decodeToString(throwOnInvalidSequence = false)

                            // Check for auth data (SAPISID cookie indicates logged in)
                            val hasAuthData = content.contains("SAPISID=")

                            // Extract cookie string from backup
                            val cookie = if (hasAuthData) {
                                extractCookieFromPrefs(content)
                            } else null

                            return BackupPreviewInfo(
                                hasAuthData = hasAuthData,
                                accountName = null,
                                accountEmail = null,
                                accountImageUrl = null,
                                cookie = cookie,
                            )
                        }
                        entry = tryOrNull { inputStream.nextEntry }
                    }
                }
            }
            BackupPreviewInfo()
        }.getOrElse {
            Timber.tag("BACKUP_PREVIEW").e(it, "Failed to preview backup")
            BackupPreviewInfo()
        }
    }

    private fun extractCookieFromPrefs(content: String): String? {
        // Find innerTubeCookie key and extract the cookie value.
        // The proto format has the key followed by type markers and then the string value.
        val keyMarker = "innerTubeCookie"
        val keyIndex = content.indexOf(keyMarker)
        if (keyIndex == -1) return null

        val afterKey = content.substring(keyIndex + keyMarker.length)

        // Cookie starts after some proto markers and contains semicolon-separated values.
        // Look for the first cookie key pattern like "__Secure-" or "HSID=" etc.
        val cookiePatterns = listOf("__Secure-", "HSID=", "SSID=", "SID=", "SAPISID=")
        var cookieStart = -1
        for (pattern in cookiePatterns) {
            val idx = afterKey.indexOf(pattern)
            if (idx != -1 && (cookieStart == -1 || idx < cookieStart)) {
                cookieStart = idx
            }
        }
        if (cookieStart == -1) return null

        // Find the end of the cookie (next control character or next key).
        val cookieContent = afterKey.substring(cookieStart)
        val cookieEnd = cookieContent.indexOfFirst {
            it.code < 32 && it != '\t' && it != '\n' && it != '\r'
        }

        val rawCookie = if (cookieEnd > 0) {
            cookieContent.substring(0, cookieEnd)
        } else {
            cookieContent.take(5000) // Reasonable max length
        }
        // Remove any control characters (newlines, etc.) that are invalid in HTTP headers.
        return rawCookie.replace(Regex("[\\x00-\\x1F\\x7F]"), "").trim()
    }

    suspend fun fetchAccountInfoFromBackup(cookie: String): BackupPreviewInfo? {
        return runCatching {
            // Parse cookie to get SAPISID for auth header
            val cookieMap = parseCookieString(cookie)
            val sapisid = cookieMap["SAPISID"] ?: return@runCatching null

            // Generate SAPISIDHASH auth header
            val origin = "https://music.youtube.com"
            val currentTime = System.currentTimeMillis() / 1000
            val sapisidHash = sha1("$currentTime $sapisid $origin")
            val authHeader = "SAPISIDHASH ${currentTime}_$sapisidHash"

            val client = OkHttpClient()
            val requestBody = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"1.20240101.01.00"}}}"""
                .toRequestBody("application/json".toMediaType())

            val request = Request.Builder()
                .url("https://music.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false")
                .post(requestBody)
                .header("Cookie", cookie)
                .header("Authorization", authHeader)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .build()

            val response = client.newCall(request).execute()
            val responseBody = response.body?.string() ?: return@runCatching null

            // Parse the JSON response
            val json = Json { ignoreUnknownKeys = true }
            val jsonResponse = json.parseToJsonElement(responseBody).jsonObject

            // Navigate to activeAccountHeaderRenderer
            val header = jsonResponse["actions"]
                ?.jsonArray?.getOrNull(0)
                ?.jsonObject?.get("openPopupAction")
                ?.jsonObject?.get("popup")
                ?.jsonObject?.get("multiPageMenuRenderer")
                ?.jsonObject?.get("header")
                ?.jsonObject?.get("activeAccountHeaderRenderer")
                ?.jsonObject

            if (header != null) {
                val name = header["accountName"]
                    ?.jsonObject?.get("runs")
                    ?.jsonArray?.getOrNull(0)
                    ?.jsonObject?.get("text")
                    ?.jsonPrimitive?.content

                val email = header["email"]
                    ?.jsonObject?.get("runs")
                    ?.jsonArray?.getOrNull(0)
                    ?.jsonObject?.get("text")
                    ?.jsonPrimitive?.content

                val thumbnailUrl = header["accountPhoto"]
                    ?.jsonObject?.get("thumbnails")
                    ?.jsonArray?.getOrNull(0)
                    ?.jsonObject?.get("url")
                    ?.jsonPrimitive?.content

                if (name != null) {
                    BackupPreviewInfo(
                        hasAuthData = true,
                        accountName = name,
                        accountEmail = email,
                        accountImageUrl = thumbnailUrl,
                        cookie = cookie,
                    )
                } else null
            } else null
        }.getOrElse {
            Timber.tag("BACKUP_PREVIEW").e(it, "Failed to fetch account info from backup")
            null
        }
    }

    fun previewCsvFile(context: Context, uri: Uri): CsvImportState {
        val previewRows = mutableListOf<List<String>>()
        val csvState: CsvImportState
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val lines = stream.bufferedReader().readLines()
                val rowsToPreview = lines.take(6).map { parseCsvLine(it) }
                previewRows.addAll(rowsToPreview)

                val hasHeader = lines.isNotEmpty() && lines[0].contains(",")
                csvState = CsvImportState(
                    previewRows = previewRows,
                    hasHeader = hasHeader,
                )
                return csvState
            }
        }.onFailure {
            reportException(it)
            Toast.makeText(context, "Failed to preview CSV file", Toast.LENGTH_SHORT).show()
        }
        return CsvImportState()
    }

    suspend fun importPlaylistFromCsv(
        context: Context,
        uri: Uri,
        columnMapping: CsvImportState,
        onProgress: (Int) -> Unit = {},
        onLogUpdate: (List<ConvertedSongLog>) -> Unit = {},
    ): ArrayList<Song> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val songs = arrayListOf<Song>()
        val recentLogs = mutableListOf<ConvertedSongLog>()

        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val lines = stream.bufferedReader().readLines()
                val startIndex = if (columnMapping.hasHeader) 1 else 0
                val totalLines = lines.size - startIndex

                lines.drop(startIndex).forEachIndexed { index, line ->
                    val parts = parseCsvLine(line)

                    if (parts.isNotEmpty()) {
                        if (columnMapping.artistColumnIndex < parts.size && columnMapping.titleColumnIndex < parts.size) {
                            val title = parts[columnMapping.titleColumnIndex].trim()
                            val artistStr = parts[columnMapping.artistColumnIndex].trim()

                            if (title.isNotEmpty() && artistStr.isNotEmpty()) {
                                val artists = artistStr.split(";", ",").map { it.trim() }
                                    .filter { it.isNotEmpty() }
                                    .map { ArtistEntity(id = "", name = it) }

                                val mockSong = Song(
                                    song = SongEntity(
                                        id = "",
                                        title = title,
                                    ),
                                    artists = artists,
                                )
                                songs.add(mockSong)

                                val logEntry = ConvertedSongLog(
                                    title = title,
                                    artists = artists.joinToString(", ") { it.name },
                                )
                                recentLogs.add(0, logEntry)
                                if (recentLogs.size > 3) {
                                    recentLogs.removeAt(recentLogs.size - 1)
                                }
                                onLogUpdate(recentLogs.toList())
                            }
                        }
                    }

                    val progress = ((index + 1) * 100) / totalLines
                    onProgress(progress)
                }
            }
        }.onFailure {
            reportException(it)
        }

        songs
    }

    suspend fun importPlaylistFromCsv(context: Context, uri: Uri): ArrayList<Song> {
        return importPlaylistFromCsv(context, uri, CsvImportState())
    }

    private fun parseCsvLine(line: String): List<String> {
        val result = mutableListOf<String>()
        var current = StringBuilder()
        var inQuotes = false

        for (char in line) {
            when {
                char == '"' -> inQuotes = !inQuotes
                char == ',' && !inQuotes -> {
                    result.add(current.toString())
                    current = StringBuilder()
                }
                else -> current.append(char)
            }
        }
        result.add(current.toString())
        return result.map { it.trim().trim('"') }
    }

    fun loadM3UOnline(
        context: Context,
        uri: Uri,
    ): ArrayList<Song> {
        val songs = ArrayList<Song>()

        runCatching {
            context.applicationContext.contentResolver.openInputStream(uri)?.use { stream ->
                val lines = stream.bufferedReader().readLines()
                if (lines.isNotEmpty() && lines.first().startsWith("#EXTM3U")) {
                    lines.forEachIndexed { _, rawLine ->
                        if (rawLine.startsWith("#EXTINF:")) {
                            val artists =
                                rawLine.substringAfter("#EXTINF:").substringAfter(',').substringBefore(" - ").split(';')
                            val title = rawLine.substringAfter("#EXTINF:").substringAfter(',').substringAfter(" - ")

                            val mockSong = Song(
                                song = SongEntity(
                                    id = "",
                                    title = title,
                                ),
                                artists = artists.map { ArtistEntity("", it) },
                            )
                            songs.add(mockSong)
                        }
                    }
                }
            }
        }

        if (songs.isEmpty()) {
            Toast.makeText(
                context,
                "No songs found. Invalid file, or perhaps no song matches were found.",
                Toast.LENGTH_SHORT
            ).show()
        }
        return songs
    }

    companion object {
        const val SETTINGS_FILENAME = "settings.preferences_pb"

        private const val SAVED_TRACKS = "vk_saved_tracks"
        private val transferLock = Mutex()

        /** The app's own SharedPreferences files inside a backup. */
        const val PREFS_PREFIX = "shared_prefs/"

        /** Own playlist cover pictures inside a backup. */
        const val COVERS_PREFIX = "covers/"

        /** SharedPreferences worth carrying over (not the WebView's or libraries' caches). */
        fun sharedPrefsFiles(context: Context): List<java.io.File> =
            java.io.File(context.applicationInfo.dataDir, "shared_prefs")
                .listFiles { f -> f.isFile && f.name.endsWith(".xml") && !f.name.startsWith("WebView") && !f.name.startsWith("com.google") }
                ?.toList()
                .orEmpty()
    }
}
