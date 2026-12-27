package dev.hndr.echomuse.ui

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.LruCache
import android.view.Surface
import android.view.TextureView
import android.view.View
import jp.nuits.muse.protocol.AvatarAssets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

// Keep the selected account and both neighbours warm across swipes. A cold
// clip plays once, muted, instead of seeking the hardware decoder for every frame.
private const val SIDE = 106
private const val MAX_FRAMES = 56
private val decoder = Mutex()
private val loops = LruCache<String, IdleAvatarLoop>(3)

internal data class AvatarTiming(val frames: Int, val intervalMs: Long)

internal fun avatarTiming(durationMs: Long): AvatarTiming? {
    if (durationMs !in 100L..60_000L) return null
    val count = (durationMs / 100).toInt().coerceIn(2, MAX_FRAMES)
    return AvatarTiming(count, durationMs / count)
}

internal data class IdleAvatarLoop(val frames: List<Bitmap>, val intervalMs: Long)

// Called on Main. Cache hits never wait for the other portrait to finish sampling.
internal suspend fun idleAvatarLoop(assets: AvatarAssets, view: TextureView): IdleAvatarLoop? {
    val file = assets.idleClip ?: return null
    val key = withContext(Dispatchers.IO) {
        "${assets.ownerKey}|${assets.idleVersion}|${file.absolutePath}|${file.lastModified()}|${file.length()}"
    }
    loops.get(key)?.let { return it }
    return decoder.withLock {
        loops.get(key)?.let { return@withLock it }
        try {
            withTimeoutOrNull(65_000L) { sampleIdleClip(file, view) }?.also { loops.put(key, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // Keep the still portrait if the cache changed or the decoder is busy.
        }
    }
}

private suspend fun sampleIdleClip(file: File, view: TextureView): IdleAvatarLoop? {
    val surfaceReady = CompletableDeferred<SurfaceTexture>()
    val done = CompletableDeferred<IdleAvatarLoop?>()
    val frames = ArrayList<Bitmap>(MAX_FRAMES)
    var timing: AvatarTiming? = null
    var duration = 0L
    var startNs: Long? = null
    val player = MediaPlayer()
    try {
        view.alpha = 0f // A reused texture may still show the previous account.
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surfaceReady.complete(st)
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                done.complete(null)
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                val schedule = timing ?: return
                if (done.isCompleted || frames.size >= schedule.frames) return
                val now = System.nanoTime()
                val start = startNs ?: now.also { startNs = it }
                if ((now - start) / 1_000_000 < frames.size * schedule.intervalMs) return
                val frame = view.getBitmap(SIDE, SIDE) ?: return
                frames.add(frame)
                view.alpha = 1f
            }
        }
        view.visibility = View.VISIBLE
        val texture = view.surfaceTexture ?: withTimeoutOrNull(2_000) { surfaceReady.await() } ?: return null
        val surface = Surface(texture)
        try {
            player.setSurface(surface)
        } finally {
            surface.release()
        }
        player.setVolume(0f, 0f)
        player.setOnErrorListener { _, _, _ -> done.complete(null); true }
        player.setOnPreparedListener {
            if (!done.isCompleted) {
                duration = it.duration.toLong()
                timing = avatarTiming(duration)
                if (timing != null) it.start() else done.complete(null)
            }
        }
        player.setOnCompletionListener {
            done.complete(if (frames.size < 2) null else IdleAvatarLoop(frames, duration / frames.size))
        }
        player.setDataSource(file.absolutePath)
        player.prepareAsync()
        return done.await()
    } finally {
        done.cancel()
        view.surfaceTextureListener = null
        view.visibility = View.GONE
        player.release()
    }
}
