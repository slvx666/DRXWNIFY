/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.resolver

import android.content.Context
import android.util.LruCache
import androidx.datastore.preferences.core.edit
import com.metrolist.music.constants.QobuzAudioQuality
import com.metrolist.music.constants.QobuzAudioQualityKey
import com.metrolist.music.constants.QobuzBackend
import com.metrolist.music.constants.QobuzBackendKey
import com.metrolist.music.constants.QobuzCountryKey
import com.metrolist.music.constants.SoundCloudClientIdKey
import com.metrolist.music.constants.VkAccessTokenKey
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.AudioFallbackMatchEntity
import com.metrolist.music.db.entities.Song
import com.metrolist.music.extensions.toEnum
import com.metrolist.music.playback.SpotifyMetadataRegistry
import com.metrolist.music.qobuz.QobuzAudioProvider
import com.metrolist.music.resolver.providers.QobuzFallbackProvider
import com.metrolist.music.resolver.providers.SoundCloudAudioProvider
import com.metrolist.music.resolver.providers.VkAudioProvider
import com.metrolist.music.resolver.providers.YouTubeAudioProvider
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first

/**
 * Process-wide entry point of the audio fallback system.
 *
 *  - [resolve]: find where a catalog track's audio lives (cache → parallel race), remembering every
 *    confirmed provider match.
 *  - [streamPlan]: turn a media id into something playable right now, switching to an alternate
 *    provider / another upload (or a fresh race) when the stored one fails. Used by playback AND
 *    downloads.
 *
 * Metadata never flows back from providers: the catalog track stays authoritative, providers only
 * contribute a stream. Every decision is written to [AudioDiagnostics].
 */
object AudioFallbackEngine {
    /** A remembered winner is reused without racing again for this long. */
    private const val SELECTION_TTL_MS = 3L * 24 * 60 * 60 * 1000

    /**
     * Recent "no provider has it" results, so re-opening a list doesn't re-search unplayable tracks.
     * Kept short: providers report a dropped connection as "no match", and a long-remembered miss
     * made a track unplayable for minutes after the network came back.
     */
    private const val MISS_TTL_MS = 90L * 1000

    private lateinit var appContext: Context
    private lateinit var database: MusicDatabase
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** A later-found version is only "better" with at least this many more kbps. */
    private const val MIN_UPGRADE_KBPS = 16

    /** Other credited artists a track found nowhere is searched under. */
    private const val MAX_OTHER_ARTISTS = 2

    private const val UNANSWERED_TTL_MS = 30L * 60 * 1000

    /** After a network change, so a VPN coming up has settled before YouTube is asked. */
    private const val REGION_CHECK_DELAY_MS = 4_000L

    /** The sources still searching when a winner is chosen finish on [scope] (see [onLateAnswers]). */
    private val racer by lazy { ParallelAudioResolver(background = scope) }
    private val misses = LruCache<String, Long>(512)

    /** Searches that came back empty only because a source failed to answer (see [sourcesDidNotAnswer]). */
    private val unanswered = LruCache<String, Long>(2048)

    /** Winners resolved in this process, keyed by catalog id (skips even the DB read). */
    private val memory = LruCache<String, ProviderMatch>(1024)

    /** Callback that drops a cached catalog→YouTube match whose video turned out unplayable. */
    @Volatile
    var onYouTubeVideoUnplayable: ((videoId: String) -> Unit)? = null

