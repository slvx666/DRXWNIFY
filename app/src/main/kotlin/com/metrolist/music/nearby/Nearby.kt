/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.nearby

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.metrolist.music.MainActivity
import com.metrolist.music.R
import com.metrolist.music.friends.FriendsHub
import com.metrolist.music.friends.Nostr
import com.metrolist.music.friends.NostrEvent
import com.metrolist.music.friends.RelayPool
import com.metrolist.music.friends.Secp256k1
import com.metrolist.music.friends.toHex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * "People nearby": while it is on, the phone tells phones around it a random key over Bluetooth
 * and hears theirs. A key says nothing by itself; who it belongs to is a small card on the same
 * Nostr relays the chats use, encrypted with that key, so only someone who was close enough to
 * hear it can read the card. No server of ours, no location anywhere.
 *
 * The card is signed by a throwaway key (relays don't learn which profiles use this), and inside it
 * the profile's own key signs the lookup tag, so nobody can pass themselves off as someone else.
 * A heard key that can't be looked up yet (no internet in the metro) is kept and tried again later.
 */
object Nearby {
    /** How close counts, as the weakest signal still taken (dBm; a rough guide, walls and bags change it). */
    enum class Range(val minRssi: Int) { CLOSE(-65), CAR(-80), ROOM(-92) }

    /** How long a search runs before it turns itself off; 0 = until switched off. */
    enum class Limit(val minutes: Int) { M30(30), H1(60), H2(120), H4(240), NONE(0) }

    /** How long met people stay on the list. */
    enum class Memory(val hours: Int) { DAY(24), THREE_DAYS(72), WEEK(168) }

    data class Settings(
        val limit: Limit = Limit.H1,
        val range: Range = Range.CAR,
        /** Others can see this phone; off = only looking. */
        val visible: Boolean = true,
        val notify: Boolean = true,
        val memory: Memory = Memory.DAY,
    )

    data class Encounter(
        val pubkey: String,
        val name: String,
        val avatar: String?,
        val firstAt: Long,
        val lastAt: Long,
        /** Separate times close by (a break of [VISIT_GAP_MS] starts a new one). */
        val times: Int,
    )

    enum class Problem { BLUETOOTH_OFF, NO_PERMISSION, CANT_SHOW_MYSELF, SCAN_FAILED }

    data class Run(val startedAt: Long, val stopsAt: Long)

    /** A key heard over the air; [pubkey] once the card behind it is read. */
    private data class Sighting(
        val key: String,
        val firstAt: Long,
        var lastAt: Long,
        var pubkey: String? = null,
        var tries: Int = 0,
        var nextTryAt: Long = 0,
        var dead: Boolean = false,
    )

    const val MANUFACTURER_ID = 0xFFFF
    /** "DX" and the format version, before the 16-byte key. */
    val MAGIC = byteArrayOf(0x44, 0x58, 0x01)
    const val KEY_BYTES = 16
    const val ROTATE_MS = 15 * 60_000L

    private const val VISIT_GAP_MS = 10 * 60_000L
    private const val RENOTIFY_MS = 3 * 60 * 60_000L
    private const val CARD_LIFETIME_S = 3 * 24 * 3600L
    private const val LOOKUP_WAIT_MS = 8_000L
    private const val PROOF_D = "drxw-near-proof"
    private const val CARD_D_PREFIX = "drxw-near:"
    private const val CHANNEL_FOUND = "nearby_found"
    private const val MAX_SIGHTINGS = 400

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val random = SecureRandom()
    private val lock = Any()
    private val lookupMutex = Mutex()

    private var app: Context? = null
    private var prefs: SharedPreferences? = null
    private val sightings = LinkedHashMap<String, Sighting>()
    private val ownKeys = ArrayDeque<String>()
    private val lastNotified = HashMap<String, Long>()

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings

    private val _run = MutableStateFlow<Run?>(null)
    /** The search going on now, or null. */
    val run: StateFlow<Run?> = _run

    private val _problem = MutableStateFlow<Problem?>(null)
    val problem: StateFlow<Problem?> = _problem

    private val _encounters = MutableStateFlow<List<Encounter>>(emptyList())
    /** Met people, last met first (hidden ones included: the screen filters them). */
    val encounters: StateFlow<List<Encounter>> = _encounters

    private val _hidden = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Hidden people: pubkey → name, never shown or announced again. */
    val hidden: StateFlow<Map<String, String>> = _hidden

    private val _waiting = MutableStateFlow(0)
    /** People heard but not yet known (their card wasn't reachable: no internet). */
    val waiting: StateFlow<Int> = _waiting

    fun init(context: Context) {
        if (app != null) return
        synchronized(lock) {
            if (app != null) return
            val c = context.applicationContext
            val p = c.getSharedPreferences("nearby", Context.MODE_PRIVATE)
            prefs = p
            _settings.value = Settings(
                limit = enumOr(p.getString("limit", null), Limit.H1),
                range = enumOr(p.getString("range", null), Range.CAR),
                visible = p.getBoolean("visible", true),
                notify = p.getBoolean("notify", true),
                memory = enumOr(p.getString("memory", null), Memory.DAY),
            )
            _hidden.value = runCatching {
                val o = JSONObject(p.getString("hidden", "{}") ?: "{}")
                o.keys().asSequence().associateWith { o.optString(it) }
            }.getOrDefault(emptyMap())
            _encounters.value = runCatching { encountersFromJson(JSONArray(p.getString("met", "[]"))) }.getOrDefault(emptyList())
            runCatching {
                val a = JSONArray(p.getString("heard", "[]"))
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    val s = Sighting(
                        key = o.getString("k"), firstAt = o.getLong("f"), lastAt = o.getLong("l"),
                        pubkey = o.optString("p").ifBlank { null }, tries = o.optInt("t"),
                        nextTryAt = 0, dead = o.optBoolean("d"),
                    )
                    sightings[s.key] = s
                }
            }
            val started = p.getLong("startedAt", 0)
            if (started > 0) _run.value = Run(started, p.getLong("stopsAt", 0))
            app = c
            prune()
        }
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
        name?.let { n -> enumValues<T>().firstOrNull { it.name == n } } ?: default

    // ── Settings ─────────────────────────────────────────────────────────────────────────────────

    fun update(change: (Settings) -> Settings) {
        val old = _settings.value
        val new = change(old)
        _settings.value = new
        prefs?.edit()
            ?.putString("limit", new.limit.name)
            ?.putString("range", new.range.name)
            ?.putBoolean("visible", new.visible)
            ?.putBoolean("notify", new.notify)
            ?.putString("memory", new.memory.name)
            ?.apply()
        val current = _run.value
        if (current != null && new.limit != old.limit) {
            // A new limit counts from the start of this search; one already past ends it.
            val stopsAt = if (new.limit.minutes == 0) 0 else current.startedAt + new.limit.minutes * 60_000L
            setRun(current.copy(stopsAt = stopsAt))
        }
        if (new.visible != old.visible && current != null) app?.let { NearbyService.refresh(it) }
        if (new.memory != old.memory) synchronized(lock) { prune() }
    }

    fun hide(pubkey: String, name: String) {
        _hidden.value = _hidden.value + (pubkey to name)
        saveHidden()
    }

    fun unhide(pubkey: String) {
        _hidden.value = _hidden.value - pubkey
        saveHidden()
    }

    private fun saveHidden() {
        val o = JSONObject()
        _hidden.value.forEach { (k, v) -> o.put(k, v) }
        prefs?.edit()?.putString("hidden", o.toString())?.apply()
    }

    fun remove(pubkey: String) = synchronized(lock) {
        _encounters.value = _encounters.value.filterNot { it.pubkey == pubkey }
        saveEncounters()
    }

    fun clear() = synchronized(lock) {
        _encounters.value = emptyList()
        sightings.clear()
        saveEncounters()
        saveSightings()
        _waiting.value = 0
    }

    // ── Start / stop ─────────────────────────────────────────────────────────────────────────────

    fun hasProfile(): Boolean = FriendsHub.profile.value != null && FriendsHub.secretKeyOrNull() != null

    fun start(context: Context) {
        init(context)
        val now = System.currentTimeMillis()
        val minutes = _settings.value.limit.minutes
        setRun(Run(now, if (minutes == 0) 0 else now + minutes * 60_000L))
        _problem.value = null
        ContextCompat.startForegroundService(context, Intent(context, NearbyService::class.java))
    }

    fun stop(context: Context) {
        setRun(null)
        _problem.value = null
        context.stopService(Intent(context, NearbyService::class.java))
    }

    internal fun setRun(run: Run?) {
        _run.value = run
        prefs?.edit()?.putLong("startedAt", run?.startedAt ?: 0)?.putLong("stopsAt", run?.stopsAt ?: 0)?.apply()
    }

    internal fun setProblem(problem: Problem?) {
        _problem.value = problem
    }

    // ── Own key ──────────────────────────────────────────────────────────────────────────────────

    /**
     * A fresh key for the air, its card put on the relays first. Null without a profile.
     * The card lives [CARD_LIFETIME_S] (relays drop it then), long enough for someone who heard the
     * key underground to look it up in the evening.
     */
    fun newBeacon(): ByteArray? {
        val sk = FriendsHub.secretKeyOrNull() ?: return null
        val me = FriendsHub.profile.value ?: return null
        val key = ByteArray(KEY_BYTES).also(random::nextBytes)
        val lookup = lookupTag(key)
        synchronized(lock) {
            ownKeys.addLast(key.toHex())
            while (ownKeys.size > 8) ownKeys.removeFirst()
        }
        runCatching {
            val proof = Nostr.sign(sk, Nostr.KIND_APP_DATA, listOf(listOf("d", PROOF_D), listOf("x", lookup)), "")
            val inner = JSONObject()
                .put("v", 1)
                .put("proof", proof.toJson())
                .put("name", me.name)
                .apply { me.avatar?.let { put("pic", it) } }
            val throwaway = throwawayKey()
            val expiration = System.currentTimeMillis() / 1000 + CARD_LIFETIME_S
            val card = Nostr.sign(
                throwaway, Nostr.KIND_APP_DATA,
                listOf(listOf("d", CARD_D_PREFIX + lookup), listOf("expiration", expiration.toString())),
                seal(key, inner.toString()),
            )
            RelayPool.publish(card)
        }.onFailure { Timber.w(it, "Nearby: card not published") }
        return key
    }

    private fun throwawayKey(): ByteArray {
        while (true) {
            val sk = ByteArray(32).also(random::nextBytes)
            if (runCatching { Secp256k1.publicKey(sk) }.isSuccess) return sk
        }
    }

    // ── Heard keys ───────────────────────────────────────────────────────────────────────────────

    /** A key heard at [rssi]: too far ones are ignored. Called from the Bluetooth thread. */
    fun onHeard(key: String, rssi: Int) {
        if (rssi < _settings.value.range.minRssi) return
        val now = System.currentTimeMillis()
        var known: String? = null
        synchronized(lock) {
            if (key in ownKeys) return
            val s = sightings[key]
            if (s == null) {
                sightings[key] = Sighting(key, now, now)
                while (sightings.size > MAX_SIGHTINGS) sightings.remove(sightings.keys.first())
                updateWaiting()
                saveSightings()
            } else {
                // Seen again: the time on the list moves on, without asking the relays again.
                val sinceLast = now - s.lastAt
                s.lastAt = now
                known = s.pubkey
                if (known != null && sinceLast > 30_000) touch(known!!, now)
                if (sinceLast > 60_000) saveSightings()
            }
        }
        if (known == null) scope.launch { lookUpDue() }
    }

    private fun touch(pubkey: String, now: Long) {
        val list = _encounters.value
        val e = list.firstOrNull { it.pubkey == pubkey } ?: return
        val times = if (now - e.lastAt > VISIT_GAP_MS) e.times + 1 else e.times
        _encounters.value = (listOf(e.copy(lastAt = now, times = times)) + list.filterNot { it.pubkey == pubkey })
        saveEncounters()
    }

    /** Looks up every heard key whose turn has come; the screen calls it too (when the search is off). */
    suspend fun lookUpDue() {
        if (app == null) return
        lookupMutex.withLock {
            val now = System.currentTimeMillis()
            val due = synchronized(lock) {
                sightings.values.filter { it.pubkey == null && !it.dead && it.nextTryAt <= now }.map { it.key }
            }
            if (due.isEmpty()) return
            due.chunked(40).forEach { lookUp(it) }
        }
    }

    private suspend fun lookUp(keys: List<String>) {
        val byTag = keys.associateBy { lookupTag(it.hexBytes()) }
        val found = java.util.concurrent.ConcurrentHashMap<String, Pair<String, JSONObject>>()
        val all = CompletableDeferred<Unit>()
        val filter = JSONObject()
            .put("kinds", JSONArray().put(Nostr.KIND_APP_DATA))
            .put("#d", JSONArray().apply { byTag.keys.forEach { put(CARD_D_PREFIX + it) } })
            .put("limit", byTag.size * 2)
        val id = RelayPool.subscribe(listOf(filter)) { event ->
            val tag = event.tag("d")?.removePrefix(CARD_D_PREFIX) ?: return@subscribe
            val key = byTag[tag] ?: return@subscribe
            if (found.containsKey(key)) return@subscribe
            val card = openCard(key, tag, event) ?: return@subscribe
            found[key] = card
            if (found.size == byTag.size) all.complete(Unit)
        }
        withTimeoutOrNull(LOOKUP_WAIT_MS) { all.await() }
        RelayPool.close(id)

        val now = System.currentTimeMillis()
        val me = FriendsHub.profile.value?.pubkey
        val announce = mutableListOf<Encounter>()
        synchronized(lock) {
            keys.forEach { key ->
                val s = sightings[key] ?: return@forEach
                val card = found[key]
                if (card == null) {
                    s.tries++
                    // Soon at first (the card may still be on its way), then rarely; given up after
                    // its card would have expired anyway.
                    val wait = when (s.tries) { 1 -> 10_000L; 2 -> 30_000L; 3 -> 60_000L; 4 -> 3 * 60_000L; else -> 10 * 60_000L }
                    s.nextTryAt = now + wait
                    if (now - s.firstAt > CARD_LIFETIME_S * 1000) s.dead = true
                    return@forEach
                }
                val (pubkey, o) = card
                s.pubkey = pubkey
                if (pubkey == me) return@forEach
                val name = o.optString("name").trim().ifBlank { "?" }
                val pic = o.optString("pic").takeIf { it.isNotBlank() && it.length < 40_000 }
                val list = _encounters.value
                val old = list.firstOrNull { it.pubkey == pubkey }
                val updated = if (old == null) {
                    Encounter(pubkey, name, pic, s.firstAt, s.lastAt, 1)
                } else {
                    old.copy(
                        name = name, avatar = pic ?: old.avatar,
                        firstAt = minOf(old.firstAt, s.firstAt),
                        lastAt = maxOf(old.lastAt, s.lastAt),
                        times = if (s.firstAt - old.lastAt > VISIT_GAP_MS) old.times + 1 else old.times,
                    )
                }
                _encounters.value = (list.filterNot { it.pubkey == pubkey } + updated).sortedByDescending { it.lastAt }
                // Someone still around (their key just changed) isn't announced again.
                val notifiedAt = maxOf(lastNotified[pubkey] ?: 0L, old?.lastAt ?: 0L)
                if (pubkey !in _hidden.value && now - notifiedAt > RENOTIFY_MS && now - s.lastAt < 30 * 60_000L) {
                    lastNotified[pubkey] = now
                    announce += updated
                }
            }
            saveEncounters()
            saveSightings()
            updateWaiting()
        }
        if (_settings.value.notify) announce.forEach(::notifyFound)
    }

    /** (pubkey, card) when [event] is a real card for [key]: it opens with the key and its owner signed it. */
    private fun openCard(key: String, tag: String, event: NostrEvent): Pair<String, JSONObject>? = runCatching {
        val plain = open(key.hexBytes(), event.content) ?: return null
        val o = JSONObject(plain)
        val proof = NostrEvent.fromJson(o.getJSONObject("proof")) ?: return null
        if (proof.tag("d") != PROOF_D || proof.tag("x") != tag || !proof.isValid()) return null
        // A card is only good near the time it was made: a key overheard and played back elsewhere
        // later doesn't make its owner appear there.
        val heardAt = synchronized(lock) { sightings[key]?.firstAt } ?: return null
        val madeAt = proof.createdAt * 1000
        if (heardAt < madeAt - 10 * 60_000L || heardAt > madeAt + ROTATE_MS + 20 * 60_000L) return null
        proof.pubkey to o
    }.getOrNull()

    // ── Keeping ──────────────────────────────────────────────────────────────────────────────────

    private fun prune() {
        val cutoff = System.currentTimeMillis() - _settings.value.memory.hours * 3600_000L
        _encounters.value = _encounters.value.filter { it.lastAt >= cutoff }.sortedByDescending { it.lastAt }
        val heardCutoff = System.currentTimeMillis() - maxOf(_settings.value.memory.hours * 3600_000L, CARD_LIFETIME_S * 1000)
        sightings.values.removeAll { it.lastAt < heardCutoff }
        updateWaiting()
        saveEncounters()
        saveSightings()
    }

    /** Drops what is older than the memory setting (the service calls it now and then). */
    fun pruneNow() = synchronized(lock) { prune() }

    private fun updateWaiting() {
        _waiting.value = sightings.values.count { it.pubkey == null && !it.dead }
    }

    private fun saveEncounters() {
        val a = JSONArray()
        _encounters.value.forEach { e ->
            a.put(
                JSONObject().put("p", e.pubkey).put("n", e.name).put("f", e.firstAt).put("l", e.lastAt).put("t", e.times)
                    .apply { e.avatar?.let { put("a", it) } },
            )
        }
        prefs?.edit()?.putString("met", a.toString())?.apply()
    }

    private fun encountersFromJson(a: JSONArray) = (0 until a.length()).mapNotNull { i ->
        val o = a.optJSONObject(i) ?: return@mapNotNull null
        Encounter(
            pubkey = o.getString("p"), name = o.optString("n"), avatar = o.optString("a").ifBlank { null },
            firstAt = o.getLong("f"), lastAt = o.getLong("l"), times = o.optInt("t", 1),
        )
    }

    private fun saveSightings() {
        val a = JSONArray()
        sightings.values.forEach { s ->
            a.put(
                JSONObject().put("k", s.key).put("f", s.firstAt).put("l", s.lastAt).put("t", s.tries).put("d", s.dead)
                    .apply { s.pubkey?.let { put("p", it) } },
            )
        }
        prefs?.edit()?.putString("heard", a.toString())?.apply()
    }

    // ── Notifications ────────────────────────────────────────────────────────────────────────────

    private fun notifyFound(e: Encounter) {
        val c = app ?: return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_FOUND) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_FOUND, c.getString(R.string.nearby_channel_found), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        if (!nm.areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(
            c, 5200,
            Intent(c, MainActivity::class.java).putExtra(MainActivity.EXTRA_ROUTE, NearbyService.ROUTE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val picture = e.avatar?.let {
            runCatching {
                val bytes = android.util.Base64.decode(it, android.util.Base64.DEFAULT)
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
        val n = NotificationCompat.Builder(c, CHANNEL_FOUND)
            .setSmallIcon(R.drawable.ic_stat_dx)
            .also { com.metrolist.music.utils.NotificationBranding.brand(it, c) }
            .setContentTitle(c.getString(R.string.nearby_notif_found, e.name))
            .setContentText(c.getString(R.string.nearby_notif_found_text, hoursText(c, _settings.value.memory)))
            .setStyle(NotificationCompat.BigTextStyle().bigText(c.getString(R.string.nearby_notif_found_text, hoursText(c, _settings.value.memory))))
            .apply { picture?.let { setLargeIcon(it) } }
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(5200 + (e.pubkey.hashCode() and 0xfff), n) }
    }

    fun hoursText(c: Context, memory: Memory): String = when (memory) {
        Memory.DAY -> c.getString(R.string.nearby_keep_day_short)
        Memory.THREE_DAYS -> c.getString(R.string.nearby_keep_3days_short)
        Memory.WEEK -> c.getString(R.string.nearby_keep_week_short)
    }

    // ── Crypto ───────────────────────────────────────────────────────────────────────────────────

    private fun lookupTag(key: ByteArray): String =
        Secp256k1.sha256("drxw-near/id".toByteArray() + key).toHex().take(32)

    private fun sealKey(key: ByteArray) = SecretKeySpec(Secp256k1.sha256("drxw-near/key".toByteArray() + key), "AES")

    private fun seal(key: ByteArray, plain: String): String {
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sealKey(key), GCMParameterSpec(128, iv))
        val out = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(iv + out, android.util.Base64.NO_WRAP)
    }

    private fun open(key: ByteArray, sealed: String): String? = runCatching {
        val all = android.util.Base64.decode(sealed, android.util.Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, sealKey(key), GCMParameterSpec(128, all, 0, 12))
        String(cipher.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
    }.getOrNull()

    private fun String.hexBytes(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
