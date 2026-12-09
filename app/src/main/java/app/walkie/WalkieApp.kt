package app.walkie

import android.app.Application
import android.os.SystemClock
import app.walkie.audio.AudioEngine
import app.walkie.audio.CueFeedback
import app.walkie.group.DataStoreGroupStore
import app.walkie.group.GroupPhase
import app.walkie.group.GroupSession
import app.walkie.identity.KeystoreIdentity
import app.walkie.identity.ProfileStore
import app.walkie.link.LinkManager
import app.walkie.service.WalkieService
import app.walkie.transport.NearbyTransport
import app.walkie.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/** Manual composition root — no DI framework needed at this size. */
class WalkieApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

class AppGraph(app: Application) {
    /** UI-side scope (DataStore, updater). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Single network thread: link + group state machines are confined here, off the UI thread. */
    val netScope = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { r -> Thread(r, "walkie-net") }.asCoroutineDispatcher()
    )

    val identity = KeystoreIdentity()
    val profile = ProfileStore(app, scope)
    val voice = AudioEngine(app)
    val store = DataStoreGroupStore(app, scope)
    val link = LinkManager(
        transport = NearbyTransport(app),
        identity = identity,
        localNickname = { profile.state.value.nickname ?: "?" },
        scope = netScope,
        clock = SystemClock::elapsedRealtime,
    )
    val group = GroupSession(
        link = link,
        nickname = { profile.state.value.nickname ?: "?" },
        voice = voice,
        feedback = CueFeedback(app, { profile.state.value.cues }, { profile.state.value.vibrate }),
        store = store,
        scope = netScope,
        clock = SystemClock::elapsedRealtime,
    )
    val updates = UpdateManager(
        context = app,
        scope = scope,
        repo = BuildConfig.UPDATE_REPO,
        currentVersion = BuildConfig.VERSION_NAME,
    )

    /** Run [block] on the network thread. */
    fun net(block: AppGraph.() -> Unit) {
        netScope.launch { block() }
    }

    init {
        // Foreground service runs exactly while a group session is active.
        scope.launch {
            group.state.map { it.phase != GroupPhase.IDLE }.distinctUntilChanged().collect { active ->
                if (active) WalkieService.start(app) else WalkieService.stop(app)
            }
        }
    }
}
