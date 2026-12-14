/*****************************************************************************
 * ExternalResumeStore.kt
 *
 * Copyright © 2026 VLC authors and VideoLAN
 *
 * This program is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 *****************************************************************************/

package org.videolan.vlc.media.persistence

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import org.videolan.resources.AppContextProvider
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers playback positions for media opened from other apps
 * (Telegram, WhatsApp, file managers, ...).
 *
 * Such media usually reaches the player through a temporary `fd://` uri:
 * it is not in the medialibrary, so the regular history-based resume
 * never saves or restores its position and every open starts from 0.
 *
 * Positions are kept in a dedicated SharedPreferences file, keyed by a
 * stable identity of the file. The identity is the display name plus the
 * exact size when they can be obtained, which stays the same across
 * opens and even across source apps, and falls back to the uri itself.
 */
object ExternalResumeStore {

    private const val TAG = "VLC/ExternalResume"
    private const val PREFS_NAME = "external_resume_positions"
    private const val MAX_ENTRIES = 300

    /** Positions closer than this to the start are not worth resuming. */
    private const val MIN_RESUME_TIME_MS = 5_000L

    /** Positions closer than this to the end count as finished. */
    private const val END_MARGIN_MS = 5_000L

    /**
     * Maps the uri a media is actually played with (often an `fd://` uri
     * whose number is meaningless outside this session) to the stable
     * identity captured when the media was opened.
     */
    private val identities = ConcurrentHashMap<String, String>()

    /**
     * Builds the stable identity for [uri], or null when the uri carries
     * no usable identity (e.g. `fd://`).
     *
     * For `content://` uris this queries the provider for the display
     * name and size; callers should prefer a background thread, although
     * the query is a local IPC call and other code already does similar
     * lookups on the main thread when opening external media.
     */
    fun identityFor(context: Context, uri: Uri): String? = when (uri.scheme) {
        "content" -> {
            var name: String? = null
            var size = -1L
            try {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "identityFor: could not query $uri: ${e.message}")
            }
            if (!name.isNullOrEmpty() && size > 0) "file|$name|$size" else "uri|$uri"
        }
        "file" -> {
            val path = uri.path
            val name = uri.lastPathSegment
            val size = path?.let { runCatching { File(it).length() }.getOrDefault(-1L) } ?: -1L
            if (!name.isNullOrEmpty() && size > 0) "file|$name|$size" else "uri|$uri"
        }
        "fd", null -> null
        else -> "uri|$uri"
    }

    /** Remembers which [identity] the media played as [playbackUri] has. */
    fun register(playbackUri: String?, identity: String?) {
        if (playbackUri.isNullOrEmpty() || identity.isNullOrEmpty()) return
        identities[playbackUri] = identity
    }

    fun identityForPlaybackUri(playbackUri: String?): String? =
        playbackUri?.let { identities[it] }

    /**
     * Saves [timeMs] as the resume position for [identity].
     * The entry is cleared instead when playback [end]ed, when the
     * position is within [END_MARGIN_MS] of the end, or when it is
     * within [MIN_RESUME_TIME_MS] of the start (restarted from scratch).
     */
    fun savePosition(identity: String, timeMs: Long, lengthMs: Long, end: Boolean = false) {
        val prefs = prefs()
        val key = keyFor(identity)
        if (end || timeMs < MIN_RESUME_TIME_MS ||
            (lengthMs > 0 && timeMs >= lengthMs - END_MARGIN_MS)
        ) {
            if (prefs.contains(key)) prefs.edit().remove(key).apply()
            return
        }
        prefs.edit().putString(key, "$timeMs|$lengthMs|${System.currentTimeMillis()}").apply()
        prune(prefs)
    }

    /** Returns the saved resume position in ms for [identity], or 0. */
    fun getPosition(identity: String): Long {
        val value = prefs().getString(keyFor(identity), null) ?: return 0L
        val parts = value.split("|")
        if (parts.size < 2) return 0L
        val time = parts[0].toLongOrNull() ?: return 0L
        val length = parts[1].toLongOrNull() ?: 0L
        if (time < MIN_RESUME_TIME_MS) return 0L
        if (length > 0 && time >= length - END_MARGIN_MS) return 0L
        return time
    }

    fun clear(identity: String) {
        prefs().edit().remove(keyFor(identity)).apply()
    }

    private fun prefs() =
        AppContextProvider.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun keyFor(identity: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Keeps only the [MAX_ENTRIES] most recently saved positions. */
    private fun prune(prefs: android.content.SharedPreferences) {
        val all = prefs.all
        if (all.size <= MAX_ENTRIES) return
        val sorted = all.entries.sortedBy { entry ->
            (entry.value as? String)?.split("|")?.getOrNull(2)?.toLongOrNull() ?: 0L
        }
        val editor = prefs.edit()
        sorted.take(all.size - MAX_ENTRIES).forEach { editor.remove(it.key) }
        editor.apply()
    }
}
