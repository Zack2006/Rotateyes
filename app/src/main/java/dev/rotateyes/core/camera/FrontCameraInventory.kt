// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.core.camera

import dev.rotateyes.core.model.DisplayFoldProfile
import dev.rotateyes.core.model.FrontCameraInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Camera2 discovery shared by the main-thread availability checks and IO camera ranking.
 * A null metadata result is a confirmed non-front lens. An exception means try again later.
 */
internal class FrontCameraInventory(
    private val enumerate: () -> Array<String>,
    private val readFront: (String) -> FrontCameraInfo?
) {
    private class Metadata(val front: FrontCameraInfo?)
    private class Snapshot(val profile: DisplayFoldProfile) {
        @Volatile var ids: Array<String>? = null
        val metadata = ConcurrentHashMap<String, Metadata>()
    }

    private val snapshot = AtomicReference<Snapshot?>()
    private val availability = ConcurrentHashMap<String, Boolean>()

    fun clear() {
        snapshot.set(null)
        availability.clear()
    }

    fun mayHaveBusyFrontCamera(): Boolean {
        if (!availability.containsValue(false)) return false
        val known = snapshot.get()?.metadata ?: return true
        for ((id, available) in availability) {
            if (available) continue
            val meta = known[id] ?: return true
            if (meta.front != null) return true
        }
        return false
    }

    /** Returns true only when the callback can affect front-camera selection. No Camera2 calls here. */
    fun updateAvailability(id: String, available: Boolean): Boolean {
        val previous = availability.put(id, available)
        if (previous == available) return false
        val current = snapshot.get() ?: return !available || previous == false
        val known = current.metadata[id]
        if (known != null && known.front == null) return false
        if (current.ids?.contains(id) != true) {
            // A newly exposed ID invalidates the snapshot, including any in-flight enumeration.
            snapshot.compareAndSet(current, null)
        }
        // Registration delivers an initial available callback for every lens. Only a missing
        // or previously unreadable lens needs a fresh check on that first callback.
        return !available || previous == false || known == null
    }

    private fun snapshotFor(profile: DisplayFoldProfile): Snapshot {
        while (true) {
            val current = snapshot.get()
            if (current?.profile == profile) return current
            val next = Snapshot(profile)
            if (snapshot.compareAndSet(current, next)) return next
        }
    }

    fun listFrontCameras(profile: DisplayFoldProfile, pinnedId: String = ""): List<FrontCameraInfo> {
        val current = snapshotFor(profile)
        val ids = current.ids ?: try {
            enumerate().also { if (it.isNotEmpty()) current.ids = it }
        } catch (_: Exception) {
            return emptyList()
        }
        if (ids.isEmpty()) return emptyList()
        // Camera2 can refuse characteristics while the lens is in use. An enumerated pin
        // must not be treated as a removed ID and routed to the opposite panel.
        if (pinnedId.isNotEmpty() && availability[pinnedId] == false && pinnedId in ids) return emptyList()
        val cameras = ArrayList<FrontCameraInfo>(2)
        for (id in ids) {
            val meta = try {
                current.metadata.getOrPut(id) { Metadata(readFront(id)) }
            } catch (_: Exception) {
                if (id == pinnedId) return emptyList()
                continue
            }
            val front = meta.front ?: continue
            cameras += if (availability[id] == false) front.copy(isAvailable = false) else front
        }
        return if (snapshot.get() === current) cameras else emptyList()
    }
}
