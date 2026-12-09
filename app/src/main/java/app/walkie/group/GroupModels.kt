package app.walkie.group

/** A virtual frequency inside a group. */
data class Channel(val id: Int, val name: String) {
    val label: String get() = "CH %02d".format(id)
}

enum class Visibility { OPEN, INVITE_ONLY }

data class Member(
    val deviceId: String,
    val nickname: String,
    val channelId: Int,
    val online: Boolean,
)

/** Shared group state, owned by the current (temporary) coordinator and synced to everyone. */
data class GroupInfo(
    val groupId: String,
    val name: String,
    val creatorId: String,
    val visibility: Visibility,
    val coordinatorId: String,
    val epoch: Int,
    val channels: List<Channel>,
    val members: List<Member>,
    /** Current invitation credential (hex). Temporary; rotated by the creator. Not a group encryption key. */
    val inviteToken: String,
    val inviteExpiresAt: Long,
    val protocolVersion: Int = PROTOCOL_VERSION,
) {
    fun member(deviceId: String) = members.firstOrNull { it.deviceId == deviceId }
    fun channel(id: Int) = channels.firstOrNull { it.id == id }
    val onlineCount: Int get() = members.count { it.online }

    companion object {
        const val PROTOCOL_VERSION = 1
        const val MAX_CHANNELS = 16
        const val MAX_MEMBERS = 7 // Nearby P2P_STAR practical limit for a hub phone
        val DEFAULT_CHANNELS = listOf(
            Channel(1, "General"),
            Channel(2, "Speakers"),
            Channel(3, "Technical"),
            Channel(4, "Production"),
            Channel(5, "Security"),
        )
    }
}

/** Who holds the floor on a channel. */
data class Floor(val channelId: Int, val speakerId: String, val speakerName: String)

/** A group seen on the radar. Only what the advert actually says — no fake distance/signal. */
data class RadarEntry(
    val endpointId: String,
    val groupPrefix: String,
    val name: String,
    val open: Boolean,
    val epoch: Int,
    val coordinatorShort: String,
    /** We already belong to this group and can rejoin without a new invite. */
    val known: Boolean = false,
)
