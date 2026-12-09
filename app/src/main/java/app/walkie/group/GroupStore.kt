package app.walkie.group

import kotlinx.coroutines.flow.StateFlow

/** A group this device has joined before: enough to rejoin without a new invite. */
data class SavedGroup(val info: GroupInfo, val channelId: Int, val favorites: Set<Int> = emptySet())

interface GroupStore {
    val saved: StateFlow<List<SavedGroup>>
    fun put(group: SavedGroup)
    fun remove(groupId: String)
}
