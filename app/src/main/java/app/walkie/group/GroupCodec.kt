package app.walkie.group

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

/** Group-layer messages carried inside authenticated link App frames. */
sealed interface GroupMsg {
    data class Join(val groupPrefix: String, val nickname: String, val channelId: Int, val proof: String?) : GroupMsg
    data class Welcome(val info: GroupInfo, val floors: List<Floor>) : GroupMsg
    data class Update(val info: GroupInfo) : GroupMsg
    data class Floors(val floors: List<Floor>) : GroupMsg
    data class Reject(val reason: String) : GroupMsg
    data class Tune(val channelId: Int) : GroupMsg
    data class FloorRequest(val channelId: Int) : GroupMsg
    data class FloorRelease(val channelId: Int) : GroupMsg
    data class FloorGrant(val channelId: Int) : GroupMsg
    data class FloorDeny(val channelId: Int, val reason: String) : GroupMsg
    /** Creator-only. id=0 creates; name=null removes. */
    data class EditChannel(val channelId: Int, val name: String?) : GroupMsg
    object RotateInvite : GroupMsg
    object Leave : GroupMsg

    /** Voice frame. Binary-encoded (not JSON) to keep per-frame overhead tiny. */
    class Audio(val channelId: Int, val seq: Int, val codec: Int, val payload: ByteArray) : GroupMsg
}

class GroupCodecException(message: String) : Exception(message)

object GroupCodec {
    private const val K_CONTROL: Byte = 1
    private const val K_AUDIO: Byte = 2
    private const val MAX_AUDIO = 1_500

    fun encode(msg: GroupMsg): ByteArray {
        if (msg is GroupMsg.Audio) {
            return ByteBuffer.allocate(1 + 1 + 4 + 1 + msg.payload.size).apply {
                put(K_AUDIO); put(msg.channelId.toByte()); putInt(msg.seq); put(msg.codec.toByte()); put(msg.payload)
            }.array()
        }
        val o = JSONObject()
        when (msg) {
            is GroupMsg.Join -> o.put("t", "join").put("g", msg.groupPrefix).put("n", msg.nickname).put("c", msg.channelId)
                .apply { msg.proof?.let { put("p", it) } }
            is GroupMsg.Welcome -> o.put("t", "welcome").put("i", infoToJson(msg.info)).put("f", floorsToJson(msg.floors))
            is GroupMsg.Update -> o.put("t", "update").put("i", infoToJson(msg.info))
            is GroupMsg.Floors -> o.put("t", "floors").put("f", floorsToJson(msg.floors))
            is GroupMsg.Reject -> o.put("t", "reject").put("r", msg.reason)
            is GroupMsg.Tune -> o.put("t", "tune").put("c", msg.channelId)
            is GroupMsg.FloorRequest -> o.put("t", "freq").put("c", msg.channelId)
            is GroupMsg.FloorRelease -> o.put("t", "frel").put("c", msg.channelId)
            is GroupMsg.FloorGrant -> o.put("t", "grant").put("c", msg.channelId)
            is GroupMsg.FloorDeny -> o.put("t", "deny").put("c", msg.channelId).put("r", msg.reason)
            is GroupMsg.EditChannel -> o.put("t", "edit").put("c", msg.channelId).apply { msg.name?.let { put("n", it) } }
            GroupMsg.RotateInvite -> o.put("t", "rotate")
            GroupMsg.Leave -> o.put("t", "leave")
            is GroupMsg.Audio -> error("unreachable")
        }
        return byteArrayOf(K_CONTROL) + o.toString().toByteArray(Charsets.UTF_8)
    }

