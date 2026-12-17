package com.anotherzone.azcinema

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

class PlayerActivity : Activity() {
    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var overlay: LinearLayout
    private lateinit var title: TextView
    private lateinit var playButton: Button
    private lateinit var seekBar: SeekBar
    private lateinit var elapsed: TextView
    private lateinit var duration: TextView
    private lateinit var brightnessBar: SeekBar
    private lateinit var speedButton: Button
    private var locked = false
    private var brightness = 0.65f
    private var speedIndex = 1
    private val speeds = floatArrayOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    private var items: ArrayList<String> = arrayListOf()
    private var index = 0
    private var isUrl = false
    private var seeking = false
    @Volatile private var softwareFallbackTried = false
    private var resumeAfterStop = false
    private var viewsAttached = false
    private val handler = Handler(Looper.getMainLooper())

    private val progressTask = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && !seeking) {
                val length = p.length.coerceAtLeast(0L)
                val time = p.time.coerceAtLeast(0L)
                seekBar.max = if (length > Int.MAX_VALUE) Int.MAX_VALUE else length.toInt().coerceAtLeast(1)
                seekBar.progress = if (length > Int.MAX_VALUE) ((time.toDouble() / length) * Int.MAX_VALUE).toInt() else time.toInt()
                elapsed.text = formatTime(time)
                duration.text = formatTime(length)
                playButton.text = if (p.isPlaying) "Ⅱ" else "▶"
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()
        brightness = window.attributes.screenBrightness.takeIf { it in 0.05f..1f } ?: 0.65f
        items = intent.getStringArrayListExtra("items") ?: arrayListOf()
        index = intent.getIntExtra("index", 0).coerceAtLeast(0)
        isUrl = intent.getBooleanExtra("isUrl", false)
        if (items.isEmpty()) {
            Toast.makeText(this, "No video was selected.", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        videoLayout = VLCVideoLayout(this)
        root.addView(videoLayout, FrameLayout.LayoutParams(-1, -1))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(34, 24, 34, 28)
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00101010, 0xCC080808.toInt(), 0xF2080808.toInt())
            )
        }
        title = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 21f
            maxLines = 1
            setShadowLayer(5f, 1f, 1f, 0xFF000000.toInt())
        }
        val subtitle = TextView(this).apply {
            text = "AZ CINEMA"
            setTextColor(0xFFCEB5F2.toInt())
            textSize = 12f
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        top.addView(title)
        top.addView(subtitle)
        overlay.addView(top)

        val spacer = View(this)
        overlay.addView(spacer, LinearLayout.LayoutParams(1, 0, 1f))
        val center = FrameLayout(this)
        playButton = Button(this).apply {
            text = "▶"
            textSize = 30f
            isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xAA171222.toInt())
                setStroke(2, 0xFFCEB5F2.toInt())
            }
            foreground = controlBackground(false)
            setOnFocusChangeListener { view, hasFocus ->
                view.foreground = controlBackground(hasFocus)
                view.scaleX = if (hasFocus) 1.08f else 1f
                view.scaleY = if (hasFocus) 1.08f else 1f
                if (hasFocus) showControls()
            }
            setOnClickListener { togglePlayback() }
        }
        center.addView(playButton, FrameLayout.LayoutParams(76, 76, Gravity.CENTER))
        overlay.addView(center, LinearLayout.LayoutParams(-1, 0, 1f))

        val brightnessRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        brightnessRow.addView(TextView(this).apply { text = "☼"; textSize = 20f; setTextColor(0xFFFFFFFF.toInt()) })
        brightnessBar = SeekBar(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setOnFocusChangeListener { view, hasFocus ->
                view.foreground = controlBackground(hasFocus)
                if (hasFocus) showControls()
            }
            max = 100
            progress = (brightness * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) { showControls() }
                override fun onStopTrackingTouch(bar: SeekBar?) {}
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (fromUser) {
                        brightness = value.coerceAtLeast(5) / 100f
                        window.attributes = window.attributes.apply { screenBrightness = brightness }
                    }
                }
            })
        }
        brightnessRow.addView(brightnessBar, LinearLayout.LayoutParams(180, 34))
        overlay.addView(brightnessRow)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        elapsed = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            text = "00:00"
        }
        duration = TextView(this).apply {
            setTextColor(0xFFD7D0DF.toInt())
            textSize = 13f
            text = "00:00"
        }
        seekBar = SeekBar(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setOnFocusChangeListener { view, hasFocus ->
                view.foreground = controlBackground(hasFocus)
                if (hasFocus) showControls()
            }
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar?) {
                    seeking = true
                    showControls()
                }
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val p = player
                    if (p != null && p.length > 0) p.time = (bar!!.progress.toLong() * p.length) / bar.max.coerceAtLeast(1)
                    seeking = false
                }
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) elapsed.text = formatTime((player?.length ?: 0L) * progress / (bar?.max ?: 1).coerceAtLeast(1))
                }
            })
        }
        timeRow.addView(elapsed)
        timeRow.addView(seekBar, LinearLayout.LayoutParams(0, 42, 1f).apply {
            leftMargin = 12
            rightMargin = 12
        })
        timeRow.addView(duration)
        overlay.addView(timeRow)

        val actions = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(playerControl("Previous") { playAt(index - 1); showControls() })
        actions.addView(playerControl("⟲ 10") { seekBy(-10000) })
        speedButton = playerControl("Speed 1×") { cycleSpeed() }
        actions.addView(speedButton)
        actions.addView(playerControl("Lock") { toggleLock() })
        actions.addView(playerControl("Episodes") { showEpisodes() })
        actions.addView(playerControl("Audio & Subtitles") { showTracks() })
        actions.addView(playerControl("10 ⟳") { seekBy(10000) })
        actions.addView(playerControl("Next") { playAt(index + 1); showControls() })
        overlay.addView(actions)

        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        videoLayout.setOnClickListener {
            if (overlay.visibility == View.VISIBLE) hideControls() else showControls()
        }

        libVlc = LibVLC(this, arrayListOf())
        player = MediaPlayer(libVlc).also { mp ->
            mp.attachViews(videoLayout, null, false, false)
            viewsAttached = true
            mp.setEventListener(object : MediaPlayer.EventListener {
                override fun onEvent(event: MediaPlayer.Event) {
                    when (event.type) {
                        MediaPlayer.Event.EndReached -> runOnUiThread {
                            if (index < items.lastIndex) playAt(index + 1) else showControls()
                        }
                        MediaPlayer.Event.Playing, MediaPlayer.Event.Paused -> runOnUiThread {
                            playButton.text = if (mp.isPlaying) "Ⅱ" else "▶"
                        }
                        MediaPlayer.Event.EncounteredError -> {
                            if (!softwareFallbackTried) {
                                softwareFallbackTried = true
                                runOnUiThread {
                                    Toast.makeText(this@PlayerActivity, "Trying compatibility playback…", Toast.LENGTH_SHORT).show()
                                    startCurrentMedia(forceSoftwareDecode = true)
                                }
                            } else {
                                runOnUiThread {
                                    playButton.text = "▶"
                                    Toast.makeText(
                                        this@PlayerActivity,
                                        "This video could not be played. The file may be incomplete or use an unsupported codec/container.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    showControls()
                                }
                            }
                        }
                    }
                }
            })
        }

        playAt(index)
        handler.post(progressTask)
        playButton.requestFocus()
    }

    private fun enterImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) String.format("%d:%02d:%02d", hours, minutes, seconds)
        else String.format("%02d:%02d", minutes, seconds)
    }

    private fun togglePlayback() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
        playButton.text = if (p.isPlaying) "Ⅱ" else "▶"
        showControls()
    }


    private fun controlBackground(focused: Boolean) =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 12f
            setColor(if (focused) 0xFF38264F.toInt() else 0xAA171222.toInt())
            setStroke(if (focused) 3 else 1, if (focused) 0xFFE0C5FF.toInt() else 0xFF80699A.toInt())
        }

    private fun playerControl(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = true
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(10, 8, 10, 8)
            background = controlBackground(false)
            setOnFocusChangeListener { view, hasFocus ->
                view.background = controlBackground(hasFocus)
                view.scaleX = if (hasFocus) 1.06f else 1f
                view.scaleY = if (hasFocus) 1.06f else 1f
                if (hasFocus) showControls()
            }
            setOnClickListener { action() }
        }

    private fun seekBy(delta: Long) {
        player?.let { it.time = (it.time + delta).coerceIn(0L, it.length.coerceAtLeast(0L)) }
        showControls()
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speeds.size
        try { player?.setRate(speeds[speedIndex]) } catch (_: Exception) {}
        speedButton.text = "Speed " + speeds[speedIndex] + "×"
        Toast.makeText(this, "Playback speed " + speeds[speedIndex] + "×", Toast.LENGTH_SHORT).show()
        showControls()
    }

    private fun toggleLock() {
        locked = !locked
        Toast.makeText(this, if (locked) "Controls locked · press BACK to unlock" else "Controls unlocked", Toast.LENGTH_SHORT).show()
        showControls()
    }

    private fun showEpisodes() {
        val names = items.map { File(it).name.substringAfter("_").replace('_', ' ').substringBeforeLast('.') }
        android.app.AlertDialog.Builder(this).setTitle("Episodes")
            .setSingleChoiceItems(names.toTypedArray(), index) { dialog, which ->
                dialog.dismiss()
                playAt(which)
                showControls()
            }.setNegativeButton("Close", null).show()
    }

    private fun showTracks() {
        val p = player ?: return
        android.app.AlertDialog.Builder(this).setTitle("Audio & Subtitles")
            .setItems(arrayOf("Audio tracks", "Subtitles")) { _, which ->
                val getter = if (which == 0) "getAudioTracks" else "getSpuTracks"
                val setter = if (which == 0) "setAudioTrack" else "setSpuTrack"
                try {
                    val method = p.javaClass.methods.firstOrNull { it.name == getter && it.parameterTypes.isEmpty() }
                        ?: throw IllegalStateException("Track selection is unavailable")
                    val tracks = method.invoke(p) as? Array<*> ?: emptyArray<Any>()
                    val ids = tracks.mapNotNull { t -> t?.let { runCatching { it.javaClass.getField("id").getInt(it) }.getOrNull() } }
                    val labels = tracks.mapIndexed { i, t ->
                        if (t == null) "Track " + (i + 1)
                        else runCatching { t.javaClass.getField("name").get(t).toString() }.getOrDefault("Track " + (i + 1))
                    }
                    android.app.AlertDialog.Builder(this).setTitle(if (which == 0) "Audio tracks" else "Subtitles")
                        .setItems((listOf("Off") + labels).toTypedArray()) { dialog, selected ->
                            val id = if (selected == 0) -1 else ids.getOrNull(selected - 1) ?: -1
                            p.javaClass.methods.firstOrNull { it.name == setter && it.parameterTypes.size == 1 }?.invoke(p, id)
                            dialog.dismiss()
                        }.setNegativeButton("Close", null).show()
                } catch (e: Exception) {
                    Toast.makeText(this, e.message ?: "Track list unavailable", Toast.LENGTH_SHORT).show()
                }
            }.show()
    }

    private fun showControls() {
        overlay.visibility = View.VISIBLE
        handler.removeCallbacks(hideTask)
        // Give TV-remote users enough time to move between controls and finish
        // an action. Every key/touch/focus interaction restarts this idle timer.
        handler.postDelayed(hideTask, 8000)
    }

    private fun hideControls() {
        if (player?.isPlaying == true && !locked) {
            overlay.visibility = View.GONE
            playButton.clearFocus()
        }
    }

    private val hideTask = Runnable { hideControls() }

    private fun playAt(newIndex: Int) {
        if (newIndex !in items.indices) return
        index = newIndex
        softwareFallbackTried = false
        val raw = items[index].substringAfterLast('/').substringAfterLast('\\')
        title.text = raw.substringAfter("_", raw).replace('_', ' ').replace('.', ' ')
        val localFile = if (isUrl) null else File(items[index])
        if (localFile != null && (!localFile.isFile || !localFile.canRead() || localFile.length() == 0L)) {
            Toast.makeText(this, "Video file is missing, empty, or unreadable: ${localFile.name}", Toast.LENGTH_LONG).show()
            showControls()
            return
        }
        startCurrentMedia(forceSoftwareDecode = false)
    }

    private fun startCurrentMedia(forceSoftwareDecode: Boolean) {
        val vlc = libVlc ?: return
        val mp = player ?: return
        try {
            mp.stop()
            val uri = if (isUrl) Uri.parse(items[index]) else Uri.fromFile(File(items[index]))
            val media = Media(vlc, uri).apply {
                addOption(if (isUrl) ":network-caching=10000" else ":file-caching=3000")
                addOption(":no-video-title-show")
                if (forceSoftwareDecode) addOption(":avcodec-hw=none")
            }
            mp.media = media
            media.release()
            mp.play()
            seekBar.progress = 0
            elapsed.text = "00:00"
            duration.text = "00:00"
            playButton.text = "Ⅱ"
            showControls()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start video: ${e.message ?: "media error"}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::overlay.isInitialized && overlay.visibility == View.VISIBLE && !locked) {
            showControls()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (locked && keyCode != KeyEvent.KEYCODE_BACK) return true
        when (keyCode) {
            // Physical media keys remain global. DPAD/ENTER are deliberately left to
            // Android's focus system while the overlay is visible so users can reach
            // brightness, seek, speed, lock, episodes and track controls.
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                togglePlayback()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (overlay.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
                seekBy(-10000)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (overlay.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
                seekBy(10000)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (overlay.visibility != View.VISIBLE) {
                    showControls()
                    playButton.requestFocus()
                    return true
                }
                // Let the focused widget / Android focus traversal handle the direction.
                return super.onKeyDown(keyCode, event)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (overlay.visibility != View.VISIBLE) {
                    showControls()
                    playButton.requestFocus()
                    return true
                }
                // Do not toggle playback here: the focused Button/SeekBar must receive
                // the OK key so each visible control performs its own action.
                return super.onKeyDown(keyCode, event)
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { playAt(index + 1); showControls(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { playAt(index - 1); showControls(); return true }
            KeyEvent.KEYCODE_BACK -> {
                if (locked) { locked = false; showControls(); return true }
                finish()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStart() {
        super.onStart()
        val mp = player
        if (mp != null) {
            try {
                if (!viewsAttached) {
                    mp.attachViews(videoLayout, null, false, false)
                    viewsAttached = true
                }
                if (resumeAfterStop) mp.play()
                resumeAfterStop = false
                handler.removeCallbacks(progressTask)
                handler.post(progressTask)
            } catch (e: Exception) {
                android.util.Log.e("AZCINEMA_PLAYER", "Could not restore video surface", e)
                Toast.makeText(this, "Could not restore the video surface.", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStop() {
        handler.removeCallbacks(progressTask)
        handler.removeCallbacks(hideTask)
        player?.let {
            resumeAfterStop = it.isPlaying
            try {
                it.pause()
                if (viewsAttached) {
                    it.detachViews()
                    viewsAttached = false
                }
            } catch (e: Exception) {
                android.util.Log.w("AZCINEMA_PLAYER", "Could not detach video surface cleanly", e)
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressTask)
        handler.removeCallbacks(hideTask)
        player?.let {
            try { it.stop() } catch (_: Exception) { }
            if (viewsAttached) try { it.detachViews() } catch (_: Exception) { }
            viewsAttached = false
            it.release()
        }
        player = null
        libVlc?.release()
        libVlc = null
        super.onDestroy()
    }
}
