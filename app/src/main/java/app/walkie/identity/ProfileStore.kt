package app.walkie.identity

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private val Context.profileDataStore by preferencesDataStore(name = "profile")

data class ProfileState(
    val loaded: Boolean = false,
    val nickname: String? = null,
    val cues: Boolean = true,
    val vibrate: Boolean = true,
)

/** Persists the local nickname between sessions. */
class ProfileStore(private val context: Context, scope: CoroutineScope) {

    val state: StateFlow<ProfileState> = context.profileDataStore.data
        .map { ProfileState(true, it[KEY_NICKNAME], it[KEY_CUES] ?: true, it[KEY_VIBRATE] ?: true) }
        .stateIn(scope, SharingStarted.Eagerly, ProfileState())

    /** Returns false if the nickname is invalid. */
    suspend fun setNickname(input: String): Boolean {
        val normalized = Nickname.normalize(input) ?: return false
        context.profileDataStore.edit { it[KEY_NICKNAME] = normalized }
        return true
    }

    suspend fun setCues(on: Boolean) { context.profileDataStore.edit { it[KEY_CUES] = on } }
    suspend fun setVibrate(on: Boolean) { context.profileDataStore.edit { it[KEY_VIBRATE] = on } }

    private companion object {
        val KEY_NICKNAME = stringPreferencesKey("nickname")
        val KEY_CUES = booleanPreferencesKey("cues")
        val KEY_VIBRATE = booleanPreferencesKey("vibrate")
    }
}
