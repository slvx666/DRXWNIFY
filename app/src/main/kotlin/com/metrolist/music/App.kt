/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.StrictMode
import android.widget.Toast
import androidx.datastore.preferences.core.edit
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.allowHardware
import coil3.request.crossfade
import kotlin.coroutines.cancellation.CancellationException
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.YouTubeLocale
import com.metrolist.kugou.KuGou
import com.metrolist.lastfm.LastFM
import com.metrolist.spotify.Spotify
import com.metrolist.spotify.SpotifyAuth
import com.metrolist.music.BuildConfig
import com.metrolist.music.constants.*
import com.metrolist.music.di.ApplicationScope
import com.metrolist.music.extensions.toEnum
import com.metrolist.music.extensions.toInetSocketAddress
import com.metrolist.music.utils.AnrWatchdog
import com.metrolist.music.utils.CrashHandler
import com.metrolist.music.utils.CrashReporter
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.utils.SpotifyHashSync
import com.metrolist.music.utils.SpotifyTokenManager
import com.metrolist.music.utils.cipher.CipherDeobfuscator
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import com.metrolist.music.utils.installPreferencesSnapshotCollector
import com.metrolist.music.utils.reportException
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import timber.log.Timber
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.Locale
import javax.inject.Inject

@HiltAndroidApp
class App :
    Application(),
    SingletonImageLoader.Factory {
    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    @Inject
    lateinit var database: MusicDatabase

    override fun onCreate() {
        super.onCreate()

        if (BuildConfig.DEBUG) {
            // Logs main-thread disk/network I/O and leaked resources to logcat so ANR
            // regressions are visible while developing. penaltyLog() only — never death,
            // to avoid crashing developers on pre-existing violations while we migrate
            // away from blocking DataStore reads.
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectLeakedRegistrationObjects()
                    .penaltyLog()
                    .build()
            )
        }

        // Install crash handler first. CrashReporter must be initialized before
        // CrashHandler so the uncaught-exception path can post to GitHub Issues.
        CrashReporter.init(this)
        CrashHandler.install(this)
        AnrWatchdog.start()

        // Initialize cipher deobfuscator for WEB_REMIX streaming
        CipherDeobfuscator.initialize(this)

        Timber.plant(Timber.DebugTree())

        // Hearts with their times, for the month's "top by likes" (see LikeJournal).
        com.metrolist.music.catalog.LikeJournal.init(this)
        com.metrolist.music.catalog.LikeOwners.init(this)

        // Start mirroring DataStore into an in-memory snapshot so subsequent synchronous
        // `dataStore.get(...)` calls (used in Composables and Service lifecycle) don't
        // hit disk. Kicked off before any other initialization so the snapshot is
        // populated as early as possible.
        installPreferencesSnapshotCollector(applicationScope, dataStore)
        applicationScope.launch(Dispatchers.IO) { com.metrolist.music.utils.IconUtils.ensureLauncherEntry(this@App) }

        // Seed the context-free resolver holder from the saved preference so strict/loose
        // matching behaves correctly from the first resolve after a cold start.
        com.metrolist.music.resolver.ResolverPreferences.looseMatch =
            dataStore.get(com.metrolist.music.constants.SpotifyLooseMatchKey, false)
        com.metrolist.music.resolver.ResolverPreferences.qobuzFallback =
            dataStore.get(com.metrolist.music.constants.SpotifyQobuzFallbackKey, true)
        // Audio fallback providers (all enabled by default) are kept in sync with the settings.
        applicationScope.launch(Dispatchers.IO) {
            dataStore.data.collect { prefs ->
                com.metrolist.music.resolver.ResolverPreferences.apply {
                    looseMatch = prefs[com.metrolist.music.constants.SpotifyLooseMatchKey] ?: false
                    youtubeEnabled = prefs[com.metrolist.music.constants.AudioSourceYouTubeKey] ?: true
                    qobuzFallback = prefs[com.metrolist.music.constants.AudioSourceQobuzKey] ?: true
                    vkEnabled = prefs[com.metrolist.music.constants.AudioSourceVkKey] ?: true
                    soundCloudEnabled = prefs[com.metrolist.music.constants.AudioSourceSoundCloudKey] ?: true
                    bandcampEnabled = prefs[com.metrolist.music.constants.AudioSourceBandcampKey] ?: true
                    audiusEnabled = prefs[com.metrolist.music.constants.AudioSourceAudiusKey] ?: true
                    soulseekEnabled = prefs[com.metrolist.music.constants.AudioSourceSoulseekKey] ?: true
                    losslessEnabled = prefs[com.metrolist.music.constants.AudioSourceLosslessKey] ?: true
                    com.metrolist.music.resolver.VkMusic.ownAccount =
                        !prefs[com.metrolist.music.constants.VkAccessTokenKey].isNullOrBlank()
                    com.metrolist.music.resolver.VkMusic.likesToAccount =
                        prefs[com.metrolist.music.constants.VkLikesToAccountKey] ?: true
                    pickMode = if (prefs[com.metrolist.music.constants.AudioQualityKey] == com.metrolist.music.constants.AudioQuality.LOW.name) {
                        com.metrolist.music.constants.SourcePickMode.SPEED
                    } else prefs[com.metrolist.music.constants.SourcePickModeKey]
                        ?.let { runCatching { com.metrolist.music.constants.SourcePickMode.valueOf(it) }.getOrNull() }
                        ?: com.metrolist.music.constants.SourcePickMode.AUTO
                    order = com.metrolist.music.resolver.AudioProviderId.parseOrder(
                        prefs[com.metrolist.music.constants.AudioSourceOrderKey],
                    )
                }
            }
        }
        com.metrolist.music.playback.ForYouSeen.init(this)
        com.metrolist.music.playback.RecentlyPlayed.init(this)
        com.metrolist.music.playback.LibraryRecents.init(this)
        // Playlists imported before the fix were saved without the bookmark the library needs.
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                database.openHelper.writableDatabase.execSQL(
                    "UPDATE playlist SET bookmarkedAt = " + System.currentTimeMillis() +
                        " WHERE bookmarkedAt IS NULL AND browseId IS NULL AND isEditable = 1",
                )
            }
        }
        // 2.2.0: the separate "audio quality" setting is gone (it only lowered YouTube's stream and
        // was mistaken for the source choice); YouTube always streams its best, and everyone starts
        // on the new Auto source choice once.
        applicationScope.launch(Dispatchers.IO) {
            // Tracks matched once (often to YouTube before VK was linked) were never asked of the
            // other sources again: each is compared with every source once more on its next play,
            // and a better version found is kept from then on.
            // Bitrates guessed from the start of VK streams were often wrong (255 for 128 kbps files):
            // forgotten once, so versions get measured by their real size.
            val bitratesReset = androidx.datastore.preferences.core.booleanPreferencesKey("bitratesBySize220")
            if (dataStore.data.first()[bitratesReset] != true) {
                getSharedPreferences("version_bitrates", MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("better_checked", MODE_PRIVATE).edit().clear().apply()
                dataStore.edit { it[bitratesReset] = true }
            }
            val recheck = androidx.datastore.preferences.core.booleanPreferencesKey("sourcesRecheck220c")
            if (dataStore.data.first()[recheck] != true) {
                getSharedPreferences("quality_checked", MODE_PRIVATE).edit().clear().apply()
                getSharedPreferences("better_checked", MODE_PRIVATE).edit().clear().apply()
                dataStore.edit { it[recheck] = true }
            }
            val migrated = androidx.datastore.preferences.core.booleanPreferencesKey("qualityModes220")
            dataStore.edit { prefs ->
                if (prefs[migrated] != true) {
                    prefs[com.metrolist.music.constants.AudioQualityKey] = com.metrolist.music.constants.AudioQuality.HIGH.name
                    prefs[com.metrolist.music.constants.SourcePickModeKey] = com.metrolist.music.constants.SourcePickMode.AUTO.name
                    prefs[migrated] = true
                }
            }
        }
        com.metrolist.music.resolver.SharedVk.init(this)
        com.metrolist.music.utils.RemoteConfig.start(this)
        // Bitrates that used to be assumed (320 kbps for VK / Audius streams) are forgotten once:
        // they are measured from the audio instead now.
        applicationScope.launch(Dispatchers.IO) {
            val flags = getSharedPreferences("migrations", MODE_PRIVATE)
            if (!flags.getBoolean("assumed_bitrates_cleared", false)) {
                runCatching {
                    database.openHelper.writableDatabase.execSQL(
                        "UPDATE format SET bitrate = 0 WHERE itag = -1 AND bitrate = 320000",
                    )
                    flags.edit().putBoolean("assumed_bitrates_cleared", true).apply()
                }
            }
            // Measurements thrown off by stray "frames" in tags ("444 kbps · MP3 · 8 kHz"): forgotten
            // once, read again from the audio.
            if (!flags.getBoolean("stray_frames_cleared", false)) {
                runCatching {
                    database.openHelper.writableDatabase.execSQL(
                        "DELETE FROM format WHERE itag = -1 AND (sampleRate < 16000 OR (mimeType = 'audio/mpeg' AND bitrate > 330000))",
                    )
                    getSharedPreferences("version_bitrates", MODE_PRIVATE).edit().clear().apply()
                    flags.edit().putBoolean("stray_frames_cleared", true).apply()
                }
            }
        }
        com.metrolist.music.resolver.AudioFallbackEngine.init(this, database)
        com.metrolist.music.utils.CoverFix.init(database)
        applicationScope.launch(Dispatchers.IO) {
            runCatching { com.metrolist.music.resolver.VkMusic.loadSavedTracks(this@App) }
        }
        com.metrolist.music.resolver.AudioFallbackEngine.onYouTubeVideoUnplayable = { videoId ->
            // A downloaded track keeps its link to the catalog whatever YouTube says: its file is
            // stored under this id, and without the link the album no longer saw it as downloaded.
            if (videoId !in com.metrolist.music.utils.DownloadExportState.exported.value) {
                applicationScope.launch(Dispatchers.IO) {
                    com.metrolist.music.playback.SpotifyYouTubeMapper.forgetYouTubeVideo(database, videoId)
                }
            }
        }
        // Metadata/library catalog: Spotify and/or Yandex Music, per the connected accounts.
        com.metrolist.music.catalog.Catalog.setCacheDir(cacheDir)
        com.metrolist.music.catalog.Catalog.setPinnedDir(filesDir)
        com.metrolist.music.playback.BlockedTracks.init(this)
        com.metrolist.music.catalog.LibraryCache.setDir(cacheDir)
        com.metrolist.music.catalog.LikedSongsCache.setDir(cacheDir)
        com.metrolist.music.utils.UpdateCheckReceiver.schedule(this)
        com.metrolist.music.portrait.Genres.init(this)
        com.metrolist.music.portrait.RadioPlays.init(this)
        applicationScope.launch(Dispatchers.IO) {
            com.metrolist.music.home.HomeFeed.init(this@App)
            com.metrolist.music.catalog.LibraryPins.init(this@App)
            com.metrolist.music.genre.GenrePlaylists.init(this@App)
        }
        com.metrolist.music.friends.FriendLikesSync.init(this, database)
        com.metrolist.music.friends.FriendsHub.init(this, database)
        com.metrolist.music.friends.ChatHub.init(this)
        com.metrolist.music.push.Push.init(this)
        com.metrolist.music.catalog.Catalog.init(dataStore, applicationScope, getString(R.string.liked_songs))
        com.metrolist.music.catalog.CrossCatalog.init(this, applicationScope)
        com.metrolist.music.catalog.LocalLikes.init(this, database)
        com.metrolist.music.catalog.VkCatalog.init(this)
        com.metrolist.music.playback.RemotePlaylists.init(this, database)
        com.metrolist.music.catalog.ServiceStats.init(this)
        com.metrolist.music.catalog.AccountLikes.init(this)

        // تهيئة إعدادات التطبيق عند الإقلاع
        applicationScope.launch {
            initializeSettings()
            observeSettingsChanges()
        }
    }

    private suspend fun initializeSettings() {
        val settings = dataStore.data.first()
        val locale = Locale.getDefault()
        val languageTag = locale.language

        YouTube.locale =
            YouTubeLocale(
                gl =
                    settings[ContentCountryKey]?.takeIf { it != SYSTEM_DEFAULT }
                        ?: locale.country.takeIf { it in CountryCodeToName }
                        ?: "US",
                hl =
                    settings[ContentLanguageKey]?.takeIf { it != SYSTEM_DEFAULT }
                        ?: locale.language.takeIf { it in LanguageCodeToName }
                        ?: languageTag.takeIf { it in LanguageCodeToName }
                        ?: "en",
            )

        if (languageTag == "zh-TW") {
            KuGou.useTraditionalChinese = true
        }

        // Initialize LastFM with API keys from BuildConfig (GitHub Secrets)
        LastFM.initialize(
            apiKey = BuildConfig.LASTFM_API_KEY.takeIf { it.isNotEmpty() } ?: "",
            secret = BuildConfig.LASTFM_SECRET.takeIf { it.isNotEmpty() } ?: "",
        )

        com.metrolist.music.playback.SpotifyPlays.init(this)
        // Wire up Spotify API logging to Timber
        Spotify.logger = { level, message ->
            when (level) {
                "E" -> Timber.tag("SpotifyAPI").e(message)
                "W" -> Timber.tag("SpotifyAPI").w(message)
                else -> Timber.tag("SpotifyAPI").d(message)
            }
        }

        // Initialize GQL hash sync: load cached hashes immediately,
        // then always fetch fresh hashes from remote in background.
        val hashSync = SpotifyHashSync(this@App)
        hashSync.loadCachedHashes()
        applicationScope.launch(Dispatchers.IO) { hashSync.sync() }
        Spotify.onHashExpired = { operationName ->
            Timber.tag("HashSync").w("Hash expired for %s, forcing remote refresh", operationName)
            applicationScope.launch(Dispatchers.IO) { hashSync.forceRefresh() }
        }

        // Initialize centralized token manager and restore/refresh Spotify token
        SpotifyTokenManager.init(dataStore)
        applicationScope.launch(Dispatchers.IO) {
            SpotifyTokenManager.ensureAuthenticated()
        }

        // Evict Spotify↔YouTube match-cache rows older than 90 days (manual
        // overrides are preserved) so the table doesn't grow without bound.
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                database.clearOldSpotifyMatches(
                    System.currentTimeMillis() - SPOTIFY_MATCH_TTL_MS,
                )
            }.onFailure { Timber.w(it, "Failed to evict old Spotify matches") }
        }

        if (settings[ProxyEnabledKey] == true) {
            val username = settings[ProxyUsernameKey].orEmpty()
            val password = settings[ProxyPasswordKey].orEmpty()
            val type = settings[ProxyTypeKey].toEnum(defaultValue = Proxy.Type.HTTP)

            if (username.isNotEmpty() || password.isNotEmpty()) {
                if (type == Proxy.Type.HTTP) {
                    YouTube.proxyAuth = Credentials.basic(username, password)
                } else {
                    Authenticator.setDefault(
                        object : Authenticator() {
                            override fun getPasswordAuthentication(): PasswordAuthentication =
                                PasswordAuthentication(username, password.toCharArray())
                        },
                    )
                }
            }
            try {
                settings[ProxyUrlKey]?.let {
                    YouTube.proxy = Proxy(type, it.toInetSocketAddress())
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@App, getString(R.string.failed_to_parse_proxy), Toast.LENGTH_SHORT).show()
                }
                reportException(e)
            }
        }

        YouTube.useLoginForBrowse = settings[UseLoginForBrowse] ?: true

        val channel =
            NotificationChannel(
                "updates",
                getString(R.string.update_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.update_channel_desc)
            }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
        com.metrolist.music.concerts.ConcertAlerts.schedule(this)
    }

    private fun observeSettingsChanges() {
        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[VisitorDataKey] }
                .distinctUntilChanged()
                .collect { visitorData ->
                    YouTube.visitorData = visitorData?.takeIf { it != "null" }
                        ?: YouTube.visitorData().getOrNull()?.also { newVisitorData ->
                            dataStore.edit { settings ->
                                settings[VisitorDataKey] = newVisitorData
                            }
                        }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[DataSyncIdKey] }
                .distinctUntilChanged()
                .collect { dataSyncId ->
                    YouTube.dataSyncId =
                        dataSyncId?.let {
                            it.takeIf { !it.contains("||") }
                                ?: it.takeIf { it.endsWith("||") }?.substringBefore("||")
                                ?: it.substringAfter("||")
                        }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[InnerTubeCookieKey] }
                .distinctUntilChanged()
                .collect { cookie ->
                    try {
                        YouTube.cookie = cookie
                    } catch (e: Exception) {
                        Timber.e(e, "Could not parse cookie. Clearing existing cookie.")
                        forgetAccount(this@App)
                    }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { Triple(it[ContentCountryKey], it[ContentLanguageKey], it[AppLanguageKey]) }
                .distinctUntilChanged()
                .collect { (contentCountry, contentLanguage, appLanguage) ->
                    val systemLocale = Locale.getDefault()
                    val effectiveAppLocale =
                        appLanguage
                            ?.takeUnless { it == SYSTEM_DEFAULT }
                            ?.let { Locale.forLanguageTag(it) }
                            ?: systemLocale

                    YouTube.locale =
                        YouTubeLocale(
                            gl =
                                contentCountry?.takeIf { it != SYSTEM_DEFAULT }
                                    ?: effectiveAppLocale.country.takeIf { it in CountryCodeToName }
                                    ?: systemLocale.country.takeIf { it in CountryCodeToName }
                                    ?: "US",
                            hl =
                                contentLanguage?.takeIf { it != SYSTEM_DEFAULT }
                                    ?: effectiveAppLocale.toLanguageTag().takeIf { it in LanguageCodeToName }
                                    ?: effectiveAppLocale.language.takeIf { it in LanguageCodeToName }
                                    ?: "en",
                        )
                }
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val cacheSize =
            runBlocking {
                dataStore.data.map { it[MaxImageCacheSizeKey] ?: 512 }.first()
            }
        return ImageLoader
            .Builder(this)
            .apply {
                components {
                    add(CrashSafeInterceptor)
                    // Animated stickers (WebP/GIF) in chats: Android 9+ decodes them itself.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) add(coil3.gif.AnimatedImageDecoder.Factory()) else add(coil3.gif.GifDecoder.Factory())
                    // Spotify pictures by an address that answers without a VPN (see SpotifyImageCdn),
                    // and a stalled download gives up instead of keeping a placeholder for good.
                    add(
                        coil3.network.okhttp.OkHttpNetworkFetcherFactory(
                            callFactory = {
                                okhttp3.OkHttpClient.Builder()
                                    .addInterceptor(com.metrolist.music.utils.SpotifyImageCdn)
                                    .callTimeout(IMAGE_CALL_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
                                    .build()
                            },
                        ),
                    )
                }
                crossfade(true)
                allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                // Memory cache for fast image loading (prevents network requests on recomposition)
                memoryCache {
                    MemoryCache
                        .Builder()
                        .maxSizePercent(context, 0.25)
                        .build()
                }
                if (cacheSize == 0) {
                    diskCachePolicy(CachePolicy.DISABLED)
                } else {
                    diskCache(
                        DiskCache
                            .Builder()
                            .directory(cacheDir.resolve("coil"))
                            .maxSizeBytes(cacheSize * 1024 * 1024L)
                            .build(),
                    )
                    // Allow reading from disk cache as fallback when network is unavailable
                    networkCachePolicy(CachePolicy.ENABLED)
                }
            }.build()
    }

    private object CrashSafeInterceptor : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
            try {
                chain.proceed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "Coil image load failed; swallowing to prevent app crash")
                ErrorResult(image = null, request = chain.request, throwable = e)
            }
    }

    companion object {
        /** A picture's whole download at most (a throttled address otherwise hangs it for good). */
        private const val IMAGE_CALL_TIMEOUT_SEC = 30L

        /** Spotify match-cache rows older than this are evicted on startup. */
        private const val SPOTIFY_MATCH_TTL_MS = 90L * 24 * 60 * 60 * 1000 // 90 days

        suspend fun forgetAccount(context: Context) {
            Timber.d("forgetAccount: Starting logout process")

            // Clear DataStore preferences
            Timber.d("forgetAccount: Clearing DataStore preferences")
            context.dataStore.edit { settings ->
                settings.remove(InnerTubeCookieKey)
                settings.remove(VisitorDataKey)
                settings.remove(DataSyncIdKey)
                settings.remove(AccountNameKey)
                settings.remove(AccountEmailKey)
                settings.remove(AccountChannelHandleKey)
            }
            Timber.d("forgetAccount: DataStore preferences cleared")

            // Immediately clear YouTube object's auth state
            Timber.d("forgetAccount: Clearing YouTube object auth state")
            Timber.d(
                "forgetAccount: Before - cookie=${YouTube.cookie?.take(
                    50,
                )}, visitorData=${YouTube.visitorData?.take(20)}, dataSyncId=${YouTube.dataSyncId?.take(20)}",
            )
            YouTube.cookie = null
            YouTube.visitorData = null
            YouTube.dataSyncId = null
            Timber.d(
                "forgetAccount: After - cookie=${YouTube.cookie}, visitorData=${YouTube.visitorData}, dataSyncId=${YouTube.dataSyncId}",
            )

            // Clear WebView cookies to prevent auto-relogin
            Timber.d("forgetAccount: Clearing WebView CookieManager")
            withContext(Dispatchers.Main) {
                android.webkit.CookieManager.getInstance().apply {
                    removeAllCookies { removed ->
                        Timber.d("forgetAccount: CookieManager.removeAllCookies callback: removed=$removed")
                    }
                    flush()
                }
            }
            Timber.d("forgetAccount: Logout process complete")
        }
    }
}
