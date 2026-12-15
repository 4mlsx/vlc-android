package org.videolan.vlc.media.persistence

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.annotation.WorkerThread
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.resources.AppContextProvider
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers where media shared by another app (a `content://` URI, or the `fd://` made from it)
 * stopped playing. The medialibrary keeps that for everything else, but it cannot hold these.
 *
 * Such a media is identified by the display name and size its provider reports: its URI changes
 * with every share and an fd number is recycled, so neither can be the key.
 */
object ExternalResumeStore {
    private const val TAG = "VLC/ExternalResume"
    private const val PREFS_NAME = "external_resume_positions"
    private const val MIN_POSITION = 5_000L
    private const val MAX_ENTRIES = 300

    // First used off the main thread (see identityOf callers), which starts loading the file there
    private val prefs: SharedPreferences = AppContextProvider.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** `fd://N` -> the `content://` URI it was opened from. A new fd with the same number replaces it. */
    private val fdSources = ConcurrentHashMap<String, Uri>()

    private class Playing(media: MediaWrapper, val identity: String) {
        private val ref = WeakReference(media)
        fun isFor(other: MediaWrapper) = ref.get() === other
    }

    /** The media that is playing and the identity it was given when it started */
    @Volatile
    private var playing: Playing? = null

    private class Entry(val time: Long, val length: Long, val updatedAt: Long)

    /** @return `null` when the provider gave no usable name or size: the file cannot be told apart from another */
    fun identityOf(name: String?, size: Long): String? =
        if (name.isNullOrBlank() || size <= 0L) null else "file|$name|$size"

    /** Same as [identityOf], with a query of [uri]. Provider call: not for the main thread. */
    @WorkerThread
    fun identityFor(uri: Uri): String? = try {
        AppContextProvider.appContext.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
        )?.use {
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex < 0 || sizeIndex < 0 || !it.moveToFirst() || it.isNull(nameIndex) || it.isNull(sizeIndex)) null
            else identityOf(it.getString(nameIndex), it.getLong(sizeIndex))
        }
    } catch (e: Exception) {
        Log.w(TAG, "identityFor: ${e.message}")
        null
    }

    /** Remembers the provider URI an `fd://` was opened from, where the fd is made (the grant is valid there) */
    fun registerFd(fdUri: Uri, source: Uri) {
        fdSources[fdUri.toString()] = source
    }

    /** Identity of the file behind an `fd://` made by [registerFd]. Provider call: not for the main thread. */
    @WorkerThread
    fun identityForFd(fdUri: Uri): String? = fdSources[fdUri.toString()]?.let { identityFor(it) }

    /**
     * Called once [media] has started playing with [identity] (`null` if it has none), so that
     * [identityOfPlaying] only ever answers for the item that really started: the queue already holds
     * the next item while its identity is still being read.
     */
    fun activate(media: MediaWrapper, identity: String?) {
        playing = identity?.let { Playing(media, it) }
    }

    fun identityOfPlaying(media: MediaWrapper): String? = playing?.takeIf { it.isFor(media) }?.identity

    /** @return the position to resume [identity] at, `0` if there is none worth resuming */
    fun getPosition(identity: String): Long {
        val entry = parse(prefs.getString(keyOf(identity), null)) ?: return 0L
        return if (entry.time < MIN_POSITION || isNearEnd(entry.time, entry.length)) 0L else entry.time
    }

    /**
     * Stores [time]. A time in the first seconds is ignored, it may be the player still seeking to the
     * resume point. Close to the end the file counts as watched and is forgotten.
     * @param length `0` if unknown
     */
    fun savePosition(identity: String, time: Long, length: Long) {
        if (time < MIN_POSITION) return
        if (isNearEnd(time, length)) return forget(identity)
        val key = keyOf(identity)
        val isNew = !prefs.contains(key)
        prefs.edit().putString(key, "$time|$length|${System.currentTimeMillis()}").apply()
        if (isNew) prune()
    }

    fun forget(identity: String) {
        val key = keyOf(identity)
        if (prefs.contains(key)) prefs.edit().remove(key).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun isNearEnd(time: Long, length: Long) = length > 0L && time >= length - MIN_POSITION

    private fun parse(value: String?): Entry? {
        val parts = value?.split('|') ?: return null
        if (parts.size < 3) return null
        return Entry(parts[0].toLongOrNull() ?: return null, parts[1].toLongOrNull() ?: 0L, parts[2].toLongOrNull() ?: 0L)
    }

    private fun prune() {
        val all = prefs.all
        if (all.size <= MAX_ENTRIES) return
        val oldest = all.entries.sortedBy { parse(it.value as? String)?.updatedAt ?: 0L }.take(all.size - MAX_ENTRIES)
        prefs.edit().apply { oldest.forEach { remove(it.key) } }.apply()
    }

    private fun keyOf(identity: String) = MessageDigest.getInstance("SHA-256")
        .digest(identity.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
