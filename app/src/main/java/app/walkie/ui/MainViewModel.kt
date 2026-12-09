package app.walkie.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.walkie.WalkieApp
import app.walkie.group.InviteCode
import app.walkie.group.RadarEntry
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as WalkieApp).graph

    val profile = graph.profile.state
    val link = graph.link.state
    val group = graph.group.state
    val saved = graph.store.saved
    val update = graph.updates.state
    val updatesEnabled = graph.updates.enabled

    init {
        // Quiet, best-effort check: does nothing when offline (the normal case for this app).
        graph.updates.check(automatic = true)
    }

    fun checkForUpdates() = graph.updates.check(automatic = false)
    fun downloadUpdate() = graph.updates.download()
    fun installUpdate() = graph.updates.install()

    fun saveNickname(input: String) = viewModelScope.launch { graph.profile.setNickname(input) }
    fun setCues(on: Boolean) = viewModelScope.launch { graph.profile.setCues(on) }
    fun setVibrate(on: Boolean) = viewModelScope.launch { graph.profile.setVibrate(on) }

    fun voiceStats() = graph.voice.stats()

    fun startRadar() = graph.net { group.startRadar() }
    fun stopRadar() = graph.net { group.stopRadar() }
    fun createGroup(name: String, inviteOnly: Boolean) = graph.net { group.createGroup(name, inviteOnly) }
    fun join(entry: RadarEntry) = graph.net { group.join(entry) }
    fun joinWithInvite(code: InviteCode) = graph.net { group.joinWithInvite(code) }
    fun rejoin(groupId: String) = graph.net { group.rejoin(groupId) }
    fun hostSaved(groupId: String) = graph.net { group.hostSaved(groupId) }
    fun forget(groupId: String) = graph.net { group.forget(groupId) }
    fun leave() = graph.net { group.leave() }

    fun pttDown() = graph.net { group.pttDown() }
    fun pttUp() = graph.net { group.pttUp() }
    fun tune(channelId: Int) = graph.net { group.tune(channelId) }
    fun nextChannel() = graph.net { group.nextChannel() }
    fun previousChannel() = graph.net { group.previousChannel() }
    fun jumpBack() = graph.net { group.jumpBack() }
    fun toggleFavorite(channelId: Int) = graph.net { group.toggleFavorite(channelId) }
    fun addChannel(name: String) = graph.net { group.addChannel(name) }
    fun renameChannel(id: Int, name: String) = graph.net { group.renameChannel(id, name) }
    fun removeChannel(id: Int) = graph.net { group.removeChannel(id) }
    fun rotateInvite() = graph.net { group.rotateInvite() }
    fun clearMessage() = graph.net { group.clearMessage(); link.clearError() }
}
