package app.walkie.group

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val Context.groupDataStore by preferencesDataStore(name = "groups")

/** Remembers joined groups (roster, channels, last channel, favorites) for offline rejoin. */
class DataStoreGroupStore(private val context: Context, private val scope: CoroutineScope) : GroupStore {
    private val _saved = MutableStateFlow<List<SavedGroup>>(emptyList())
    override val saved: StateFlow<List<SavedGroup>> = _saved

    init {
        scope.launch {
            val raw = context.groupDataStore.data.first()[KEY]
            if (raw != null) _saved.value = runCatching { decode(raw) }.getOrDefault(emptyList())
        }
    }

    override fun put(group: SavedGroup) {
        val list = listOf(group) + _saved.value.filter { it.info.groupId != group.info.groupId }
        write(list.take(MAX_SAVED))
    }

    override fun remove(groupId: String) = write(_saved.value.filter { it.info.groupId != groupId })

    private fun write(list: List<SavedGroup>) {
        if (list == _saved.value) return
        _saved.value = list
        val raw = encode(list)
        scope.launch { context.groupDataStore.edit { it[KEY] = raw } }
    }

    private fun encode(list: List<SavedGroup>) = JSONArray().apply {
        list.forEach {
            put(JSONObject().put("i", GroupCodec.infoToJson(it.info)).put("c", it.channelId)
                .put("f", JSONArray(it.favorites.toList())))
        }
    }.toString()

    private fun decode(raw: String): List<SavedGroup> {
        val a = JSONArray(raw)
        return List(a.length()) { i ->
            val o = a.getJSONObject(i)
            val f = o.getJSONArray("f")
            SavedGroup(GroupCodec.infoFromJson(o.getJSONObject("i")), o.getInt("c"), List(f.length()) { f.getInt(it) }.toSet())
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("saved")
        const val MAX_SAVED = 8
    }
}
