package com.vibinstudios.rideplayer

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.*
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

private val ACCENT = Color.parseColor("#53E6C7")
private val PANEL = Color.BLACK
private const val VOLUME_STEPS = 20          // 5 % per knob click / button press
private const val SEEK_STEP_MS = 10_000L

/**
 * Parked video player. Built from classic Views on purpose: the Android Automotive RotaryService
 * (commander knob / rotary controller) moves focus through View focus search, which Compose does not expose.
 * Every control is focusable with a high-contrast ring, and everything also works by touch.
 */
class MainActivity : ComponentActivity() {
    private val video by lazy { player() }
    private val prefs by lazy { getSharedPreferences("ride", 0) }
    private val main = Handler(Looper.getMainLooper())
    private var clips = emptyList<Clip>()
    private var showPlaylist = true
    private var fullscreen = false
    private var volume = 1f
    private var insets = WindowInsetsCompat.CONSUMED

    private lateinit var root: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var videoFrame: FrameLayout
    private lateinit var seekRow: LinearLayout
    private lateinit var transport: LinearLayout
    private lateinit var playlistScroll: ScrollView
    private lateinit var playlistRows: LinearLayout
    private lateinit var playlistButton: ImageButton
    private lateinit var playButton: ImageButton
    private lateinit var seek: SeekBar
    private lateinit var elapsed: TextView
    private lateinit var total: TextView
    private lateinit var volumeBar: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var volumeToast: TextView
    private lateinit var empty: TextView

