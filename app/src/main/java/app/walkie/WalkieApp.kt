package app.walkie

import android.app.Application
import android.os.SystemClock
import app.walkie.identity.KeystoreIdentity
import app.walkie.identity.ProfileStore
import app.walkie.link.LinkManager
import app.walkie.transport.NearbyTransport
import app.walkie.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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
    /** Single-threaded app scope; LinkManager relies on this confinement. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val identity = KeystoreIdentity()
    val profile = ProfileStore(app, scope)
    val link = LinkManager(
        transport = NearbyTransport(app),
        identity = identity,
        localNickname = { profile.state.value.nickname ?: "?" },
        scope = scope,
        clock = SystemClock::elapsedRealtime,
    )
    val updates = UpdateManager(
        context = app,
        scope = scope,
        repo = BuildConfig.UPDATE_REPO,
        currentVersion = BuildConfig.VERSION_NAME,
    )
}
