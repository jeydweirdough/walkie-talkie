package app.walkie.group

/** Per-channel half-duplex floor arbitration. Pure; run only by the coordinator. */
class FloorControl(private val maxTalkMs: Long = 60_000) {
    private data class Hold(val floor: Floor, val since: Long)
    private val holds = mutableMapOf<Int, Hold>()

    val floors: List<Floor> get() = holds.values.map { it.floor }.sortedBy { it.channelId }
    fun holder(channelId: Int): String? = holds[channelId]?.floor?.speakerId

    /** @return true if granted (free, or already held by the same speaker). */
    fun request(channelId: Int, speakerId: String, speakerName: String, now: Long): Boolean {
        val current = holds[channelId]
        if (current != null && current.floor.speakerId != speakerId) return false
        // A speaker can only hold one channel at a time.
        releaseAll(speakerId)
        holds[channelId] = Hold(Floor(channelId, speakerId, speakerName), current?.since ?: now)
        return true
    }

    fun release(channelId: Int, speakerId: String): Boolean =
        if (holds[channelId]?.floor?.speakerId == speakerId) { holds.remove(channelId); true } else false

    /** Releases everything [speakerId] holds (disconnect, channel switch). @return true if anything changed. */
    fun releaseAll(speakerId: String): Boolean = holds.entries.removeAll { it.value.floor.speakerId == speakerId }

    /** Revokes floors held past the transmission timeout. @return the revoked floors. */
    fun expire(now: Long): List<Floor> {
        val expired = holds.values.filter { now - it.since >= maxTalkMs }.map { it.floor }
        expired.forEach { holds.remove(it.channelId) }
        return expired
    }

    fun clear() = holds.clear()
}

/** Coordinator failover: who takes over, and how long each candidate waits first. */
object Election {
    const val BASE_WAIT_MS = 3_000L
    const val STEP_WAIT_MS = 5_000L

    /** Deterministic rank among members still believed online, excluding the lost coordinator. */
    fun rank(info: GroupInfo, selfId: String, lostCoordinatorId: String): Int {
        val candidates = info.members
            .filter { (it.online || it.deviceId == selfId) && it.deviceId != lostCoordinatorId }
            .map { it.deviceId }
            .let { if (selfId in it) it else it + selfId }
            .sorted()
        return candidates.indexOf(selfId)
    }

    fun waitMs(rank: Int): Long = if (rank == 0) BASE_WAIT_MS else BASE_WAIT_MS + rank * STEP_WAIT_MS

    /** When two coordinators of one group meet, the one this returns true for must yield. */
    fun shouldYield(myEpoch: Int, myShort: String, otherEpoch: Int, otherShort: String): Boolean =
        otherEpoch > myEpoch || (otherEpoch == myEpoch && otherShort < myShort)
}
