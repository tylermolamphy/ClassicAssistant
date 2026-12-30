package net.molamphy.tyler.classicassistant.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.time.LocalTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import net.molamphy.tyler.classicassistant.assist.InboxReminders
import net.molamphy.tyler.classicassistant.assist.VoiceConfig
import net.molamphy.tyler.classicassistant.assist.WordCorrection

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

class PreferencesRepository(private val context: Context) {

    companion object {
        const val DEFAULT_SPEECH_MODEL = "openai/whisper-large-v3-turbo"
        const val DEFAULT_TEXT_MODEL = "google/gemini-3.1-flash-lite"

        private val SELECTED_CALENDAR_ID = longPreferencesKey("selected_calendar_id")
        private val OPENROUTER_KEY = stringPreferencesKey("openrouter_key")
        private val SPEECH_MODEL = stringPreferencesKey("speech_model")
        private val TEXT_MODEL = stringPreferencesKey("text_model")
        private val TICKTICK_TOKEN = stringPreferencesKey("ticktick_token")
        private val TICKTICK_PROJECT_ID = stringPreferencesKey("ticktick_project_id")
        private val TICKTICK_PROJECT_NAME = stringPreferencesKey("ticktick_project_name")
        private val WATCH_APP_VERSION = stringPreferencesKey("watch_app_version")
        private val WORD_CORRECTIONS = stringPreferencesKey("word_corrections")

        private val INBOX_REMINDERS = booleanPreferencesKey("inbox_reminders")
        /** Such as "09:00,17:30". */
        private val INBOX_REMINDER_TIMES = stringPreferencesKey("inbox_reminder_times")

        private val CORRECTIONS_FORMAT = ListSerializer(WordCorrection.serializer())
        private val JSON = Json { ignoreUnknownKeys = true }
    }

    val selectedCalendarId: Flow<Long?> = context.dataStore.data.map { prefs ->
        prefs[SELECTED_CALENDAR_ID]
    }

    /** Voice assistant settings. Keys are stored encrypted; see [SecretCipher]. */
    val voiceConfig: Flow<VoiceConfig> = context.dataStore.data.map { prefs ->
        VoiceConfig(
            openRouterKey = prefs[OPENROUTER_KEY]?.let(SecretCipher::decrypt),
            speechModel = prefs[SPEECH_MODEL] ?: DEFAULT_SPEECH_MODEL,
            textModel = prefs[TEXT_MODEL] ?: DEFAULT_TEXT_MODEL,
            tickTickToken = prefs[TICKTICK_TOKEN]?.let(SecretCipher::decrypt),
            tickTickProjectId = prefs[TICKTICK_PROJECT_ID],
            tickTickProjectName = prefs[TICKTICK_PROJECT_NAME] ?: "Inbox",
            corrections = prefs.corrections()
        )
    }

    val wordCorrections: Flow<List<WordCorrection>> = context.dataStore.data.map { it.corrections() }

    /** [latest] is read at the moment of saving, so that quick changes can't be saved in the wrong order. */
    suspend fun setWordCorrections(latest: () -> List<WordCorrection>) {
        context.dataStore.edit { prefs ->
            val corrections = latest().filter { it.word.isNotBlank() || it.replacement.isNotBlank() }
            prefs.setOrRemove(
                WORD_CORRECTIONS,
                if (corrections.isEmpty()) null else JSON.encodeToString(CORRECTIONS_FORMAT, corrections)
            )
        }
    }

    private fun Preferences.corrections(): List<WordCorrection> = try {
        this[WORD_CORRECTIONS]?.let { JSON.decodeFromString(CORRECTIONS_FORMAT, it) }.orEmpty()
    } catch (e: SerializationException) {
        // Better to leave words uncorrected than to stop the assistant from working
        Log.e("PreferencesRepository", "Word corrections can't be read", e)
        emptyList()
    }

    val inboxReminders: Flow<InboxReminders> = context.dataStore.data.map { it.inboxReminders() }

    /** Whether one is saved, without decrypting it. */
    val hasTickTickToken: Flow<Boolean> = context.dataStore.data.map { TICKTICK_TOKEN in it }

    suspend fun updateInboxReminders(change: (InboxReminders) -> InboxReminders) {
        context.dataStore.edit { prefs ->
            val changed = change(prefs.inboxReminders())
            prefs[INBOX_REMINDERS] = changed.enabled
            prefs.setOrRemove(INBOX_REMINDER_TIMES, changed.times.joinToString(",").ifEmpty { null })
        }
    }

    private fun Preferences.inboxReminders() = InboxReminders(
        enabled = this[INBOX_REMINDERS] ?: false,
        times = this[INBOX_REMINDER_TIMES]?.split(',')?.map(LocalTime::parse).orEmpty()
    )

    /** Null removes the key. */
    suspend fun setOpenRouterKey(key: String?) = setSecret(OPENROUTER_KEY, key)

    /** Null removes the token. Either way the chosen list is reset, as it may be another account's. */
    suspend fun setTickTickToken(token: String?) {
        setSecret(TICKTICK_TOKEN, token)
        setTickTickProject(null, null)
    }

    /** Null means the inbox. */
    suspend fun setTickTickProject(id: String?, name: String?) {
        context.dataStore.edit { prefs ->
            prefs.setOrRemove(TICKTICK_PROJECT_ID, id)
            prefs.setOrRemove(TICKTICK_PROJECT_NAME, name)
        }
    }

    /** Blank restores the default model. */
    suspend fun setModels(speech: String, text: String) {
        context.dataStore.edit { prefs ->
            prefs.setOrRemove(SPEECH_MODEL, speech.trim().ifEmpty { null })
            prefs.setOrRemove(TEXT_MODEL, text.trim().ifEmpty { null })
        }
    }

    private suspend fun setSecret(key: Preferences.Key<String>, value: String?) {
        val encrypted = value?.let(SecretCipher::encrypt)
        context.dataStore.edit { it.setOrRemove(key, encrypted) }
    }

    private fun MutablePreferences.setOrRemove(key: Preferences.Key<String>, value: String?) {
        if (value == null) remove(key) else set(key, value)
    }

    /** The version of the watch app that was last handed to the Pebble app, or null. */
    val watchAppVersion: Flow<String?> = context.dataStore.data.map { it[WATCH_APP_VERSION] }

    suspend fun setWatchAppVersion(version: String) {
        context.dataStore.edit { it[WATCH_APP_VERSION] = version }
    }

    suspend fun setSelectedCalendarId(id: Long) {
        context.dataStore.edit { prefs ->
            prefs[SELECTED_CALENDAR_ID] = id
        }
    }
}
