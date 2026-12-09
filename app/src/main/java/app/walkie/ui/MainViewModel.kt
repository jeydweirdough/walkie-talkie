package app.walkie.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.walkie.WalkieApp
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = (app as WalkieApp).graph

    val profile = graph.profile.state
    val link = graph.link.state
    val localDeviceId: String = graph.link.localDeviceId

    fun saveNickname(input: String) = viewModelScope.launch { graph.profile.setNickname(input) }

    fun startHosting() = graph.link.startHosting()
    fun stopHosting() = graph.link.stopHosting()
    fun startFinding() = graph.link.startFinding()
    fun stopFinding() = graph.link.stopFinding()
    fun connect(endpointId: String) = graph.link.connect(endpointId)
    fun confirm(endpointId: String) = graph.link.confirm(endpointId)
    fun reject(endpointId: String) = graph.link.reject(endpointId)
    fun disconnect(endpointId: String) = graph.link.disconnect(endpointId)
    fun pingNow() = graph.link.pingNow()
    fun stopAll() = graph.link.stopAll()
    fun clearError() = graph.link.clearError()
}
