package com.vibinstudios.rideplayer

import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.view.HapticFeedbackConstants
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

internal class Feedback {
    // One reusable, windowed 60 ms pulse. Change playback rate for pitch.
    private val pulse = ShortArray(1440) { i ->
        val wave = sin(2 * PI * 520 * i / 24000)
        (wave * sin(PI * i / 1440) * 32767).toInt().toShort()
    }
    private var track: AudioTrack? = null

    fun tone(hz: Int, gain: Float = .055f) {
        try {
            val audio = track ?: AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pulse.size * 2).build().also {
                    track = it
                    it.write(pulse, 0, pulse.size)
                }
            audio.stop()
            audio.reloadStaticData()
            audio.playbackRate = 24000 * hz / 520
            audio.setVolume(gain)
            audio.play()
        } catch (e: IllegalStateException) {
            release()
            android.util.Log.w("RidePlayer", "Feedback unavailable", e)
        }
    }

    fun bind(view: View, action: () -> Unit) = with(view) {
        isSoundEffectsEnabled = false
        stateListAnimator = StateListAnimator().apply {
            fun motion(scale: Float, y: Float) = ObjectAnimator.ofPropertyValuesHolder(view,
                android.animation.PropertyValuesHolder.ofFloat("scaleX", scale),
                android.animation.PropertyValuesHolder.ofFloat("scaleY", scale),
                android.animation.PropertyValuesHolder.ofFloat("translationY", y)
            ).setDuration(85)
            addState(intArrayOf(android.R.attr.state_pressed), motion(.91f, 3 * resources.displayMetrics.density))
            addState(intArrayOf(), motion(1f, 0f))
        }
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val name = contentDescription?.toString() ?: (this as? android.widget.TextView)?.text.toString()
            when (name) {
                "Volume up", "Volume down" -> Unit // setVolume supplies level feedback
                else -> tone(when (name) {
                    "Previous" -> 350
                    "Back 10 seconds" -> 415
                    "Play" -> 520
                    "Pause" -> 465
                    "Forward 10 seconds" -> 620
                    "Next" -> 700
                    "Full screen" -> 780
                    "Scan Movies" -> 555
                    "Add files" -> 835
                    "Remove" -> 315
                    "Hide playlist", "Show playlist" -> 660
                    else -> 585
                })
            }
            action()
        }
    }

    fun release() {
        track?.release()
        track = null
    }
}
