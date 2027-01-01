package com.vibinstudios.rideplayer

import android.content.SharedPreferences
import androidx.media3.common.*
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.*
import androidx.media3.session.MediaSession.ControllerInfo
import com.google.common.util.concurrent.Futures

class Library : MediaLibraryService(), MediaLibrarySession.Callback,
    SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var session: MediaLibrarySession

    override fun onCreate() {
        super.onCreate()
        val audio = player()
        audio.trackSelectionParameters = audio.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        session = MediaLibrarySession.Builder(this, audio, this).build()
        getSharedPreferences("ride", 0).registerOnSharedPreferenceChangeListener(this)
    }

    // Accept every controller so Android Auto (which is not always a "trusted" system app,
    // e.g. when installed from Play on older phones) can always browse and control playback.
    override fun onGetSession(controllerInfo: ControllerInfo): MediaLibrarySession = session

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        session.notifyChildrenChanged("root", queue().size, null)
    }

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: ControllerInfo, params: LibraryParams?) =
        Futures.immediateFuture(LibraryResult.ofItem(MediaItem.Builder().setMediaId("root")
            .setMediaMetadata(MediaMetadata.Builder().setTitle("RidePlayer").setIsBrowsable(true)
                .setIsPlayable(false).build()).build(), params))

    override fun onGetChildren(session: MediaLibrarySession, browser: ControllerInfo, parentId: String,
        page: Int, pageSize: Int, params: LibraryParams?) = Futures.immediateFuture(
        LibraryResult.ofItemList(if (parentId == "root") (if (page == 0) listOf(videoHint) else emptyList<MediaItem>()) +
            queue().asSequence()
            .drop((page.toLong() * pageSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .take(pageSize).map { it.item(true) }.toList() else emptyList(), params))

    // Android Auto only draws audio templates for media apps. The picture lives in the separate
    // "RidePlayer Video" car app (parked only), so tell the driver where to find it.
    private val videoHint = MediaItem.Builder().setMediaId("hint-video").setMediaMetadata(
        MediaMetadata.Builder().setTitle("🎬 Want the picture? Open \"RidePlayer Video\"")
            .setSubtitle("In the Android Auto app launcher · video plays while parked")
            .setIsBrowsable(true).setIsPlayable(false).build()).build()

    override fun onSetMediaItems(session: MediaSession, controller: ControllerInfo,
        mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long):
        com.google.common.util.concurrent.ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val clips = queue()
        val selected = mediaItems.getOrNull(startIndex.coerceAtLeast(0))
        val index = clips.indexOfFirst { it.id == selected?.mediaId }
        if (index < 0) return Futures.immediateFailedFuture(IllegalArgumentException("Unknown clip"))
        return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(
            clips.map { it.item(true) }, index, startPositionMs))
    }

    override fun onDestroy() {
        getSharedPreferences("ride", 0).unregisterOnSharedPreferenceChangeListener(this)
        session.player.release()
        session.release()
        super.onDestroy()
    }
}
