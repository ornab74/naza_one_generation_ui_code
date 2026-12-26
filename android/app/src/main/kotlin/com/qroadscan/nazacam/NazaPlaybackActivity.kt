package com.qroadscan.nazacam

import android.app.Activity
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.Toast
import java.io.File
import kotlin.math.min

/** Playback of a user-requested cache copy. Rotation only affects the view. */
class NazaPlaybackActivity : Activity(), MediaController.MediaPlayerControl,
    TextureView.SurfaceTextureListener {
    private var staged: File? = null
    private lateinit var view: TextureView
    private lateinit var controls: MediaController
    private var player: MediaPlayer? = null
    private var prepared = false
    private var position = 0
    private var resumePlayback = true
    private var foreground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val root = File(cacheDir, "naza-exports").canonicalFile
            val path = intent.getStringExtra("path") ?: error("Missing recording")
            val file = File(path).canonicalFile
            check(file.path.startsWith(root.path + File.separator) &&
                file.isFile && file.extension == "mp4") { "Invalid playback file" }
            staged = file
        } catch (exception: Exception) {
            Toast.makeText(this, exception.message, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        position = savedInstanceState?.getInt("position") ?: 0
        resumePlayback = savedInstanceState?.getBoolean("playing") ?: true
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        view = TextureView(this).apply {
            rotation = savedInstanceState?.getFloat("rotation") ?: 0f
            surfaceTextureListener = this@NazaPlaybackActivity
            setOnClickListener {
                if (controls.isShowing) controls.hide() else if (prepared) controls.show()
            }
        }
        frame.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        val rotate = Button(this).apply {
            text = "Rotate 180°"
            setOnClickListener {
                view.rotation = if (view.rotation == 0f) 180f else 0f
            }
        }
        frame.addView(rotate, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ))
        controls = object : MediaController(this) {
            override fun show(timeout: Int) {
                rotate.visibility = View.VISIBLE
                super.show(timeout)
            }

            override fun hide() {
                rotate.visibility = View.GONE
                super.hide()
            }
        }.apply {
            setMediaPlayer(this@NazaPlaybackActivity)
            setAnchorView(frame)
        }
        setContentView(frame)
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        val file = staged ?: return
        val media = MediaPlayer()
        player = media
        try {
            val surface = Surface(texture)
            try { media.setSurface(surface) } finally { surface.release() }
            media.setDataSource(file.absolutePath)
            media.setOnVideoSizeChangedListener { _, _, _ -> fitVideo() }
            media.setOnPreparedListener {
                if (it !== player) return@setOnPreparedListener
                prepared = true
                fitVideo()
                if (position > 0) it.seekTo(position)
                if (foreground && resumePlayback) start()
                if (foreground && view.isAttachedToWindow) controls.show()
            }
            media.setOnCompletionListener {
                view.keepScreenOn = false
                resumePlayback = false
                if (foreground) controls.show(0)
            }
            media.setOnErrorListener { _, _, _ ->
                playbackError()
                true
            }
            media.prepareAsync()
        } catch (_: Exception) {
            playbackError()
        }
    }

    private fun playbackError() {
        prepared = false
        Toast.makeText(this, "Unable to decode this video on the device", Toast.LENGTH_LONG).show()
        finish()
    }

    private fun fitVideo() {
        val media = player ?: return
        if (!prepared || view.width == 0 || view.height == 0) return
        val w = media.videoWidth
        val h = media.videoHeight
        if (w <= 0 || h <= 0) return
        val scale = min(view.width.toFloat() / w, view.height.toFloat() / h)
        view.setTransform(Matrix().apply {
            setScale(w * scale / view.width, h * scale / view.height, view.width / 2f, view.height / 2f)
        })
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = fitVideo()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        releasePlayer()
        return true
    }

    private fun releasePlayer() {
        if (prepared) position = getCurrentPosition()
        prepared = false
        player?.release()
        player = null
    }

    override fun start() {
        if (!prepared || !foreground) return
        resumePlayback = true
        view.keepScreenOn = true
        player?.start()
    }

    override fun pause() {
        resumePlayback = false
        if (isPlaying()) player?.pause()
        view.keepScreenOn = false
    }

    override fun isPlaying() = prepared && player?.isPlaying == true
    override fun seekTo(pos: Int) { if (prepared) player?.seekTo(pos) }
    override fun getDuration() = if (prepared) player?.duration ?: 0 else 0
    override fun getCurrentPosition() = if (prepared) player?.currentPosition ?: position else position
    override fun getAudioSessionId() = player?.audioSessionId ?: 0
    override fun getBufferPercentage() = 100
    override fun canPause() = true
    override fun canSeekBackward() = true
    override fun canSeekForward() = true

    override fun onResume() {
        super.onResume()
        foreground = true
        if (resumePlayback) start()
    }

    override fun onPause() {
        foreground = false
        if (::controls.isInitialized) controls.hide()
        if (isPlaying()) player?.pause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("position", getCurrentPosition())
        outState.putBoolean("playing", resumePlayback)
        if (::view.isInitialized) outState.putFloat("rotation", view.rotation)
    }

    override fun onDestroy() {
        releasePlayer()
        if (isFinishing) staged?.parentFile?.deleteRecursively()
        super.onDestroy()
    }
}
