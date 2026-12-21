package com.metrolist.music.catalog

/** The access key in owner_audio_accessKey changes between reads and must never be exported here. */
internal object VkLibraryKey {
    fun scope(userId: String?): String =
        "v1:" + (userId?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: "local") + ":"

    fun userOf(scope: String): Long? =
        scope.removePrefix("v1:").removeSuffix(":").toLongOrNull()?.takeIf { it > 0 && scope == "v1:$it:" }

    /** Legacy "VK" rows belong to the first known account, even after switching logins. */
    const val LEGACY_OWNER = "__vk_default_owner"
    fun ownerTag(scope: String): String = userOf(scope)?.let { "VK@$it" } ?: "VK"

    fun ownerForSession(record: String, legacy: String?, scope: String): String {
        if (record != "VK" && !record.startsWith("VK@")) return record
        val owner = if (record == "VK") legacy ?: record else record
        return if (owner == ownerTag(scope)) "VK" else owner
    }

    fun base(value: String): String? {
        val id = value.removePrefix("mfb:")
        if (!id.startsWith("src:VK:")) return null
        return baseOfRaw(id.removePrefix("src:VK:"))
    }

    fun baseOfRaw(raw: String): String? {
        val owner = raw.substringBefore('_').toLongOrNull()?.takeIf { it != 0L } ?: return null
        val audio = raw.substringAfter('_', "").substringBefore('_').toLongOrNull()?.takeIf { it > 0 } ?: return null
        return owner.toString() + "_" + audio
    }

    /** VK copy ownership, not the original uploader, determines which account a pair belongs to. */
    fun ownedCopy(value: Any?, user: Long): String? =
        (value as? String)?.let(::baseOfRaw)?.takeIf { it.substringBefore('_').toLongOrNull() == user }

    /** A copy can have a new id after re-adding the same original under another access key. */
    fun counterparts(id: String, scope: String, saved: Map<String, *>): Set<String> {
        val groups = copyGroups(scope, saved)
        val group = groups[id] ?: return emptySet()
        return groups.filterValues { it == group }.keys - id
    }

    /** Build once per sync, not once per liked song. Only this login's saved copies count. */
    fun copyGroups(scope: String, saved: Map<String, *>): Map<String, String> {
        val links = copyLinks(scope, saved)
        if (links.isEmpty()) return emptyMap()
        val groups = hashMapOf<String, String>()
        val pending = ArrayDeque<String>()
        for (root in links.keys) {
            if (root in groups) continue
            groups[root] = root
            pending.add(root)
            while (pending.isNotEmpty()) {
                for (peer in links[pending.removeFirst()].orEmpty()) {
                    if (groups.putIfAbsent(peer, root) == null) pending.add(peer)
                }
            }
        }
        return groups
    }

    internal fun copyLinks(scope: String, saved: Map<String, *>): Map<String, Set<String>> {
        val user = userOf(scope) ?: return emptyMap()
        val links = hashMapOf<String, MutableSet<String>>()
        for ((key, value) in saved) {
            val copy = ownedCopy(value, user) ?: continue
            val original = baseOfRaw(key) ?: continue
            if (original == copy) continue
            links.getOrPut(original) { linkedSetOf() } += copy
            links.getOrPut(copy) { linkedSetOf() } += original
        }
        return links
    }

    /** Keep labels valid for Android's preferences XML, including an emoji at the length limit. */
    fun label(title: String, base: String): String {
        val clean = title.trim()
        val label = buildString {
            var i = 0
            var count = 0
            while (i < clean.length && count < 240) {
                val cp = clean.codePointAt(i)
                i += Character.charCount(cp)
                if (cp in 0x20..0xd7ff || cp in 0xe000..0xfffd || cp in 0x10000..0x10ffff) {
                    appendCodePoint(cp)
                    count++
                }
            }
        }
        return label.ifBlank { "VK · " + base.substringAfter('_') }
    }
}

