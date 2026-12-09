package app.walkie.group

/** Endpoint name a coordinator advertises: `G1|<gid12>|o|<epoch>|<coord8>|<name>`. */
object Advert {
    const val PREFIX_LEN = 12

    fun encode(info: GroupInfo): String {
        val name = info.name.replace('|', ' ').take(24)
        val mode = if (info.visibility == Visibility.OPEN) "o" else "i"
        return "G1|${info.groupId.take(PREFIX_LEN)}|$mode|${info.epoch}|${info.coordinatorId.take(8)}|$name"
    }

    fun decode(endpointId: String, raw: String): RadarEntry? {
        val parts = raw.split('|', limit = 6)
        if (parts.size != 6 || parts[0] != "G1") return null
        val prefix = parts[1].takeIf { it.length == PREFIX_LEN && it.all { c -> c in "0123456789abcdef" } } ?: return null
        val open = when (parts[2]) { "o" -> true; "i" -> false; else -> return null }
        val epoch = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return RadarEntry(endpointId, prefix, parts[5].ifBlank { "Group" }, open, epoch, parts[4])
    }
}