    private fun notice(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private val locationAsk = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.none { it }) notice("Without Location, video on the Android Auto screen stays off (audio only), because RidePlayer can't tell when the car is parked.")
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        val added = files.distinct().filter { uri -> clips.none { it.uri == uri } }.mapNotNull { uri ->
            runCatching {
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                require(name.substringAfterLast('.').lowercase() in setOf("mp4", "mkv", "mpeg", "mpg"))
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                Clip(uri, name)
            }.getOrElse { notice("Choose an accessible MP4, MKV or MPEG file"); null }
        }
        addClips(added)
    }

    private fun importMovies() {
        val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)
        val added = dir?.listFiles().orEmpty().filter {
            it.isFile && it.extension.lowercase() in setOf("mp4", "mkv", "mpeg", "mpg")
        }.sortedBy { it.name }.map { Clip(android.net.Uri.fromFile(it), it.name) } - clips.toSet()
        if (added.isEmpty()) notice("No new files in app Movies folder") else addClips(added)
    }

    private fun addClips(added: List<Clip>) {
        if (added.isEmpty()) return
        clips = clips + added
        save(clips)
        video.addMediaItems(added.map { it.item() })
        renderPlaylist()
    }

    // ---------- player actions ----------

    private fun togglePlay() {
        if (clips.isEmpty()) return
        if (video.isPlaying) video.pause() else {
            if (video.playbackState == Player.STATE_IDLE) video.prepare()
            if (video.playbackState == Player.STATE_ENDED) video.seekToDefaultPosition(0)
            video.play()
        }
    }

    private fun playAt(index: Int) {
        video.seekToDefaultPosition(index)
        video.prepare()
        video.play()
    }

    private fun seekBy(ms: Long) {
        if (clips.isEmpty()) return
        val end = video.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        video.seekTo((video.currentPosition + ms).coerceIn(0L, end))
    }

    private val feedback = Feedback()

    private fun setVolume(value: Float, announce: Boolean) {
        volume = Math.round(value.coerceIn(0f, 1f) * VOLUME_STEPS).toFloat() / VOLUME_STEPS
        video.volume = volume
        prefs.edit().putFloat("volume", volume).apply()
        val pct = "${Math.round(volume * 100)}%"
        volumeLabel.text = pct
        val step = Math.round(volume * VOLUME_STEPS)
        if (volumeBar.progress != step) volumeBar.progress = step
        if (announce) {
            feedback.tone(330 + (volume * 460).toInt(), .02f + volume * .065f)
            volumeToast.text = "Volume $pct"
            volumeToast.visibility = View.VISIBLE
            main.removeCallbacks(hideToast)
            main.postDelayed(hideToast, 1500)
        }
    }
    private val hideToast = Runnable { volumeToast.visibility = View.GONE }

    private fun setPlaylistVisible(show: Boolean) {
        showPlaylist = show
        prefs.edit().putBoolean("playlist", show).apply()
        playlistScroll.visibility = if (show && !fullscreen) View.VISIBLE else View.GONE
        playlistButton.contentDescription = if (show) "Hide playlist" else "Show playlist"
        playlistButton.imageTintList = ColorStateList.valueOf(if (show) ACCENT else Color.WHITE)
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        val chrome = if (on) View.GONE else View.VISIBLE
        topBar.visibility = chrome
        seekRow.visibility = chrome
        transport.visibility = chrome
        playlistScroll.visibility = if (!on && showPlaylist) View.VISIBLE else View.GONE
        root.setBackgroundColor(if (on) Color.BLACK else PANEL)
        // Full screen: the video is the only focus target, so a knob press (or tap) exits.
        videoFrame.focusable = if (on) View.FOCUSABLE else View.NOT_FOCUSABLE
        videoFrame.contentDescription = if (on) "Video, full screen. Press to exit." else "Video. Tap for full screen."
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
            videoFrame.requestFocus()
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
            playButton.requestFocus()
        }
        backCallback.isEnabled = on
        applyInsets()
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setFullscreen(false)
    }

    private fun applyInsets() {
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        if (fullscreen) root.setPadding(0, 0, 0, 0) else root.setPadding(bars.left, bars.top, bars.right, bars.bottom)
    }

    /** Hardware keys: media keys anywhere; in full screen, D-pad / nudge changes volume. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { togglePlay(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { if (!video.isPlaying) togglePlay(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { video.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { if (video.hasNextMediaItem()) video.seekToNextMediaItem(); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { video.seekToPrevious(); return true }
            }
            if (fullscreen) when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT ->
                    { setVolume(volume + 1f / VOLUME_STEPS, true); return true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT ->
                    { setVolume(volume - 1f / VOLUME_STEPS, true); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- UI construction ----------

    /** Focus ring for rotary/knob users plus a ripple for touch. */
    private fun knobBackground(round: Boolean = false): RippleDrawable {
        val radius = if (round) dp(32).toFloat() else dp(12).toFloat()
        val ring = GradientDrawable().apply {
            cornerRadius = radius; setColor(Color.argb(40, 83, 230, 199)); setStroke(dp(3), ACCENT)
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.BLACK, 0xff41454a.toInt())
            ).apply { cornerRadius = radius; setStroke(dp(3), Color.WHITE) })
            addState(intArrayOf(android.R.attr.state_focused), ring)
            addState(intArrayOf(), GradientDrawable().apply { cornerRadius = radius; setColor(0xff17191d.toInt()); setStroke(dp(2), 0xff858990.toInt()) })
        }
        val mask = GradientDrawable().apply { cornerRadius = radius; setColor(Color.WHITE) }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(70, 83, 230, 199)), states, mask)
    }

    private fun iconButton(icon: Int, label: String, size: Int = 64, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = label
        scaleType = ImageView.ScaleType.FIT_CENTER
        val pad = dp(15)
        setPadding(pad, pad, pad, pad)
        background = knobBackground(round = true)
        isFocusable = true
        feedback.bind(this, onClick)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginStart = dp(4); marginEnd = dp(4) }
    }

    private fun textButton(label: String, filled: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(if (filled) PANEL else Color.WHITE)
        textSize = 16f
        minHeight = dp(64)
        setPadding(dp(18), 0, dp(18), 0)
        background = if (filled) RippleDrawable(ColorStateList.valueOf(Color.argb(90, 255, 255, 255)),
            StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                    cornerRadius = dp(26).toFloat(); setColor(ACCENT); setStroke(dp(3), Color.WHITE) })
                addState(intArrayOf(), GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(ACCENT) })
            }, null) else knobBackground()
        stateListAnimator = null
        feedback.bind(this, onClick)
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, dp(64)).apply { marginStart = dp(6) }
    }

    private fun label(text: String, size: Float = 14f, color: Int = Color.WHITE) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
    }

    private fun knobSeekBar(max: Int, label: String) = SeekBar(this).apply {
        this.max = max
        keyProgressIncrement = 1
        contentDescription = label
        isFocusable = true
        background = knobBackground()
        thumbTintList = ColorStateList.valueOf(ACCENT)
        progressTintList = ColorStateList.valueOf(ACCENT)
        progressBackgroundTintList = ColorStateList.valueOf(Color.argb(110, 255, 255, 255))
        minimumHeight = dp(64)
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun buildUi() {
        val width = resources.configuration.screenWidthDp
        val wide = width > resources.configuration.screenHeightDp && width >= 740

        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(10), dp(6))
            addView(label("RidePlayer", 26f).apply {
                typeface = android.graphics.Typeface.create(resources.getFont(R.font.open_sans), android.graphics.Typeface.BOLD)
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(12, 26, 1, TypedValue.COMPLEX_UNIT_SP)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            playlistButton = iconButton(R.drawable.ic_playlist, "Hide playlist") { setPlaylistVisible(!showPlaylist) }
            addView(playlistButton)
            if (packageManager.hasSystemFeature("android.hardware.type.automotive")) {
                addView(textButton("Scan Movies") { importMovies() })
            }
            addView(textButton("Add files", filled = true) {
                runCatching { picker.launch(arrayOf("*/*")) }.onFailure { notice("No document picker installed on this device") }
            })
        }

        val playerView = PlayerView(this).apply {
            player = video
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
            setBackgroundColor(Color.BLACK)
            isFocusable = false
        }
        volumeToast = label("", 18f).apply {
            visibility = View.GONE
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Color.argb(200, 0, 0, 0)) }
        }
        empty = label("Add MP4, MKV or MPEG files to start.", 16f)
        videoFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            addView(volumeToast, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(20) })
            setOnClickListener { setFullscreen(!fullscreen) }
            focusable = View.NOT_FOCUSABLE
        }

        elapsed = label("0:00")
        total = label("0:00")
        seek = knobSeekBar(1000, "Seek").apply {
            keyProgressIncrement = 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    val d = video.duration
                    if (fromUser && d > 0) video.seekTo(d * progress / 1000)
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        seekRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            addView(elapsed)
            addView(seek, LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(8), 0, dp(8), 0) })
            addView(total)
        }

        volumeBar = knobSeekBar(VOLUME_STEPS, "Volume").apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) setVolume(progress.toFloat() / VOLUME_STEPS, true)
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        volumeLabel = label("100%").apply { minWidth = dp(44) }
        playButton = iconButton(R.drawable.ic_play, "Play", size = 64) { togglePlay() }
        val playback = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            addView(iconButton(R.drawable.ic_previous, "Previous") { video.seekToPrevious() })
            addView(iconButton(R.drawable.ic_back10, "Back 10 seconds") { seekBy(-SEEK_STEP_MS) })
            addView(playButton)
            addView(iconButton(R.drawable.ic_fwd10, "Forward 10 seconds") { seekBy(SEEK_STEP_MS) })
            addView(iconButton(R.drawable.ic_next, "Next") { if (video.hasNextMediaItem()) video.seekToNextMediaItem() })
            if (width < 376) {
                setPadding(0, dp(2), 0, dp(6))
                for (i in 0 until childCount) {
                    val params = getChildAt(i).layoutParams as LinearLayout.LayoutParams
                    params.width = 0
                    params.weight = 1f
                    params.marginStart = dp(2)
                    params.marginEnd = dp(2)
                }
            }
        }
        val levels = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            addView(iconButton(R.drawable.ic_voldown, "Volume down") { setVolume(volume - 1f / VOLUME_STEPS, true) })
            addView(volumeBar, LinearLayout.LayoutParams(0, dp(64), 1f))
            addView(iconButton(R.drawable.ic_volup, "Volume up") { setVolume(volume + 1f / VOLUME_STEPS, true) })
            addView(volumeLabel)
            addView(iconButton(R.drawable.ic_fullscreen, "Full screen") { setFullscreen(true) })
        }

        transport = LinearLayout(this).apply {
            orientation = if (width >= 1180) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            addView(playback)
            addView(levels)
            if (orientation == LinearLayout.HORIZONTAL) playback.layoutParams.width = WRAP_CONTENT
        }

        val playerColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(videoFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(seekRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(transport, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        playlistRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), dp(12)) }
        playlistScroll = ScrollView(this).apply { addView(playlistRows); isFocusable = false }

        val body = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (wide) {
                addView(playerColumn, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
                addView(playlistScroll, LinearLayout.LayoutParams(dp(300), MATCH_PARENT))
            } else {
                addView(playerColumn, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.4f))
                addView(playlistScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            }
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PANEL)
            addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, i -> insets = i; applyInsets(); WindowInsetsCompat.CONSUMED }
        setContentView(root)
    }

    private var highlightedIndex = -1

    private fun updateHighlight() {
        val next = video.currentMediaItemIndex
        if (next == highlightedIndex) return
        fun tint(index: Int, color: Int) {
            // Child zero is the playlist header.
            val row = playlistRows.getChildAt(index + 1) as? LinearLayout
            (row?.getChildAt(0) as? TextView)?.setTextColor(color)
        }
        tint(highlightedIndex, Color.WHITE)
        tint(next, ACCENT)
        highlightedIndex = next
    }

    private fun renderPlaylist() {
        playlistRows.removeAllViews()
        playlistRows.addView(label("PLAYLIST   /   ${clips.size}", 15f, ACCENT).apply { setPadding(dp(8), dp(14), 0, dp(8)) })
        empty.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
        val now = if (clips.isEmpty()) -1 else video.currentMediaItemIndex
        highlightedIndex = now
        clips.forEachIndexed { index, clip ->
            val row = LinearLayout(this).apply { setPadding(0, dp(4), 0, dp(4)); gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = "${index + 1}    ${clip.title}"
                textSize = 16f
                setTextColor(if (index == now) ACCENT else Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                minHeight = dp(64)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(10), 0)
                background = knobBackground()
                isFocusable = true
                isClickable = true
                contentDescription = "Play ${clip.title}"
                feedback.bind(this) { playAt(index) }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(textButton("Remove") {
                val i = clips.indexOf(clip)
                if (i >= 0) video.removeMediaItem(i)
                clips = clips - clip
                save(clips)
                runCatching { contentResolver.releasePersistableUriPermission(clip.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                renderPlaylist()
            })
            playlistRows.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private var elapsedSecond = -1L
    private var durationSecond = -1L
    private val ticker = object : Runnable {
        override fun run() {
            val d = video.duration.coerceAtLeast(0L)
            val p = video.currentPosition.coerceAtLeast(0L)
            if (p / 1000 != elapsedSecond) {
                elapsedSecond = p / 1000
                elapsed.text = clock(p)
            }
            if (d / 1000 != durationSecond) {
                durationSecond = d / 1000
                total.text = clock(d)
            }
            if (!seek.isPressed) seek.progress = if (d > 0) (p * 1000 / d).toInt() else 0
            if (video.isPlaying) main.postDelayed(this, 500)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        onBackPressedDispatcher.addCallback(this, backCallback)
        clips = queue()
        buildUi()
        setVolume(prefs.getFloat("volume", 1f), announce = false)
        setPlaylistVisible(state?.getBoolean("playlist") ?: prefs.getBoolean("playlist", true))
        video.addListener(object : Player.Listener {
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) = updateHighlight()
            override fun onEvents(player: Player, events: Player.Events) {
                if (lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) {
                    main.removeCallbacks(ticker)
                    main.post(ticker)
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playButton.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                playButton.contentDescription = if (isPlaying) "Pause" else "Play"
                if (isPlaying) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED) video.pause()
            }
            override fun onPlayerError(error: PlaybackException) {
                notice("Cannot play file. Check access and codec support.")
            }
        })
        video.setMediaItems(clips.map { it.item() })
        if (state != null && clips.isNotEmpty()) {
            video.seekTo(state.getInt("index").coerceIn(clips.indices), state.getLong("position"))
            video.prepare()
        }
        renderPlaylist()
        setFullscreen(state?.getBoolean("fullscreen") == true)
        if (state == null && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notice("Allow Location so RidePlayer can show video on the Android Auto screen only while parked.")
            locationAsk.launch(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    override fun onResume() {
        super.onResume()
        main.post(ticker)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("index", video.currentMediaItemIndex)
        outState.putLong("position", video.currentPosition)
        outState.putBoolean("fullscreen", fullscreen)
        outState.putBoolean("playlist", showPlaylist)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        video.pause()
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        feedback.release()
        video.release()
        super.onDestroy()
    }
}

private fun clock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