    fun init(context: Context, database: MusicDatabase) {
        appContext = context.applicationContext
        this.database = database
        AudioDiagnostics.init(appContext)
        // A revoked VK login is said once, plainly: VK simply gave nothing before, with no hint why.
        com.metrolist.music.resolver.providers.VkTokenHealth.isOwnToken = { token ->
            token == appContext.dataStore.get(VkAccessTokenKey, "")
        }
        com.metrolist.music.resolver.providers.VkTokenHealth.onOwnLoginRevoked = {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(appContext, com.metrolist.music.R.string.vk_login_revoked, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        scope.launch {
            // Signing in again gives a new token: the warning goes away by itself.
            var lastToken: String? = null
            appContext.dataStore.data.collect { prefs ->
                val token = prefs[VkAccessTokenKey].orEmpty()
                // A new VK login: tracks matched without VK get a fresh look.
                if (lastToken != null && token != lastToken && token.isNotEmpty()) forgetBetterChecks()
                lastToken = token
                com.metrolist.music.resolver.providers.VkTokenHealth.ownLoginRevoked.value =
                    token.isNotEmpty() && com.metrolist.music.resolver.providers.VkTokenHealth.isRevoked(token)
            }
        }
        // A new network (VPN back up, Wi-Fi ↔ mobile) may well find what the previous one couldn't.
        runCatching {
            appContext.getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) {
                        forgetMisses()
                        com.metrolist.music.playback.datasource.CdnHosts.forgetAll()
                        // A VPN switched on or off changes the country YouTube sees.
                        scope.launch {
                            kotlinx.coroutines.delay(REGION_CHECK_DELAY_MS)
                            com.metrolist.music.utils.YouTubeRegion.refresh(force = true)
                        }
                    }
                })
        }
    }

    private val probeClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /**
     * Whether the internet answers at all. Providers turn network errors into "no match", so an
     * empty race is only trusted (and remembered) when it is.
     */
    private fun networkLooksUp(): Boolean = NETWORK_PROBES.any { url ->
        runCatching {
            probeClient.newCall(okhttp3.Request.Builder().url(url).head().build()).execute().use { it.code < 500 }
        }.getOrDefault(false)
    }

    private val NETWORK_PROBES = listOf("https://www.gstatic.com/generate_204", "https://ya.ru/")

    private val providers: Map<AudioProviderId, AudioProvider> by lazy {
        listOf(
            YouTubeAudioProvider(),
            VkAudioProvider(
                // The user's own login, else the shared test account from the remote config.
                token = { SharedVk.tokenFor(appContext.dataStore.get(VkAccessTokenKey, "")) },
                allowTrack = { trackId -> SharedVk.allowTrack(appContext.dataStore.get(VkAccessTokenKey, ""), trackId) },
                hasTracksLeft = { SharedVk.hasTracksLeft(appContext.dataStore.get(VkAccessTokenKey, "")) },
                userId = { appContext.dataStore.get(com.metrolist.music.constants.VkUserIdKey, "") },
            ),
            com.metrolist.music.resolver.providers.BandcampAudioProvider(),
            com.metrolist.music.resolver.providers.LosslessMirrorProvider(),
            com.metrolist.music.resolver.providers.AudiusAudioProvider(),
            com.metrolist.music.resolver.providers.SoulseekAudioProvider(
                credentials = {
                    val user = appContext.dataStore.get(com.metrolist.music.constants.SoulseekUsernameKey, "")
                    val pass = appContext.dataStore.get(com.metrolist.music.constants.SoulseekPasswordKey, "")
                    if (user.isNotBlank() && pass.isNotBlank()) user to pass else null
                },
                allowedNow = {
                    !appContext.dataStore.get(com.metrolist.music.constants.SoulseekWifiOnlyKey, true) || isUnmeteredNetwork()
                },
                cacheDir = { appContext.cacheDir },
            ),
            SoundCloudAudioProvider(
                loadClientId = { appContext.dataStore.get(SoundCloudClientIdKey, "") },
                saveClientId = { id -> scope.launch { appContext.dataStore.edit { it[SoundCloudClientIdKey] = id } } },
            ),
        ).associateBy { it.id }
    }

    fun provider(id: AudioProviderId): AudioProvider? = providers[id]

    private fun isUnmeteredNetwork(): Boolean {
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun qobuzSettings(): QobuzFallbackProvider.Settings {
        val backend = when (appContext.dataStore.get(QobuzBackendKey).toEnum(QobuzBackend.MONOKENNY)) {
            QobuzBackend.MONOKENNY -> QobuzAudioProvider.ResolverBackend.MONOKENNY
            QobuzBackend.JUMO -> QobuzAudioProvider.ResolverBackend.JUMO
            QobuzBackend.SQUID -> QobuzAudioProvider.ResolverBackend.SQUID
            QobuzBackend.TRYPT -> QobuzAudioProvider.ResolverBackend.TRYPT
        }
        val country = appContext.dataStore.get(QobuzCountryKey, "US").trim().uppercase()
            .takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "US"
        val quality = appContext.dataStore.get(QobuzAudioQualityKey).toEnum(QobuzAudioQuality.CD_QUALITY)
        return QobuzFallbackProvider.Settings(backend, country, QobuzAudioProvider.qualityCodeFor(quality))
    }

    private fun rank(id: AudioProviderId): Int = ResolverPreferences.order.indexOf(id).let { if (it < 0) 99 else it }

    /** Enabled providers that can work right now, in the user's order. */
    fun activeProviders(exclude: Set<AudioProviderId> = emptySet()): List<AudioProvider> =
        ResolverPreferences.order
            .filter { it !in exclude && ResolverPreferences.isEnabled(it) }
            .mapNotNull { providers[it] }
            .filter { it.isReady() }

    private fun AudioQuery.label() = "'${artists.joinToString(", ")} – $title'"

    private fun ProviderMatch.usableFor(query: AudioQuery, exclude: Set<AudioProviderId>) =
        provider !in exclude && trackId !in query.excludedTrackIds && ResolverPreferences.isEnabled(provider) &&
            providers[provider]?.isReady() == true &&
            failedUploads.get(trackId)?.let { System.currentTimeMillis() - it > FAILED_UPLOAD_MS } != false &&
            (confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE || query.durationMs <= 0 ||
                durationMs == null || durationMs <= 0 ||
                kotlin.math.abs(durationMs - query.durationMs) <= (query.durationMs / 20).coerceIn(8_000L, 15_000L))

    /** Uploads that broke off during a download, and when: set aside for [FAILED_UPLOAD_MS]. */
    private val failedUploads = LruCache<String, Long>(256)
    private const val FAILED_UPLOAD_MS = 60L * 60 * 1000

    /** The download of [mediaId] broke off: its upload is set aside, and the next try chooses again. */
    fun uploadFailed(mediaId: String, dbSong: Song?) {
        val choice = currentChoice(mediaId, dbSong) ?: return
        if (choice.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE) return
        failedUploads.put(choice.trackId, System.currentTimeMillis())
        AudioDiagnostics.warn("download: ${choice.provider} upload ${choice.trackId} broke off — set aside for an hour, another one will be tried")
        forgetChoice(mediaId, dbSong)
    }

    // ── Resolution ───────────────────────────────────────────────────────────────────────────────

    /**
     * The provider match to use for [query], or null when no enabled provider has the track.
     * [exclude] skips providers; `query.excludedTrackIds` skips specific uploads.
     */
    suspend fun resolve(
        query: AudioQuery,
        exclude: Set<AudioProviderId> = emptySet(),
        /** Race the sources even though a recent automatic choice is stored (a quality re-check). */
        forceRace: Boolean = false,
    ): ProviderMatch? =
        withContext(Dispatchers.IO) {
            val key = query.cacheKey
            val active = activeProviders(exclude)
            val missKey = "$key|${exclude.sorted()}|${query.excludedTrackIds.sorted()}|${active.map { it.id }}"

            if (!forceRace) memory.get(key)?.takeIf { it.usableFor(query, exclude) }?.let { return@withContext it }

            val stored = storedMatches(query)
            // A version the user picked by hand is kept for good (playback, downloads, after
            // restarts) — it never expires like an automatic choice does.
            storedCandidates(query).firstOrNull {
                it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE && it.usableFor(query, exclude)
            }?.let { manual ->
                memory.put(key, manual)
                return@withContext manual
            }
            // A source track names its own upload (see SourceSearch.directMatch): no race for it.
            SourceSearch.directMatch(query)
                ?.takeIf { it.usableFor(query, exclude) }
                ?.let { direct ->
                    memory.put(key, direct)
                    return@withContext direct
                }
            val fresh = !forceRace && stored.any { row -> row.selected && System.currentTimeMillis() - row.matchedAt < SELECTION_TTL_MS }
            if (fresh) {
                // Re-decide over what is stored instead of trusting the old "selected" flag: matches
                // picked before the stricter rules (e.g. a similarly named band) lose to exact ones.
                storedCandidates(query).firstOrNull { it.usableFor(query, exclude) }?.let { cached ->
                    memory.put(key, cached)
                    return@withContext cached
                }
            }

            misses.get(missKey)?.takeIf { System.currentTimeMillis() - it < MISS_TTL_MS }?.let { at ->
                AudioDiagnostics.info(
                    "not searched again: ${query.label()} — every source answered \"no such track\" " +
                        "${(System.currentTimeMillis() - at) / 1000}s ago (asked again after ${MISS_TTL_MS / 1000}s)",
                )
                return@withContext null
            }

            if (active.isEmpty()) {
                AudioDiagnostics.warn("no enabled/ready audio source for ${query.label()} (excluded=$exclude)")
                return@withContext null
            }
            // Soulseek is the last resort: it only runs when every other source has come back empty.
            // Racing it for each track (a queue resolves many at once) flooded the network with
            // searches, each answered by hundreds of peers.
            val (lastResort, regular) = active.partition { it.id == AudioProviderId.SOULSEEK }
            var regularOutcome = racer.resolve(query, regular, ResolverPreferences.order)
            val definitive = regularOutcome.definitiveMisses.toMutableSet()
            // Found nowhere under the first artist: once more under each of the next credited ones.
            // A collective's track listed under one member is uploaded under the collective
            // ("NEEDLEGUTS, Hxlx, NECROSOCIETY – Maniac" is "NECROSOCIETY – MANIAC W/ …"). Only for
            // tracks nobody had — doing it in every source for every track flooded VK in a big batch.
            if (regularOutcome.winner == null && regular.isNotEmpty()) {
                for (other in query.artists.drop(1).filter { it.isNotBlank() }.take(MAX_OTHER_ARTISTS)) {
                    val again = racer.resolve(query.copy(artists = listOf(other) + (query.artists - other)), regular, ResolverPreferences.order)
                    definitive.retainAll(again.definitiveMisses)
                    if (again.winner != null) {
                        AudioDiagnostics.info("found under another credited artist: '$other' for ${query.label()}")
                        regularOutcome = again
                        break
                    }
                }
            }
            val outcome = regularOutcome
                .takeIf { it.winner != null || lastResort.isEmpty() }
                ?: racer.resolve(query, lastResort, ResolverPreferences.order)
            val winner = outcome.winner
            // Both races are reported: with only the last resort's lines a miss didn't say what the
            // regular sources answered (or that one of them was switched off / not ready).
            val skipped = ResolverPreferences.order.filter { id ->
                id !in exclude && providers[id] != null && active.none { it.id == id }
            }
            val report = (if (outcome !== regularOutcome) regularOutcome.report else emptyList()) + outcome.report +
                listOfNotNull(skipped.takeIf { it.isNotEmpty() }?.let { "not asked (off / not ready): ${it.joinToString()}" })
            AudioDiagnostics.info(
                "search ${query.label()} ${query.durationMs / 1000}s → ${winner?.provider ?: "NOT FOUND"} in ${outcome.elapsedMs}ms\n  " +
                    report.joinToString("\n  "),
            )
            if (winner == null) {
                // "Not found" only when every source really searched and came back empty. A timeout,
                // a VK flood-control pause or a dropped request is no answer: such a track was marked
                // "not found in sources" in a batch and never looked for again.
                if (outcome !== regularOutcome) definitive.addAll(outcome.definitiveMisses)
                val everyoneAnswered = active.all { it.id in definitive }
                if (everyoneAnswered && networkLooksUp()) {
                    if (query.excludedTrackIds.isEmpty()) misses.put(missKey, System.currentTimeMillis())
                    unanswered.remove(key)
                } else {
                    unanswered.put(key, System.currentTimeMillis())
                    val silent = active.map { it.id } - definitive
                    AudioDiagnostics.warn("no playable match (unanswered=$silent, excluded uploads=${query.excludedTrackIds.size}) — ${query.label()} will be searched again")
                }
                // A stored alternate is better than nothing when the live race found no match
                // (e.g. a provider is temporarily down).
                return@withContext storedCandidates(query).firstOrNull { it.usableFor(query, exclude) }
            }
            unanswered.remove(key)
            memory.put(key, winner)
            remember(query, outcome.matches, winner)
            regularOutcome.late?.let { late -> scope.launch { onLateAnswers(query, winner, late.await()) } }
            winner
        }

    /** Searches every source to the end (up to 5 s for 256+ kbps): no one waits for it. */
    private val thoroughRacer by lazy { ParallelAudioResolver(mode = { com.metrolist.music.constants.SourcePickMode.QUALITY }) }

    private val betterChecked by lazy { appContext.getSharedPreferences("better_checked", Context.MODE_PRIVATE) }

    /**
     * A track that started without a search (from the cache, its file or a remembered choice) is
     * compared with every source in the background, at most once a week: the version that plays
     * isn't touched, but a clearly better one becomes the track's choice for the next play and
     * download, and the player shows the green arrow (see [SourceUpgrades]). Without this, a track
     * matched once to YouTube never learned that VK had it at 320 kbps.
     */
    fun checkForBetterVersion(mediaId: String, dbSong: Song?, playingKbps: Int?) {
        if (!::appContext.isInitialized) return
        // In every mode: the arrow is only a hint and slows nothing down. With Speed the version found
        // is offered but not made the choice (the user said the bitrate doesn't matter to them).
        val speed = ResolverPreferences.pickMode == com.metrolist.music.constants.SourcePickMode.SPEED
        scope.launch {
            runCatching {
                fun skip(why: String) = AudioDiagnostics.info("better-version check for $mediaId skipped: $why")
                val query = queryFor(mediaId, dbSong) ?: return@launch skip("no catalog metadata")
                val catalogId = query.catalogId ?: return@launch skip("not a catalog track")
                val now = System.currentTimeMillis()
                if (now - betterChecked.getLong(catalogId, 0L) < BETTER_CHECK_EVERY_MS) return@launch
                if (!betterCheckedThisRun.add(catalogId)) return@launch
                // A version the user picked by hand is their choice: nothing is offered over it.
                if (storedCandidates(query).any { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }) {
                    return@launch skip("a version was picked by hand")
                }
                val providers = activeProviders(setOf(AudioProviderId.SOULSEEK))
                if (providers.isEmpty()) return@launch skip("no source ready")
                AudioDiagnostics.info("better-version check ${query.label()}: asking ${providers.joinToString { it.id.name }}")
                val outcome = thoroughRacer.resolve(query, providers, ResolverPreferences.order)
                // Checked for the week only when every source really answered: a check made while
                // VK's login was dead (or the network down) found nothing and then kept the track
                // from being looked at again for a week.
                val answered = outcome.matches.map { it.provider }.toSet() + outcome.definitiveMisses
                if (providers.all { it.id in answered }) betterChecked.edit().putLong(catalogId, now).apply()
                val playing = currentChoice(mediaId, dbSong)
                val playingNow = playingKbps ?: playing?.let(::effectiveKbps) ?: return@launch skip("the playing version's bitrate is unknown")
                // Measured, not guessed: VK's "320" offered as better turned out 159, the same as what played.
                val usable = outcome.matches.filter { it.usableFor(query, emptySet()) }
                val top = usable.maxOfOrNull { it.confidence } ?: return@launch
                val exactOnes = usable.filter { it.confidence >= top - ParallelAudioResolver.AUTO_CONFIDENCE_MARGIN }.take(4)
                kotlinx.coroutines.coroutineScope {
                    (exactOnes + listOfNotNull(playing)).distinctBy { it.provider to it.trackId }
                        .filter { knownBitrate(it.provider, it.trackId) == null }
                        .map { m -> async { runCatching { measureVersion(mediaId, dbSong, m) } } }
                        .awaitAll()
                }
                val measuredBest = exactOnes.filter { knownBitrate(it.provider, it.trackId) != null }
                    .maxByOrNull { effectiveKbps(it) }
                val best = measuredBest ?: usable.first()
                val bestKbps = effectiveKbps(best)
                val sameUpload = playing != null && best.provider == playing.provider && best.trackId == playing.trackId
                val exact = playing == null || best.confidence >= playing.confidence - ParallelAudioResolver.AUTO_CONFIDENCE_MARGIN
                val betterSound = measuredBest != null && bestKbps >= playingNow + MIN_UPGRADE_KBPS && exact && !sameUpload
                // The exact track found where only a doubtful one was (a 71 % Soulseek file for
                // a renamed band): the right recording wins whatever the bitrate, in every mode —
                // another version is worse than a lower bitrate.
                val moreExact = !sameUpload && playing != null &&
                    playing.confidence < ParallelAudioResolver.STRONG_MATCH && best.confidence >= ParallelAudioResolver.STRONG_MATCH
                AudioDiagnostics.info(
                    "better-version check ${query.label()}: playing ~$playingNow kbps (${playing?.provider ?: "?"}, " +
                        "${playing?.let { "%.2f".format(it.confidence) } ?: "?"}), best found ${best.provider} ~$bestKbps kbps " +
                        "(${"%.2f".format(best.confidence)}) → " +
                        when {
                            moreExact && switchesVersions() -> "the exact track, used from the next play/download"
                            moreExact -> "the exact track, offered (arrow)"
                            betterSound && switchesVersions() -> "offered, used from the next play/download"
                            betterSound -> "offered (arrow), used for downloads"
                            else -> "nothing better"
                        } +
                        "\n  " + outcome.report.joinToString("\n  "),
                )
                val keep = (outcome.matches + listOfNotNull(playing)).distinctBy { it.provider to it.trackId }
                if (moreExact) {
                    if (switchesVersions()) {
                        memory.put(query.cacheKey, best)
                        remember(query, keep, best)
                    } else {
                        SourceUpgrades.offer(catalogId, best, bestKbps)
                    }
                    return@launch
                }
                if (!betterSound) return@launch
                if (!speed && switchesVersions()) {
                    memory.put(query.cacheKey, best)
                    remember(query, keep, best)
                }
                SourceUpgrades.offer(catalogId, best, bestKbps)
            }.onFailure { AudioDiagnostics.warn("better-version check for $mediaId failed: ${AudioDiagnostics.explain(it)}") }
        }
    }

    /**
     * Before a download: when the version remembered for [mediaId] isn't already a 256+ kbps exact
     * match, every source is asked once and the best exact version becomes the choice (in every
     * mode — a download isn't in a hurry). A version picked by hand stays.
     */
    /** @return true when the choice changed (what is cached of the old one must not be copied). */
    suspend fun bestForDownload(mediaId: String, dbSong: Song?): Boolean = withContext(Dispatchers.IO) {
        val query = queryFor(mediaId, dbSong) ?: return@withContext false
        if (storedCandidates(query).any { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }) return@withContext false
        val current = currentChoice(mediaId, dbSong)
        val upgrade = query.catalogId?.let { SourceUpgrades.available.value[it]?.match }
        val providers = activeProviders()
        if (providers.isEmpty()) return@withContext false
        val outcome = thoroughRacer.resolve(query, providers, ResolverPreferences.order)
        // VK's other uploads of the same track too: they differ in bitrate (128 to 320 kbps).
        val vkUploads = (provider(AudioProviderId.VK) as? com.metrolist.music.resolver.providers.VkAudioProvider)
            ?.takeIf { it.isReady() }
            ?.let { vk -> runCatching { vk.uploads(query, 5) }.getOrDefault(emptyList()) }
            .orEmpty()
        val usable = (outcome.matches + vkUploads + listOfNotNull(upgrade, current)).distinctBy { it.provider to it.trackId }.filter { it.usableFor(query, emptySet()) }
        val top = usable.maxOfOrNull { it.confidence } ?: return@withContext false
        // The exact versions get their real bitrate read (the start of the audio) before one is chosen.
        val exact = usable.filter { it.confidence >= top - ParallelAudioResolver.AUTO_CONFIDENCE_MARGIN }
        // Side by side: one after another, six versions took longer than the download waits, and the
        // download went ahead with the old 128 kbps choice.
        kotlinx.coroutines.coroutineScope {
            (exact + listOfNotNull(current)).distinctBy { it.provider to it.trackId }
                .filter { knownBitrate(it.provider, it.trackId) == null }
                .map { m -> async { runCatching { measureVersion(mediaId, dbSong, m) } } }
                .awaitAll()
        }
        val best = exact.maxWithOrNull(compareBy<ProviderMatch> { effectiveKbps(it) }.thenBy { -ResolverPreferences.order.indexOf(it.provider) })
            ?: return@withContext false
        if (current != null && best.provider == current.provider && best.trackId == current.trackId) return@withContext false
        val better = current == null ||
            (current.confidence < ParallelAudioResolver.STRONG_MATCH && best.confidence >= ParallelAudioResolver.STRONG_MATCH) ||
            (effectiveKbps(best) > effectiveKbps(current) &&
                best.confidence >= current.confidence - ParallelAudioResolver.AUTO_CONFIDENCE_MARGIN)
        if (!better) return@withContext false
        memory.put(query.cacheKey, best)
        remember(query, outcome.matches, best)
        query.catalogId?.let(SourceUpgrades::clear)
        AudioDiagnostics.info(
            "download ${query.label()}: ${best.provider} ~${effectiveKbps(best)} kbps (${"%.2f".format(best.confidence)}) " +
                "instead of ${current?.provider ?: "nothing"} ~${current?.let(::effectiveKbps) ?: 0} kbps",
        )
        true
    }

    private const val BETTER_CHECK_EVERY_MS = 7L * 24 * 60 * 60 * 1000

    /** Once per app run at most, whatever the outcome (an unanswered check is retried on the next run). */
    private val betterCheckedThisRun = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** A source came (back): every track may have a better version there now. */
    fun forgetBetterChecks() {
        if (!::appContext.isInitialized) return
        betterChecked.edit().clear().apply()
        betterCheckedThisRun.clear()
        qualityChecked.edit().clear().apply()
        AudioDiagnostics.info("sources changed: every track is compared with all sources again on its next play")
    }

    /** What a match really sounds like when it was measured before, else what its source usually gives. */
    private fun effectiveKbps(match: ProviderMatch): Int = knownBitrate(match.provider, match.trackId) ?: match.expectedKbps

    /**
     * The sources that were still searching when [winner] started have answered. When one of them
     * has the same track in clearly better sound, it becomes the track's choice for the next play
     * and download, and the player offers it for the track playing now (see [SourceUpgrades]).
     */
    private fun onLateAnswers(query: AudioQuery, winner: ProviderMatch, late: ParallelAudioResolver.Late) {
        if (late.report.isNotEmpty()) {
            AudioDiagnostics.info("search ${query.label()} — late answers:\n  " + late.report.joinToString("\n  "))
        }
        val best = late.matches.firstOrNull { it.usableFor(query, emptySet()) } ?: return
        val same = best.provider == winner.provider && best.trackId == winner.trackId
        val bestKbps = effectiveKbps(best)
        val winnerKbps = effectiveKbps(winner)
        val better = !same && bestKbps >= winnerKbps + MIN_UPGRADE_KBPS &&
            best.confidence >= winner.confidence - ParallelAudioResolver.AUTO_CONFIDENCE_MARGIN
        if (!better || !switchesVersions()) {
            // The alternates are kept all the same (a stream failure can switch without a search).
            remember(query, late.matches, winner)
        }
        if (!better) return
        if (switchesVersions()) {
            memory.put(query.cacheKey, best)
            remember(query, late.matches, best)
        }
        AudioDiagnostics.info(
            "better version for ${query.label()}: ${best.provider} ~$bestKbps kbps " +
                "(${"%.2f".format(best.confidence)}) instead of ${winner.provider} ~$winnerKbps kbps — " +
                if (switchesVersions()) "used from the next play/download" else "offered (arrow), used for downloads",
        )
        query.catalogId?.let { SourceUpgrades.offer(it, best, bestKbps) }
    }

    /**
     * True when the last search for [query] found nothing because some source didn't answer
     * (timeout, error, paused) rather than because every source looked and had nothing.
     */
    fun sourcesDidNotAnswer(query: AudioQuery): Boolean =
        unanswered.get(query.cacheKey)?.let { System.currentTimeMillis() - it < UNANSWERED_TTL_MS } == true

    /**
     * Stores [match] as the choice for [query] — used when a whole album was found on one source
     * (see [AlbumSources]). Not a hand-picked choice: a better source can still replace it.
     */
    suspend fun storeMatch(query: AudioQuery, match: ProviderMatch) = withContext(Dispatchers.IO) {
        val catalogId = query.catalogId ?: return@withContext
        // Never over a version the user picked by hand.
        val hasPin = runCatching { database.getAudioFallbackMatches(catalogId) }.getOrNull().orEmpty()
            .any { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }
        if (hasPin) return@withContext
        memory.put(query.cacheKey, match)
        runCatching {
            database.clearAudioFallbackSelection(catalogId)
            database.upsertAudioFallbackMatches(
                listOf(
                    AudioFallbackMatchEntity(
                        catalogId = catalogId,
                        provider = match.provider.name,
                        providerTrackId = match.trackId,
                        matchedTitle = match.title,
                        matchedArtist = match.artist,
                        confidence = match.confidence,
                        title = query.title,
                        artists = query.artists.joinToString(ARTIST_SEPARATOR),
                        album = query.album,
                        durationMs = query.durationMs,
                        isrc = query.isrc,
                        selected = true,
                    ),
                ),
            )
        }
    }

    /**
     * A stored source for [query] that sounds better than YouTube while being just as exact — what
     * plays instead of a cached YouTube match in the "accuracy and quality" mode.
     */
    fun betterThanYouTube(query: AudioQuery): ProviderMatch? {
        val best = storedCandidates(query).firstOrNull { it.usableFor(query, emptySet()) } ?: return null
        return best.takeIf {
            it.provider != AudioProviderId.YOUTUBE &&
                it.expectedKbps > AudioProviderId.YOUTUBE.typicalKbps &&
                it.confidence >= ParallelAudioResolver.STRONG_MATCH
        }
    }

    /** Tracks whose sources were compared in the quality mode at least once (see SpotifyYouTubeMapper). */
    private val qualityChecked by lazy { appContext.getSharedPreferences("quality_checked", Context.MODE_PRIVATE) }

    fun wasQualityChecked(catalogId: String): Boolean = qualityChecked.contains(catalogId)

    fun markQualityChecked(catalogId: String) {
        qualityChecked.edit().putBoolean(catalogId, true).apply()
    }

    private fun storedMatches(query: AudioQuery): List<AudioFallbackMatchEntity> =
        query.catalogId?.let { runCatching { database.getAudioFallbackMatches(it) }.getOrNull() }.orEmpty()

    /** Stored matches that still pass the gates, best first (a manual pick always first). */
    private fun storedCandidates(query: AudioQuery): List<ProviderMatch> {
        val rows = storedMatches(query).mapNotNull { row -> row.toMatch()?.takeIf { isPlausible(query, it) }?.let { row.selected to it } }
        val matches = rows.map { it.second }
        val manual = matches.filter { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }
        // Auto and Speed keep the version that played: alternates found later (VK at 320 behind a
        // YouTube that answered first) used to be re-sorted ahead of it, so the track changed version
        // from one play to the next. Only Quality moves to the better-sounding one by itself.
        val chosen = if (switchesVersions()) emptyList() else rows.filter { it.first }.map { it.second } - manual.toSet()
        return manual + chosen + ParallelAudioResolver.inPickOrder(matches - manual.toSet() - chosen.toSet(), ::rank)
    }

    /** Only Quality changes a track's version by itself; Auto and Speed only show the arrow. */
    private fun switchesVersions(): Boolean =
        ResolverPreferences.pickMode == com.metrolist.music.constants.SourcePickMode.QUALITY

    private fun isPlausible(query: AudioQuery, match: ProviderMatch): Boolean {
        if (match.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE) return true
        if (match.title.isBlank()) return true
        val tokens = com.metrolist.spotify.SpotifyMapper.artistTokens(query.artists.joinToString(", "))
        // A symbol-only title ("./") was matched by artist + exact length; its title can't be re-checked.
        val titleOk = com.metrolist.spotify.SpotifyMapper.isSymbolOnlyTitle(query.title) ||
            com.metrolist.spotify.SpotifyMapper.titlePlausiblyMatches(match.title, query.title, tokens)
        // The same artist rules as the search itself (either script, with or without spaces).
        return titleOk && com.metrolist.spotify.SpotifyMapper.artistMatches(match.title, match.artist, tokens)
    }

    // -- Manual source choice ----------------------------------------------------------------------

    /** Metadata the source picker searches with, or null when the track has none (plain YouTube). */
    fun catalogQueryFor(mediaId: String, dbSong: Song?): AudioQuery? =
        queryFor(mediaId, dbSong)?.takeIf { it.catalogId != null }

    /**
     * Every enabled source's best match for [mediaId], for the "choose audio source" dialog. Unlike a
     * normal resolution nothing is cut short: each provider gets its full search time.
     */
    suspend fun candidatesFor(mediaId: String, dbSong: Song?): List<ProviderMatch> = withContext(Dispatchers.IO) {
        val query = queryFor(mediaId, dbSong) ?: return@withContext emptyList()
        val found = kotlinx.coroutines.coroutineScope {
            activeProviders().map { provider ->
                async {
                    runCatching {
                        kotlinx.coroutines.withTimeoutOrNull(provider.searchTimeoutMs) { provider.search(query) }
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        ParallelAudioResolver.inPickOrder(found, ::rank)
    }

    /** A hand-picked version whose source couldn't play it just now (media id, its provider). */
    val manualPinFailures = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, AudioProviderId>>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** One recording offered by "change track version", with its audio bitrate when it could be read. */
    data class VersionCandidate(val match: ProviderMatch, val bitrateKbps: Int?)

    private val bitratePrefs by lazy { appContext.getSharedPreferences("version_bitrates", Context.MODE_PRIVATE) }

    /**
     * The real bitrate of a version ([provider] + its [trackId]) as it played or was measured. The
     * version dialog asked YouTube separately and often got no formats back, so a version heard
     * from start to end still said "? kbps".
     */
    /**
     * The real average bitrate of a finished download (its file's size over its length), kept for
     * the version it came from: a guess from the start of a VK stream said 255 kbps for files that
     * turned out 128, and the arrow and the next download's choice trusted the guess.
     */
    fun rememberDownloadedBitrate(mediaId: String, dbSong: Song?, bitrateBps: Int) {
        if (bitrateBps <= 0 || !::appContext.isInitialized) return
        val choice = runCatching { currentChoice(mediaId, dbSong) }.getOrNull() ?: return
        val before = knownBitrate(choice.provider, choice.trackId)
        rememberBitrate(choice.provider, choice.trackId, bitrateBps)
        AudioDiagnostics.info(
            "file: ${choice.provider} ${choice.trackId} measured ${bitrateBps / 1000} kbps from the downloaded file" +
                (before?.let { " (it was guessed at $it)" } ?: ""),
        )
    }

    fun rememberBitrate(provider: AudioProviderId, trackId: String, bitrateBps: Int) {
        if (bitrateBps <= 0 || trackId.isBlank() || !::appContext.isInitialized) return
        runCatching { bitratePrefs.edit().putInt("${provider.name}:$trackId", bitrateBps / 1000).apply() }
    }

    fun knownBitrate(provider: AudioProviderId, trackId: String): Int? {
        if (!::appContext.isInitialized) return null
        return runCatching { bitratePrefs.getInt("${provider.name}:$trackId", 0) }.getOrNull()?.takeIf { it > 0 }
    }

    /**
     * Recordings of [mediaId] to choose from: several YouTube uploads plus every other source's best
     * match, each with its bitrate. Closest match first, then the highest bitrate. Soulseek is left
     * out: its "bitrate" would mean downloading the whole file first.
     */
    suspend fun versionCandidates(mediaId: String, dbSong: Song?): List<VersionCandidate> = withContext(Dispatchers.IO) {
        val query = queryFor(mediaId, dbSong) ?: return@withContext emptyList()
        // Opened again a moment later: the same list at once instead of asking every source anew.
        versionLists.get(query.cacheKey)?.takeIf { System.currentTimeMillis() - it.first < VERSION_LIST_TTL_MS }?.let { (_, list) ->
            return@withContext list.map { c -> c.copy(bitrateKbps = c.bitrateKbps ?: knownBitrate(c.match.provider, c.match.trackId)) }
        }
        // What plays now has its bitrate in the format the player read ("?" was shown next to
        // "playing now" while the player said 128 kbps).
        val playingChoice = currentChoice(mediaId, dbSong)
        val playingKbps = runCatching { database.format(mediaId).first()?.bitrate }.getOrNull()
            ?.takeIf { it > 0 }?.let { (it + 500) / 1000 }
        fun kbpsOf(m: ProviderMatch): Int? = knownBitrate(m.provider, m.trackId)
            ?: playingKbps?.takeIf { playingChoice != null && m.provider == playingChoice.provider && m.trackId == playingChoice.trackId }
        val found = kotlinx.coroutines.coroutineScope {
            val youtube = async { runCatching { youtubeVersions(query) }.getOrDefault(emptyList()) }
            val others = activeProviders()
                .filter { it.id != AudioProviderId.YOUTUBE && it.id != AudioProviderId.SOULSEEK }
                .map { provider ->
                    async {
                        val match = runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(provider.searchTimeoutMs) { provider.search(query) }
                        }.getOrNull() ?: return@async null
                        // The bitrate is measured afterwards, row by row (see measureVersion): the list
                        // must not wait for it, and VK doesn't state it at all.
                        VersionCandidate(match, null)
                    }
                }
            youtube.await() + others.awaitAll().filterNotNull()
        }
        // What plays now and what was found before are versions too: a source that didn't answer
        // this time (VK paused, a slow network) left the dialog saying nothing was found at all
        // while the track was playing.
        val known = (listOfNotNull(currentChoice(mediaId, dbSong)) + storedCandidates(query))
            .filter { k -> found.none { it.match.provider == k.provider && it.match.trackId == k.trackId } }
            .distinctBy { it.provider to it.trackId }
            .map { VersionCandidate(it.copy(confidence = it.confidence.coerceAtMost(1.0)), kbpsOf(it)) }
        val list = (found.map { c -> c.copy(bitrateKbps = c.bitrateKbps ?: kbpsOf(c.match)) } + known).sortedWith(
            // Matches within 5% of each other count as equally close; the better sound wins there.
            compareByDescending<VersionCandidate> { (it.match.confidence.coerceAtMost(1.0) * 20).toInt() }
                .thenByDescending { it.bitrateKbps ?: it.match.expectedKbps },
        )
        if (list.isNotEmpty()) versionLists.put(query.cacheKey, System.currentTimeMillis() to list)
        list
    }

    /** The version lists shown lately, so reopening the dialog doesn't search every source again. */
    private val versionLists = LruCache<String, Pair<Long, List<VersionCandidate>>>(64)
    private const val VERSION_LIST_TTL_MS = 10L * 60 * 1000

    /**
     * The real bitrate of one version, kbps: what its service states, else measured from the start of
     * the audio itself (VK sends HLS without saying its bitrate). Null when it can't be read.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    suspend fun measureVersion(mediaId: String, dbSong: Song?, match: ProviderMatch): Int? = withContext(Dispatchers.IO) {
        knownBitrate(match.provider, match.trackId)?.let { return@withContext it }
        if (match.provider == AudioProviderId.YOUTUBE) {
            return@withContext kotlinx.coroutines.withTimeoutOrNull(VERSION_MEASURE_TIMEOUT_MS) {
                com.metrolist.music.utils.YTPlayerUtils.playerResponseForPlayback(
                    match.trackId,
                    audioQuality = com.metrolist.music.constants.AudioQuality.HIGH,
                    connectivityManager = appContext.getSystemService(android.net.ConnectivityManager::class.java),
                ).getOrNull()?.format?.bitrate
            }?.also { rememberBitrate(match.provider, match.trackId, it) }?.div(1000)
        }
        // VK: the exact average from the upload's size (asked of the server, nothing downloaded).
        if (match.provider == AudioProviderId.VK) {
            val vk = providers[match.provider] as? com.metrolist.music.resolver.providers.VkAudioProvider
            kotlinx.coroutines.withTimeoutOrNull(VERSION_MEASURE_TIMEOUT_MS) { vk?.exactKbps(match) }?.let { kbps ->
                rememberBitrate(match.provider, match.trackId, kbps * 1000)
                AudioDiagnostics.info("VK ${match.trackId}: $kbps kbps by its size")
                return@withContext kbps
            }
        }
        val query = queryFor(mediaId, dbSong) ?: return@withContext null
        val provider = providers[match.provider] ?: return@withContext null
        kotlinx.coroutines.withTimeoutOrNull(VERSION_MEASURE_TIMEOUT_MS) {
            val stream = runCatching { provider.stream(query, match) }.getOrNull() ?: return@withTimeoutOrNull null
            if (stream.bitrate > 0) {
                rememberBitrate(match.provider, match.trackId, stream.bitrate)
                return@withTimeoutOrNull stream.bitrate / 1000
            }
            runInterruptible {
                val source = com.metrolist.music.playback.datasource.HlsConcatDataSource.Factory(
                    androidx.media3.datasource.DefaultHttpDataSource.Factory(),
                    okhttp3.OkHttpClient(),
                ).createDataSource()
                runCatching {
                    source.open(androidx.media3.datasource.DataSpec(android.net.Uri.parse(stream.uri)))
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (out.size() < MEASURE_BYTES) {
                        val read = source.read(buffer, 0, buffer.size)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    com.metrolist.music.playback.datasource.MeasuredAudio.analyze(out.toByteArray())?.bitrate
                        ?.also { rememberBitrate(match.provider, match.trackId, it) }?.div(1000)
                }.also { runCatching { source.close() } }.getOrNull()
            }
        }
    }

    private const val VERSION_MEASURE_TIMEOUT_MS = 25_000L
    /** How long a source may take to hand over a playable stream before the next one is asked. */
    private const val STREAM_TIMEOUT_MS = 7_000L
    private const val MEASURE_BYTES = 600_000

    private suspend fun youtubeVersions(query: AudioQuery): List<VersionCandidate> {
        if (!ResolverPreferences.isEnabled(AudioProviderId.YOUTUBE)) return emptyList()
        val items = com.metrolist.innertube.YouTube.search(
            com.metrolist.music.resolver.providers.ProviderGate.searchText(query),
            com.metrolist.innertube.YouTube.SearchFilter.FILTER_SONG,
            incognito = true,
        ).getOrNull()?.items?.filterIsInstance<com.metrolist.innertube.models.SongItem>().orEmpty()
        val byId = items.associateBy { it.id }
        val ranked = com.metrolist.music.resolver.providers.ProviderGate.ranked(
            query,
            items.map {
                com.metrolist.spotify.SpotifyMapper.Candidate(
                    id = it.id,
                    title = it.title,
                    artist = it.artists.firstOrNull()?.name.orEmpty(),
                    durationSec = it.duration,
                    thumbnailUrl = it.thumbnail,
                )
            },
            maxDurationGapS = 20,
            limit = 5,
        )
        return kotlinx.coroutines.coroutineScope {
            ranked.map { m ->
                async {
                    val bitrate = knownBitrate(AudioProviderId.YOUTUBE, m.id)?.let { it * 1000 } ?: runCatching {
                        kotlinx.coroutines.withTimeoutOrNull(VERSION_BITRATE_TIMEOUT_MS) {
                            com.metrolist.music.utils.YTPlayerUtils.playerResponseForMetadata(m.id).getOrNull()
                                ?.streamingData?.adaptiveFormats?.filter { it.isAudio }?.maxOfOrNull { it.bitrate }
                        }
                    }.getOrNull()?.also { rememberBitrate(AudioProviderId.YOUTUBE, m.id, it) }
                    val item = byId[m.id]
                    VersionCandidate(
                        ProviderMatch(
                            provider = AudioProviderId.YOUTUBE,
                            trackId = m.id,
                            title = m.title,
                            artist = m.artist,
                            durationMs = item?.duration?.times(1000L),
                            confidence = m.score,
                            thumbnailUrl = item?.thumbnail,
                        ),
                        bitrate?.let { it / 1000 },
                    )
                }
            }.awaitAll()
        }
    }

    private const val VERSION_BITRATE_TIMEOUT_MS = 8_000L

    private suspend fun <T> runInterruptible(block: () -> T): T = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { block() }

    /** Which service the audio of [mediaId] comes from (null when not known yet). */
    fun sourceOf(mediaId: String, dbSong: Song?): AudioProviderId? = when {
        !FallbackIds.isFallbackId(mediaId) -> AudioProviderId.YOUTUBE
        else -> SourceSearch.providerOf(mediaId) ?: currentChoice(mediaId, dbSong)?.provider
    }

    /** The source currently remembered for [mediaId] (the one a manual pick or the last race chose). */
    fun currentChoice(mediaId: String, dbSong: Song?): ProviderMatch? {
        val query = queryFor(mediaId, dbSong) ?: return null
        val stored = storedCandidates(query)
        // A version picked by hand is the choice, even while a race result for the track is remembered.
        stored.firstOrNull { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }?.let { return it }
        memory.get(query.cacheKey)?.let { return it }
        return stored.firstOrNull()
    }

    /** The chosen upload for [mediaId] turned out to be gone: the next play or download picks again (a hand-picked one stays). */
    fun forgetChoice(mediaId: String, dbSong: Song?) {
        val query = queryFor(mediaId, dbSong) ?: return
        val choice = currentChoice(mediaId, dbSong) ?: return
        if (choice.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE) return
        AudioDiagnostics.warn("${choice.provider} upload ${choice.trackId} of ${query.label()} failed to download — choosing again")
        forget(query, choice)
    }

    /** Forgets the remembered "nothing found" answers, so a retry really searches again. */
    fun forgetMisses() = misses.evictAll()

    /** Pins [match] as the audio for [mediaId]; `null` forgets every stored match (automatic again). */
    suspend fun setManualChoice(mediaId: String, dbSong: Song?, match: ProviderMatch?) = withContext(Dispatchers.IO) {
        val query = queryFor(mediaId, dbSong) ?: return@withContext
        val catalogId = query.catalogId ?: return@withContext
        memory.remove(query.cacheKey)
        misses.evictAll()
        // The user chose: the "better version" hint has done its job.
        SourceUpgrades.clear(catalogId)
        runCatching {
            if (match == null) {
                database.deleteAudioFallbackMatches(catalogId)
            } else {
                database.clearAudioFallbackSelection(catalogId)
                database.upsertAudioFallbackMatches(
                    listOf(
                        AudioFallbackMatchEntity(
                            catalogId = catalogId,
                            provider = match.provider.name,
                            providerTrackId = match.trackId,
                            matchedTitle = match.title,
                            matchedArtist = match.artist,
                            confidence = ParallelAudioResolver.MANUAL_CONFIDENCE,
                            title = query.title,
                            artists = query.artists.joinToString(ARTIST_SEPARATOR),
                            album = query.album,
                            durationMs = query.durationMs,
                            isrc = query.isrc,
                            selected = true,
                        ),
                    ),
                )
                memory.put(query.cacheKey, match.copy(confidence = ParallelAudioResolver.MANUAL_CONFIDENCE))
            }
        }.onFailure { AudioDiagnostics.warn("manual source choice for $mediaId failed: ${com.metrolist.music.resolver.AudioDiagnostics.explain(it)}") }
        AudioDiagnostics.info(
            if (match == null) "source for ${query.label()} set back to automatic"
            else "source for ${query.label()} pinned to ${match.provider} '${match.artist} – ${match.title}'",
        )
    }

    private fun remember(query: AudioQuery, matches: List<ProviderMatch>, winner: ProviderMatch) {
        val catalogId = query.catalogId ?: return
        scope.launch {
            runCatching {
                // A hand-picked version is never overwritten by what a race found: its row and the
                // selection stay, other sources are only added as alternates.
                val pinned = database.getAudioFallbackMatches(catalogId)
                    .filter { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }
                    .map { it.provider }
                    .toSet()
                if (pinned.isNotEmpty()) {
                    database.upsertAudioFallbackMatches(
                        matches.filter { it.provider.name !in pinned }.map { m ->
                            AudioFallbackMatchEntity(
                                catalogId = catalogId,
                                provider = m.provider.name,
                                providerTrackId = m.trackId,
                                matchedTitle = m.title,
                                matchedArtist = m.artist,
                                confidence = m.confidence,
                                title = query.title,
                                artists = query.artists.joinToString(ARTIST_SEPARATOR),
                                album = query.album,
                                durationMs = query.durationMs,
                                isrc = query.isrc,
                                selected = false,
                            )
                        },
                    )
                    return@runCatching
                }
                database.clearAudioFallbackSelection(catalogId)
                database.upsertAudioFallbackMatches(
                    matches.map { m ->
                        AudioFallbackMatchEntity(
                            catalogId = catalogId,
                            provider = m.provider.name,
                            providerTrackId = m.trackId,
                            matchedTitle = m.title,
                            matchedArtist = m.artist,
                            confidence = m.confidence,
                            title = query.title,
                            artists = query.artists.joinToString(ARTIST_SEPARATOR),
                            album = query.album,
                            durationMs = query.durationMs,
                            isrc = query.isrc,
                            selected = m == winner,
                        )
                    },
                )
            }
        }
    }

    // ── Streams ──────────────────────────────────────────────────────────────────────────────────

    sealed interface StreamPlan {
        val provider: AudioProviderId

        /** Play/download this uri directly. */
        data class Direct(override val provider: AudioProviderId, val trackId: String, val stream: AudioStream) : StreamPlan

        /** Use the native YouTube pipeline with this video id. */
        data class YouTube(val videoId: String) : StreamPlan {
            override val provider get() = AudioProviderId.YOUTUBE
        }
    }

    /**
     * Best-effort metadata for a media id: registry (fresh from the catalog) → stored fallback row →
     * the song row written when the track was queued/downloaded.
     */
    fun queryFor(mediaId: String, dbSong: Song?): AudioQuery? {
        SpotifyMetadataRegistry.get(mediaId)?.let { return AudioQuery.from(it) }
        val catalogId = FallbackIds.catalogIdOf(mediaId)
            ?: runCatching { database.getSpotifyMatchByYouTubeId(mediaId)?.spotifyId }.getOrNull()
        if (catalogId != null) {
            runCatching { database.getAudioFallbackMatches(catalogId) }.getOrNull()?.firstOrNull()?.let { row ->
                return AudioQuery(
                    catalogId = catalogId,
                    title = row.title,
                    artists = row.artists.split(ARTIST_SEPARATOR).filter { it.isNotBlank() },
                    album = row.album,
                    durationMs = row.durationMs,
                    isrc = row.isrc,
                )
            }
        }
        val song = dbSong ?: return QueueMetadata.queryFor(mediaId)
        val artists = song.artists.map { it.name }.filter { it.isNotBlank() }
        if (song.song.title.isBlank() || artists.isEmpty()) return QueueMetadata.queryFor(mediaId)
        return AudioQuery(
            catalogId = catalogId,
            title = song.song.title,
            artists = artists,
            album = song.song.albumName ?: song.album?.title,
            durationMs = song.song.duration.toLong().coerceAtLeast(0) * 1000,
            isrc = song.song.isrc,
        )
    }

    /**
     * A catalog item queued without a saved row (a quick queue item) only knows its title and artist
     * while the app runs: after a restart — an update, Android closing the app — the restored queue had
     * nothing to search with, and every track "couldn't be found". The catalog is asked again.
     */
    private suspend fun recoverQuery(mediaId: String): AudioQuery? {
        val catalogId = FallbackIds.catalogIdOf(mediaId) ?: return null
        val track = runCatching { com.metrolist.music.catalog.Catalog.getTrack(catalogId).getOrNull() }.getOrNull()
            ?: return null
        SpotifyMetadataRegistry.register(mediaId, track)
        AudioDiagnostics.info("metadata for $mediaId recovered from the catalog")
        return AudioQuery.from(track)
    }

    /**
     * A playable plan for [mediaId]: remembered match → alternates → fresh race, skipping providers in
     * [failed] and uploads in [excludedTrackIds] (e.g. an age-restricted YouTube video — another upload
     * of the same song on YouTube is still allowed).
     */
    suspend fun streamPlan(
        mediaId: String,
        dbSong: Song?,
        failed: Set<AudioProviderId> = emptySet(),
        excludedTrackIds: Set<String> = emptySet(),
    ): StreamPlan? = withContext(Dispatchers.IO) {
        val base = queryFor(mediaId, dbSong) ?: recoverQuery(mediaId) ?: run {
            AudioDiagnostics.warn("no metadata to find audio for $mediaId")
            AudioDiagnostics.recordFailure(mediaId, AudioDiagnostics.FailureKind.NO_METADATA)
            return@withContext null
        }
        val query = base.copy(excludedTrackIds = base.excludedTrackIds + excludedTrackIds)
        val tried = failed.toMutableSet()
        val badTracks = query.excludedTrackIds.toMutableSet()
        var streamUnavailable = false

        // Quality mode: what was chosen before it existed is compared with every source once.
        val catalogId = query.catalogId
        if (catalogId != null && switchesVersions() &&
            !wasQualityChecked(catalogId) && storedCandidates(query).none { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }
        ) {
            runCatching { resolve(query, failed, forceRace = true) }
            markQualityChecked(catalogId)
        }

        // Known matches first (no search): comparably confident ones in the user's order. A source
        // that lately sent no audio in time goes after the others (a hand-picked version stays first).
        val stored = storedCandidates(query).let { all ->
            val (manual, auto) = all.partition { it.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE }
            manual + auto.sortedBy { ProviderHealth.isSlow(it.provider) }
        }
        for (match in stored) {
            // A source that can't stream today (VK's shared account out of tracks) is passed over,
            // not forgotten: its match is still right tomorrow.
            if (providers[match.provider]?.isReady() == false) continue
            val manual = match.confidence >= ParallelAudioResolver.MANUAL_CONFIDENCE
            if (!match.usableFor(query.copy(excludedTrackIds = badTracks), tried)) {
                if (manual) manualPinFailures.tryEmit(mediaId to match.provider)
                continue
            }
            val plan = planFor(query, match)
            if (plan != null) {
                AudioDiagnostics.clearProblems(mediaId)
                return@withContext plan
            }
            streamUnavailable = true
            badTracks += match.trackId
            // A source failing now does not prove that its saved match is wrong. Exclude it for this
            // attempt, but keep the saved match for when the source or connection recovers.
            if (manual) manualPinFailures.tryEmit(mediaId to match.provider)
            forgetMemory(query, match)
        }

        // Then races, each time without what already failed.
        val streamFailures = HashMap<AudioProviderId, Int>()
        repeat(6) {
            val match = resolve(query.copy(excludedTrackIds = badTracks), exclude = tried) ?: run {
                val why = when {
                    activeProviders().isEmpty() -> "every audio source is off or not ready (Settings → Music sources)"
                    sourcesDidNotAnswer(query) -> "some sources did not answer (network / VPN / VK pause) — it will be searched again"
                    tried.isNotEmpty() || badTracks.isNotEmpty() -> "what was found would not stream"
                    else -> "no source has this track (or it is named differently there)"
                }
                AudioDiagnostics.warn(
                    "no playable audio for ${query.label()}: $why " +
                        "(sources that failed to stream: ${tried.ifEmpty { "none" }}, uploads that failed: ${badTracks.size})",
                )
                AudioDiagnostics.recordFailure(
                    mediaId,
                    when {
                        activeProviders().isEmpty() -> AudioDiagnostics.FailureKind.ALL_SOURCES_DISABLED
                        streamUnavailable || sourcesDidNotAnswer(query) || AudioDiagnostics.problemsFor(mediaId)?.youtubeUnreachable == true ->
                            AudioDiagnostics.FailureKind.TEMPORARILY_UNAVAILABLE
                        else -> AudioDiagnostics.FailureKind.NOT_FOUND
                    },
                )
                return@withContext null
            }
            val plan = planFor(query, match)
            if (plan != null) {
                AudioDiagnostics.clearProblems(mediaId)
                return@withContext plan
            }
            streamUnavailable = true
            badTracks += match.trackId
            forgetMemory(query, match)
            // A provider whose best match can't stream is unlikely to have a third playable upload.
            // The second is worth it: VK's first upload may sit on a server this network can't
            // reach while another upload of the same track is on one it can.
            if (match.provider != AudioProviderId.YOUTUBE && streamFailures.merge(match.provider, 1, Int::plus)!! >= 2) {
                tried += match.provider
            }
        }
        if (streamUnavailable) AudioDiagnostics.recordFailure(mediaId, AudioDiagnostics.FailureKind.TEMPORARILY_UNAVAILABLE)
        null
    }

    private suspend fun planFor(query: AudioQuery, match: ProviderMatch): StreamPlan? {
        if (match.provider == AudioProviderId.YOUTUBE) return StreamPlan.YouTube(match.trackId)
        val provider = providers[match.provider] ?: return null
        if (!provider.isReady()) return null
        // A source that takes long to hand over its stream holds the silence: 18 s once before the
        // next source (already found) played (2026-12-08). Soulseek alone needs its peer's time.
        val limit = if (match.provider == AudioProviderId.SOULSEEK) Long.MAX_VALUE else STREAM_TIMEOUT_MS
        var timedOut = false
        val stream = runCatching {
            // Wrapped: a source answering "no stream" (null) is not a timeout.
            val answered = kotlinx.coroutines.withTimeoutOrNull(limit) { listOf(provider.stream(query, match)) }
            if (answered == null) timedOut = true
            answered?.firstOrNull()
        }
            .onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                AudioDiagnostics.warn("stream ${match.provider} ✘ ${query.label()}: ${com.metrolist.music.resolver.AudioDiagnostics.explain(it)}")
            }
            .getOrNull()
        if (stream == null && timedOut) {
            AudioDiagnostics.warn("stream ${match.provider} ✘ ${query.label()}: no stream in ${STREAM_TIMEOUT_MS / 1000} s — the next source")
            return null
        }
        if (stream == null) {
            AudioDiagnostics.warn("stream ${match.provider} ✘ ${query.label()} (track ${match.trackId}): no playable stream")
            return null
        }
        AudioDiagnostics.info("stream ✔ ${query.label()} via ${match.provider} (${stream.mimeType}, ${stream.bitrate / 1000}kbps)")
        return StreamPlan.Direct(match.provider, match.trackId, stream)
    }

    /** Drop a failed in-memory choice; the persisted match can work again after an outage. */
    private fun forgetMemory(query: AudioQuery, match: ProviderMatch) {
        val key = query.cacheKey
        memory.get(key)?.takeIf { it.provider == match.provider && it.trackId == match.trackId }?.let { memory.remove(key) }
    }

    /** A download proved this copy broken; forget the persisted match as well. */
    private fun forget(query: AudioQuery, match: ProviderMatch) {
        forgetMemory(query, match)
        val catalogId = query.catalogId ?: return
        scope.launch { runCatching { database.deleteAudioFallbackMatch(catalogId, match.provider.name) } }
    }

    /**
     * Called by playback/download when a YouTube video id failed to stream for a reason tied to that
     * video (age restriction, removed, region lock): forget every cached match pointing at it.
     */
    fun markYouTubeVideoUnplayable(videoId: String, catalogId: String?) {
        AudioDiagnostics.warn("YouTube video $videoId unplayable — will use another upload/source")
        memory.snapshot().filterValues { it.provider == AudioProviderId.YOUTUBE && it.trackId == videoId }
            .keys.forEach { memory.remove(it) }
        onYouTubeVideoUnplayable?.invoke(videoId)
        if (catalogId != null) {
            scope.launch { runCatching { database.deleteAudioFallbackMatch(catalogId, AudioProviderId.YOUTUBE.name) } }
        }
    }

    private fun String.toProviderId(): AudioProviderId? = AudioProviderId.entries.firstOrNull { it.name == this }

    private fun AudioFallbackMatchEntity.toMatch(): ProviderMatch? {
        val id = provider.toProviderId() ?: return null
        return ProviderMatch(
            provider = id,
            trackId = providerTrackId,
            title = matchedTitle,
            artist = matchedArtist,
            durationMs = null,
            confidence = confidence,
        )
    }

    private const val ARTIST_SEPARATOR = "\u001F"
}
