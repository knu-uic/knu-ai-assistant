package kr.ac.kongju.knupick

import android.content.Context
import kr.ac.kongju.knupick.data.InterestSettingsStore
import kr.ac.kongju.knupick.data.LocalInterestSettings
import kotlinx.serialization.json.Json
import java.security.MessageDigest

internal class AndroidInterestSettings(context: Context) : InterestSettingsStore {
    private val preferences = context.getSharedPreferences("interest_settings", Context.MODE_PRIVATE)
    private fun key(scope: String) = MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()).toHexString()

    override fun read(scope: String): LocalInterestSettings = preferences.getString(key(scope), null)
        ?.let { Json.decodeFromString<LocalInterestSettings>(it) } ?: LocalInterestSettings()

    override fun write(scope: String, settings: LocalInterestSettings) {
        preferences.edit().putString(key(scope), Json.encodeToString(settings)).apply()
    }
}
