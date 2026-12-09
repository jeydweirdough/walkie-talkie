package app.walkie.identity

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.profileDataStore by preferencesDataStore(name = "profile")

data class ProfileState(val loaded: Boolean = false, val nickname: String? = null)

/** Persists the local nickname between sessions. */
class ProfileStore(private val context: Context, scope: CoroutineScope) {

    val state: StateFlow<ProfileState> = context.profileDataStore.data
        .map { ProfileState(loaded = true, nickname = it[KEY_NICKNAME]) }
        .stateIn(scope, SharingStarted.Eagerly, ProfileState())

    /** Returns false if the nickname is invalid. */
    suspend fun setNickname(input: String): Boolean {
        val normalized = Nickname.normalize(input) ?: return false
        context.profileDataStore.edit { it[KEY_NICKNAME] = normalized }
        return true
    }

    private companion object {
        val KEY_NICKNAME = stringPreferencesKey("nickname")
    }
}
