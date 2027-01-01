package com.vibinstudios.rideplayer

import android.content.Context
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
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

/**
 * Codec support: hardware MediaCodec first (H.264, HEVC/x265, VP9, AV1 where the phone has it), falling back to
 * the next decoder if one fails to init, and to the bundled FFmpeg decoders for audio formats the phone lacks
 * (AC-3/E-AC-3/DTS/TrueHD are common in MKV files). MKV/WebM, MP4, TS, AVI and more are parsed by Media3 itself.
 */
fun Context.player(): ExoPlayer {
    val renderers = DefaultRenderersFactory(this)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        .setEnableDecoderFallback(true)
    val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
    return ExoPlayer.Builder(this, renderers, DefaultMediaSourceFactory(this, extractors))
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setHandleAudioBecomingNoisy(true).build()
}