    fun decode(bytes: ByteArray): GroupMsg {
        if (bytes.isEmpty()) throw GroupCodecException("empty")
        try {
            if (bytes[0] == K_AUDIO) {
                if (bytes.size < 7 || bytes.size - 7 > MAX_AUDIO) throw GroupCodecException("bad audio size")
                val b = ByteBuffer.wrap(bytes)
                b.get()
                val ch = b.get().toInt() and 0xFF
                val seq = b.getInt()
                val codec = b.get().toInt() and 0xFF
                return GroupMsg.Audio(ch, seq, codec, bytes.copyOfRange(7, bytes.size))
            }
            if (bytes[0] != K_CONTROL) throw GroupCodecException("unknown kind")
            val o = JSONObject(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
            return when (val t = o.getString("t")) {
                "join" -> GroupMsg.Join(o.getString("g"), o.getString("n").take(24), o.getInt("c"), o.optString("p").ifEmpty { null })
                "welcome" -> GroupMsg.Welcome(infoFromJson(o.getJSONObject("i")), floorsFromJson(o.getJSONArray("f")))
                "update" -> GroupMsg.Update(infoFromJson(o.getJSONObject("i")))
                "floors" -> GroupMsg.Floors(floorsFromJson(o.getJSONArray("f")))
                "reject" -> GroupMsg.Reject(o.getString("r").take(120))
                "tune" -> GroupMsg.Tune(o.getInt("c"))
                "freq" -> GroupMsg.FloorRequest(o.getInt("c"))
                "frel" -> GroupMsg.FloorRelease(o.getInt("c"))
                "grant" -> GroupMsg.FloorGrant(o.getInt("c"))
                "deny" -> GroupMsg.FloorDeny(o.getInt("c"), o.getString("r"))
                "edit" -> GroupMsg.EditChannel(o.getInt("c"), o.optString("n").ifEmpty { null }?.take(20))
                "rotate" -> GroupMsg.RotateInvite
                "leave" -> GroupMsg.Leave
                else -> throw GroupCodecException("unknown type $t")
            }
        } catch (e: GroupCodecException) {
            throw e
        } catch (e: Exception) {
            throw GroupCodecException("malformed: ${e.message}")
        }
    }

    fun infoToJson(i: GroupInfo): JSONObject = JSONObject()
        .put("id", i.groupId).put("name", i.name).put("cr", i.creatorId)
        .put("vis", i.visibility.name).put("co", i.coordinatorId).put("ep", i.epoch)
        .put("tok", i.inviteToken).put("exp", i.inviteExpiresAt).put("pv", i.protocolVersion)
        .put("ch", JSONArray().apply { i.channels.forEach { put(JSONObject().put("id", it.id).put("n", it.name)) } })
        .put("m", JSONArray().apply {
            i.members.forEach { put(JSONObject().put("d", it.deviceId).put("n", it.nickname).put("c", it.channelId).put("on", it.online)) }
        })

    fun infoFromJson(o: JSONObject): GroupInfo {
        val ch = o.getJSONArray("ch")
        val m = o.getJSONArray("m")
        return GroupInfo(
            groupId = o.getString("id").also { if (!it.isHex(32)) throw GroupCodecException("bad group id") },
            name = o.getString("name").take(24),
            creatorId = o.getString("cr"),
            visibility = Visibility.valueOf(o.getString("vis")),
            coordinatorId = o.getString("co"),
            epoch = o.getInt("ep"),
            channels = List(minOf(ch.length(), GroupInfo.MAX_CHANNELS)) { ch.getJSONObject(it).let { c -> Channel(c.getInt("id"), c.getString("n").take(20)) } },
            members = List(minOf(m.length(), 64)) {
                m.getJSONObject(it).let { x -> Member(x.getString("d"), x.getString("n").take(24), x.getInt("c"), x.getBoolean("on")) }
            },
            inviteToken = o.getString("tok"),
            inviteExpiresAt = o.getLong("exp"),
            protocolVersion = o.optInt("pv", 1),
        )
    }

    private fun floorsToJson(f: List<Floor>) = JSONArray().apply {
        f.forEach { put(JSONObject().put("c", it.channelId).put("s", it.speakerId).put("n", it.speakerName)) }
    }

    private fun floorsFromJson(a: JSONArray) = List(a.length()) {
        a.getJSONObject(it).let { f -> Floor(f.getInt("c"), f.getString("s"), f.getString("n").take(24)) }
    }
}
