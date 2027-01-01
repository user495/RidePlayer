package com.vibinstudios.rideplayer

import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.*
import androidx.media3.ui.PlayerView

class MainActivity : ComponentActivity() {
    private val video by lazy { player() }
    private var clips by mutableStateOf(emptyList<Clip>())
    private var current by mutableIntStateOf(-1)
    private var expanded by mutableStateOf(false)
    private fun notice(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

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
        if (added.isNotEmpty()) {
            clips = clips + added
            save(clips)
            video.addMediaItems(added.map { it.item() })
        }
    }

    private fun importMovies() {
        val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)
        val added = dir?.listFiles().orEmpty().filter {
            it.isFile && it.extension.lowercase() in setOf("mp4", "mkv", "mpeg", "mpg")
        }.sortedBy { it.name }.map { Clip(android.net.Uri.fromFile(it), it.name) } - clips.toSet()
        if (added.isEmpty()) {
            notice("No new files in app Movies folder")
            return
        }
        clips = clips + added
        save(clips)
        video.addMediaItems(added.map { it.item() })
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        clips = queue()
        video.addListener(object : Player.Listener {
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                current = if (item == null) -1 else video.currentMediaItemIndex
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
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF53E6C7), surface = Color(0xFF10192C))) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding()) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("RidePlayer", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                            TextButton(onClick = { expanded = !expanded }) {
                                Text(if (expanded) "Playlist" else "Expand")
                            }
                            if (packageManager.hasSystemFeature("android.hardware.type.automotive")) {
                                TextButton(onClick = { importMovies() }) { Text("Scan Movies") }
                            }
                            Button(onClick = {
                                runCatching { picker.launch(arrayOf("*/*")) }
                                    .onFailure { notice("No document picker installed on this device") }
                            }) { Text("Add files") }
                        }
                        AndroidView(factory = { PlayerView(it).apply { player = video } },
                            modifier = Modifier.fillMaxWidth().weight(1f))
                        if (!expanded) {
                            LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                item {
                                    Text("PLAYLIST   /   " + clips.size, color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(vertical = 10.dp))
                                    if (clips.isEmpty()) Text("Add MP4, MKV or MPEG files to start.")
                                }
                                itemsIndexed(clips, key = { _, clip -> clip.id }) { index, clip ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("${index + 1}    ${clip.title}", Modifier.weight(1f).clickable {
                                            video.seekToDefaultPosition(index)
                                            video.prepare()
                                            video.play()
                                        }.padding(vertical = 16.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            color = if (current == index) MaterialTheme.colorScheme.primary else Color.White)
                                        TextButton(onClick = {
                                            video.removeMediaItem(index)
                                            clips = clips - clip
                                            save(clips)
                                            runCatching { contentResolver.releasePersistableUriPermission(
                                                clip.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                                        }) { Text("Remove") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("index", video.currentMediaItemIndex)
        outState.putLong("position", video.currentPosition)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        video.pause()
        super.onPause()
    }

    override fun onDestroy() {
        video.release()
        super.onDestroy()
    }
}

