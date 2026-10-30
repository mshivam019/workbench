package dev.pocket.workbench

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * Screens read app state straight from SharedPreferences. Reading the returned counter makes the
 * caller recompose when a key accepted by [matches] changes; key `remember` blocks on it too.
 */
@Composable internal fun rememberPrefsRevision(a: MainActivity, matches: (String?) -> Boolean = { true }): Int {
    var revision by remember { mutableIntStateOf(0) }
    val filter by rememberUpdatedState(matches)
    DisposableEffect(a) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (filter(key)) revision++ }
        a.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { a.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return revision
}

/** Stored results may be empty or from an older version; treat anything unparsable as empty. */
internal fun jsonObject(raw: String?): JSONObject = try { JSONObject(raw ?: "") } catch (_: Exception) { JSONObject() }
internal fun JSONArray?.objectList(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
