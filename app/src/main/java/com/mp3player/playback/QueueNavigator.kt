package com.mp3player.playback

import com.mp3player.data.entity.SongEntity

/** Pure queue-position rules, kept free of Android types so they can be unit tested. */
object QueueNavigator {

    /**
     * True when both entries are the same recording. Streamed tracks all share id -1,
     * so ids only count when they come from the database.
     */
    fun isSameTrack(a: SongEntity?, b: SongEntity?): Boolean {
        if (a == null || b == null) return false
        if (a.id > 0 || b.id > 0) return a.id == b.id
        if (!a.youtubeVideoId.isNullOrBlank() || !b.youtubeVideoId.isNullOrBlank()) {
            return a.youtubeVideoId == b.youtubeVideoId
        }
        return a.filePath == b.filePath
    }

    /**
     * Queue position after the player moved on to [incoming] by itself. Prefers the following slot,
     * then the nearest match ahead, so a song queued twice never jumps back to its earlier copy.
     */
    fun resolveAdvancedIndex(queue: List<SongEntity>, currentIndex: Int, incoming: SongEntity): Int {
        if (queue.isEmpty()) return currentIndex
        for (offset in 1..queue.size) {
            val index = Math.floorMod(currentIndex + offset, queue.size)
            if (isSameTrack(queue[index], incoming)) return index
        }
        return currentIndex
    }

    /**
     * Ids and position worth persisting. Streamed tracks cannot be restored, so they are dropped
     * and the index is shifted to keep pointing at the same (or the following) library song.
     */
    fun persistable(queue: List<SongEntity>, currentIndex: Int): Pair<List<Int>, Int> {
        val ids = queue.filter { it.id > 0 }.map { it.id }
        val before = queue.take(currentIndex.coerceAtLeast(0)).count { it.id > 0 }
        return ids to before.coerceIn(0, (ids.size - 1).coerceAtLeast(0))
    }
}
