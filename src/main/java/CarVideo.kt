package com.vibinstudios.rideplayer

import android.Manifest
import android.app.Presentation
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.TextView
import androidx.car.app.*
import androidx.car.app.versioning.CarAppApiLevels
import androidx.car.app.hardware.CarHardwareManager
import androidx.car.app.hardware.common.CarValue
import androidx.car.app.hardware.common.OnCarDataAvailableListener
import androidx.car.app.hardware.info.Speed
import androidx.car.app.model.*
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout

/**
 * Video on the Android Auto car screen (Fermata-style, sideload + Unknown sources).
 * Uses the Car App Library navigation surface: the app draws into a VirtualDisplay backed by the car's surface.
 *
 * Safety rule (not optional): the picture is shown only while the car is parked. As soon as the car
 * (or, if the car does not report speed, the phone's GPS) says it is moving, the video track is turned off
 * and a "Driving – audio only" card is drawn instead; sound keeps playing. The picture returns after
 * [PARK_SETTLE_MS] of being stopped. If no speed source is available, video stays off.
 */
private const val MOVING_MPS = 1.0f          // ~3.6 km/h
private const val PARK_SETTLE_MS = 3_000L
private const val GPS_STALE_MS = 10_000L

class CarVideoService : CarAppService() {
    // Sideloaded build: accept any Android Auto host (the DHU and the real phone app).
    override fun createHostValidator() = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    override fun onCreateSession() = object : Session() {
        override fun onCreateScreen(intent: android.content.Intent) = VideoScreen(carContext)
    }
}

class VideoScreen(car: CarContext) : Screen(car), SurfaceCallback, DefaultLifecycleObserver {
    private val main = Handler(Looper.getMainLooper())
    private val player = carContext.player()
    private val session = MediaSession.Builder(carContext, player).setId("car-video").build()
    private var clips = carContext.queue()

    private var display: VirtualDisplay? = null
    private var screen: Presentation? = null
    private var frame: AspectRatioFrameLayout? = null
    private var card: TextView? = null
    private var caption: TextView? = null

    // speed state
    private var carSpeed: Float? = null
    private var gpsSpeed: Float? = null
    private var carAt = 0L
    private var gpsAt = 0L
    private var stoppedSince = 0L
    private var showVideo = false
    private var gpsListening = false

    private val speedListener = OnCarDataAvailableListener<Speed> { s ->
        val v = s.rawSpeedMetersPerSecond
        carAt = SystemClock.elapsedRealtime()
        carSpeed = if (v.status == CarValue.STATUS_SUCCESS) v.value else null
        evaluate()
    }
    private val gpsListener = LocationListener { loc: Location ->
        gpsSpeed = if (loc.hasSpeed()) loc.speed else null
        gpsAt = loc.elapsedRealtimeNanos / 1_000_000L
        evaluate()
    }
    private val tick = object : Runnable {
        override fun run() { evaluate(); main.postDelayed(this, 1000) }
    }

