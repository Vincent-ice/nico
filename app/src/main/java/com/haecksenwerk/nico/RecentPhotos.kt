package com.haecksenwerk.nico

import com.haecksenwerk.nico.ptp.PtpConstants
import com.haecksenwerk.nico.ptp.PtpObjectInfo

/** One card visit. Keep only identifiers for unvisited objects, and metadata for requested pages.
 * PTP does not specify chronological ordering. Probe both ends of each folder and prefer the
 * more recent end, falling back to reverse camera order. No full-card metadata sort. */
internal class RecentPhotos(
    stores: List<Long>,
    private val handles: suspend (Long, Long) -> LongArray,
    private val info: suspend (Long) -> PtpObjectInfo?
) {
    private data class Folder(val store: Long, val parent: Long)
    private val pending = ArrayDeque<Folder>().apply { stores.forEach { addLast(Folder(it,0L)) } }
    private val seen = hashSetOf<Long>()
    private val samples = mutableMapOf<Long, PtpObjectInfo?>()
    private val keys = mutableMapOf<Triple<Long,Long,String>,Int>()
    private val items = mutableListOf<PtpObjectInfo>()
    val photos: List<PtpObjectInfo> get() = items
    private var store = 0L
    private var ids = LongArray(0)
    private var at = 0
    private var step = -1
    val more get() = at in ids.indices || pending.isNotEmpty()

    private suspend fun sample(id: Long): PtpObjectInfo? {
        if (id !in samples) samples[id] = info(id)
        return samples[id]
    }

    // Bound work even on cards with many movies, folders or unsupported objects.
    suspend fun nextPage(limit: Int = 10, active: () -> Boolean) {
        val start = items.size
        var budget = 40
        while (items.size - start < limit.coerceIn(1,10) && more && active() && budget > 0) {
            if (at !in ids.indices) {
                budget--
                val dir = pending.removeFirst()
                store = dir.store
                ids = handles(store,dir.parent)
                step = -1
                at = ids.lastIndex
                if (ids.size > 1 && active() && ids.first() !in seen && ids.last() !in seen) {
                    val a = sample(ids.first())
                    if (!active()) return
                    val b = sample(ids.last())
                    if (a != null && b != null && a.objectFormat == b.objectFormat &&
                        a.captureDate.isNotBlank() && b.captureDate.isNotBlank() && a.captureDate > b.captureDate) {
                        step = 1
                        at = 0
                    }
                }
                continue
            }
            val id = ids[at]
            at += step
            if (!seen.add(id)) continue
            budget--
            val obj = (if (id in samples) samples.remove(id) else info(id)) ?: continue
            if (obj.objectFormat == PtpConstants.OBJ_FORMAT_ASSOCIATION) {
                pending.addLast(Folder(store,id))
                continue
            }
            val name = obj.filename.lowercase()
            if (name.substringAfterLast('.') !in extensions) continue
            val key = Triple(obj.storageId,obj.parentObject,name.substringBeforeLast('.'))
            val old = keys[key]
            if (old == null) {
                keys[key] = items.size
                items.add(obj)
            } else if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
                items[old] = obj
            }
        }
        // Sort only the appended batch. Keep existing selection stable.
        val batch = items.subList(start,items.size)
        batch.sortWith(compareByDescending<PtpObjectInfo> { it.captureDate }.thenByDescending { it.filename })
        for (i in start until items.size) {
            val o = items[i]
            keys[Triple(o.storageId,o.parentObject,o.filename.lowercase().substringBeforeLast('.'))] = i
        }
    }
    private companion object { val extensions = setOf("jpg","jpeg","nef") }
}

internal class PhotoSelection {
    var index = 0
        private set
    var generation = 0
        private set
    var pendingAdvance = false
        private set
    var hd = false
        private set
    fun move(delta: Int, size: Int, more: Boolean): Boolean {
        pendingAdvance = false
        if (index + delta in 0 until size) {
            index += delta
            hd = false
            generation++
            return true
        }
        if (delta > 0 && more) {
            pendingAdvance = true
            return true
        }
        return false
    }
    fun finishPage(size: Int) {
        if (pendingAdvance && index + 1 < size) move(1, size, false)
        pendingAdvance = false
    }
    fun detail() { hd = true; generation++ }
}
