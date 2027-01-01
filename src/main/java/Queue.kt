package com.vibinstudios.rideplayer

import android.content.Context
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONArray
import org.json.JSONObject

data class Clip(val uri: Uri, val title: String) {
    val id get() = java.util.UUID.nameUUIDFromBytes(uri.toString().toByteArray()).toString()
    fun item(audio: Boolean = false) = MediaItem.Builder().setMediaId(id).setUri(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setIsBrowsable(false)
            .setIsPlayable(true).setMediaType(if (audio) MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_VIDEO).build()).build()
}

fun Context.queue(): List<Clip> {
    val data = JSONArray(getSharedPreferences("ride", 0).getString("queue", "[]")!!)
    return List(data.length()) {
        val entry = data.getJSONObject(it)
        Clip(Uri.parse(entry.getString("uri")), entry.getString("title"))
    }
}

fun Context.save(clips: List<Clip>) {
    val data = JSONArray()
    clips.forEach { data.put(JSONObject().put("uri", it.uri.toString()).put("title", it.title)) }
    getSharedPreferences("ride", 0).edit().putString("queue", data.toString()).apply()
}

fun Context.player() = ExoPlayer.Builder(this).setAudioAttributes(AudioAttributes.DEFAULT, true)
    .setHandleAudioBecomingNoisy(true).build()