    init {
        lifecycle.addObserver(this)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        player.setMediaItems(clips.map { it.item() })
        player.prepare()
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0)
                    frame?.setAspectRatio(size.width * size.pixelWidthHeightRatio / size.height)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) = invalidate()
            override fun onMediaItemTransition(item: androidx.media3.common.MediaItem?, reason: Int) = updateCaption()
        })
    }

    override fun onCreate(owner: LifecycleOwner) {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        startSpeedSources()
        main.post(tick)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        main.removeCallbacksAndMessages(null)
        stopSpeedSources()
        releaseSurface()
        session.release()
        player.release()
    }

    // ---------- speed / parked detection ----------

    private fun startSpeedSources() {
        if (carContext.carAppApiLevel >= CarAppApiLevels.LEVEL_3) try {
            carContext.getCarService(CarHardwareManager::class.java).carInfo
                .addSpeedListener(ContextCompat.getMainExecutor(carContext), speedListener)
        } catch (_: Exception) { carSpeed = null }
        startGps()
    }

    private fun startGps() {
        if (gpsListening) return
        if (ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) return
        val lm = carContext.getSystemService(LocationManager::class.java) ?: return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, Looper.getMainLooper())
            gpsListening = true
        } catch (_: Exception) {}
    }

    private fun stopSpeedSources() {
        try { carContext.getCarService(CarHardwareManager::class.java).carInfo.removeSpeedListener(speedListener) } catch (_: Exception) {}
        try { carContext.getSystemService(LocationManager::class.java)?.removeUpdates(gpsListener) } catch (_: Exception) {}
        gpsListening = false
    }

    /** null = can't tell, true = moving, false = stopped. Car speed wins over phone GPS. */
    private fun moving(): Boolean? {
        carSpeed?.takeIf { it.isFinite() && SystemClock.elapsedRealtime() - carAt < GPS_STALE_MS }?.let { return kotlin.math.abs(it) > MOVING_MPS }
        val gps = gpsSpeed
        if (gps != null && SystemClock.elapsedRealtime() - gpsAt < GPS_STALE_MS) return gps > MOVING_MPS
        return null
    }

    private fun evaluate() {
        if (!gpsListening) startGps()
        val now = SystemClock.elapsedRealtime()
        val state = moving()
        if (state == false) { if (stoppedSince == 0L) stoppedSince = now } else stoppedSince = 0L
        val show = state == false && now - stoppedSince >= PARK_SETTLE_MS
        val message = when {
            show -> null
            state == true -> "🚗  Driving – audio only\nThe picture comes back when you stop."
            state == false -> "Parked – video in a moment…"
            else -> "Audio only\nRidePlayer can't tell if the car is parked.\nOpen RidePlayer on your phone and allow Location."
        }
        card?.text = message ?: ""
        card?.visibility = if (show) android.view.View.GONE else android.view.View.VISIBLE
        if (show != showVideo) {
            showVideo = show
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !show).build()
            frame?.visibility = if (show) android.view.View.VISIBLE else android.view.View.INVISIBLE
        }
    }

    // ---------- car surface -> virtual display -> presentation ----------

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        releaseSurface()
        val dm = carContext.getSystemService(DisplayManager::class.java)
        val vd = dm.createVirtualDisplay("RidePlayerCar", container.width, container.height,
            container.dpi, surface, 0)
        display = vd
        val p = Presentation(carContext, vd.display, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        val root = FrameLayout(p.context).apply { setBackgroundColor(Color.BLACK) }
        val videoView = SurfaceView(p.context)
        val f = AspectRatioFrameLayout(p.context).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            addView(videoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            visibility = if (showVideo) android.view.View.VISIBLE else android.view.View.INVISIBLE
        }
        root.addView(f, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        val c = TextView(p.context).apply {
            setTextColor(Color.WHITE); textSize = 22f; gravity = Gravity.CENTER
            setTypeface(Typeface.DEFAULT_BOLD); setBackgroundColor(Color.BLACK); setPadding(48, 48, 48, 48)
        }
        root.addView(c, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val cap = TextView(p.context).apply {
            setTextColor(Color.WHITE); textSize = 16f; setShadowLayer(6f, 0f, 0f, Color.BLACK)
            setPadding(32, 24, 32, 24)
        }
        root.addView(cap, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
        p.setContentView(root)
        try { p.show() } catch (e: Exception) { vd.release(); display = null; return }
        screen = p; frame = f; card = c; caption = cap
        player.setVideoSurfaceView(videoView)
        player.videoSize.let { if (it.width > 0 && it.height > 0) f.setAspectRatio(it.width * it.pixelWidthHeightRatio / it.height) }
        updateCaption()
        evaluate()
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) = releaseSurface()

    private fun releaseSurface() {
        player.clearVideoSurface()
        try { screen?.dismiss() } catch (_: Exception) {}
        display?.release()
        screen = null; display = null; frame = null; card = null; caption = null
    }

    private fun updateCaption() {
        caption?.text = if (clips.isEmpty()) "" else clips.getOrNull(player.currentMediaItemIndex)?.title ?: ""
    }

    // ---------- template ----------

    private fun icon(res: Int) = CarIcon.Builder(IconCompat.createWithResource(carContext, res)).build()
    private fun action(res: Int, title: String, onClick: () -> Unit) = Action.Builder()
        .setIcon(icon(res)).setTitle(title).setOnClickListener(onClick).build()

    fun reload() {
        clips = carContext.queue()
        player.setMediaItems(clips.map { it.item() })
        player.prepare()
    }

    fun playAt(index: Int) {
        if (index !in clips.indices) return
        player.seekTo(index, 0); player.play()
    }

    override fun onGetTemplate(): Template {
        val playing = player.isPlaying
        val strip = ActionStrip.Builder()
            .addAction(action(R.drawable.ic_playlist, "Library") { screenManager.push(LibraryScreen(carContext, this)) })
            .addAction(action(R.drawable.ic_back10, "-10s") { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)) })
            .addAction(action(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play") {
                if (clips.isEmpty()) { screenManager.push(LibraryScreen(carContext, this)); return@action }
                if (player.isPlaying) player.pause() else player.play()
            })
            .addAction(action(R.drawable.ic_fwd10, "+10s") { player.seekTo(player.currentPosition + 10_000) })
            .build()
        val mapStrip = ActionStrip.Builder()
            .addAction(Action.Builder().setIcon(icon(R.drawable.ic_previous)).setOnClickListener { player.seekToPreviousMediaItem() }.build())
            .addAction(Action.Builder().setIcon(icon(R.drawable.ic_next)).setOnClickListener { player.seekToNextMediaItem() }.build())
            .build()
        return NavigationTemplate.Builder()
            .setActionStrip(strip)
            .setMapActionStrip(mapStrip)
            .setBackgroundColor(CarColor.createCustom(Color.BLACK, Color.BLACK))
            .build()
    }
}

class LibraryScreen(car: CarContext, private val video: VideoScreen) : Screen(car) {
    override fun onGetTemplate(): Template {
        val clips = carContext.queue()
        val list = ItemList.Builder()
        if (clips.isEmpty()) list.setNoItemsMessage("No videos yet. Open RidePlayer on your phone and tap Add files.")
        clips.take(100).forEachIndexed { i, clip ->
            list.addItem(Row.Builder().setTitle(clip.title).setOnClickListener {
                video.reload(); video.playAt(i); screenManager.pop()
            }.build())
        }
        return ListTemplate.Builder().setTitle("RidePlayer library").setHeaderAction(Action.BACK)
            .setSingleList(list.build()).build()
    }
}