/** An immutable, account-scoped view. Readers always see matching labels and aliases. */
internal class VkExclusionIndex private constructor(
    val scope: String,
    val entries: Map<String, String>,
    val aliases: Map<String, String>,
) {
    companion object {
        fun read(scope: String, all: Map<String, *>): VkExclusionIndex {
            val labels = linkedMapOf<String, String>()
            val links = hashMapOf<String, String>()
            if (scope.isNotEmpty()) for ((key, value) in all) {
                if (value !is String) continue
                val alias = key.startsWith("alias:")
                val scoped = if (alias) key.removePrefix("alias:") else key
                if (!scoped.startsWith(scope)) continue
                val raw = scoped.removePrefix(scope)
                if (VkLibraryKey.baseOfRaw(raw) != raw) continue
                if (alias) links[scoped] = value else labels[scoped] = value
            }
            links.entries.removeAll { (alias, target) -> alias in labels || target !in labels }
            return VkExclusionIndex(scope, labels, links)
        }
    }

    fun keyFor(id: String): String? {
        if (entries.isEmpty()) return null
        val key = scope + (VkLibraryKey.base(id) ?: return null)
        return aliases[key] ?: key.takeIf { it in entries }
    }

    fun exclude(id: String, title: String, saved: Map<String, *>): VkExclusionIndex {
        if (scope.isEmpty()) return this
        val base = VkLibraryKey.base(id) ?: return this
        val keys = VkLibraryKey.counterparts(base, scope, saved).mapTo(linkedSetOf(scope + base)) { scope + it }
        // A mapping may have become known only after an earlier offline unlike.
        val existing = keys.mapNotNullTo(linkedSetOf()) { aliases[it] ?: it.takeIf(entries::containsKey) }
        val key = existing.firstOrNull() ?: (scope + base)
        if (existing.size == 1 && keys.all { it == key || aliases[it] == key }) return this
        val labels = if (existing.isEmpty()) entries + (key to VkLibraryKey.label(title, base))
            else entries - (existing - key)
        val links = aliases.toMutableMap()
        if (existing.size > 1) aliases.forEach { (alias, target) -> if (target in existing) links[alias] = key }
        for (alias in keys + existing) if (alias != key) links[alias] = key
        return VkExclusionIndex(scope, labels, links)
    }

    fun restore(key: String, saved: Map<String, *> = emptyMap<String, String>()): VkExclusionIndex {
        if (scope.isEmpty() || !key.startsWith(scope)) return this
        val startRaw = key.removePrefix(scope)
        if (VkLibraryKey.baseOfRaw(startRaw) != startRaw) return this
        val links = VkLibraryKey.copyLinks(scope, saved)
        val targets = hashSetOf<String>()
        val seen = hashSetOf(startRaw)
        val pending = ArrayDeque<String>().apply { add(startRaw) }
        while (pending.isNotEmpty()) {
            val raw = pending.removeFirst()
            val scoped = scope + raw
            val target = aliases[scoped] ?: scoped.takeIf(entries::containsKey)
            if (target != null && targets.add(target)) {
                if (target.startsWith(scope)) {
                    val targetRaw = target.removePrefix(scope)
                    if (seen.add(targetRaw)) pending.add(targetRaw)
                }
                for ((alias, to) in aliases) {
                    if (to == target && alias.startsWith(scope)) {
                        val aliasRaw = alias.removePrefix(scope)
                        if (seen.add(aliasRaw)) pending.add(aliasRaw)
                    }
                }
            }
            for (peer in links[raw].orEmpty()) {
                if (seen.add(peer)) pending.add(peer)
            }
        }
        if (targets.isEmpty()) return this
        return VkExclusionIndex(scope, entries - targets, aliases.filterValues { it !in targets })
    }

    /** Synchronize this scope's string keys on disk so stale or conflicting aliases cannot resurrect. */
    fun writeTo(all: Map<String, *>, remove: (String) -> Unit, putString: (String, String) -> Unit) {
        if (scope.isEmpty()) return
        val stale = mutableListOf<String>()
        for ((key, value) in all) {
            if (value !is String) continue
            val alias = key.startsWith("alias:")
            val scoped = if (alias) key.removePrefix("alias:") else key
            if (!scoped.startsWith(scope)) continue
            val kept = if (alias) scoped in aliases else scoped in entries
            if (!kept) stale += key
        }
        stale.forEach(remove)
        entries.forEach { (key, title) -> if (all[key] != title) putString(key, title) }
        aliases.forEach { (alias, target) -> if (all["alias:$alias"] != target) putString("alias:$alias", target) }
    }
}
