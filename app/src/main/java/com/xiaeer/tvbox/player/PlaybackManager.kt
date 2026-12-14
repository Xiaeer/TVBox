package com.xiaeer.tvbox.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.xiaeer.tvbox.TVBoxApplication
import com.xiaeer.tvbox.parser.ResolvedPlayStream

/**
 * Lightweight ExoPlayer wrapper for basic playback operations used by the app.
 * Uses OkHttpDataSource to share proxy config with NetworkClient.
 */
class PlaybackManager(private val context: Context) {
    private var player: ExoPlayer? = null

    companion object {
        private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36"
    }

    @OptIn(UnstableApi::class)
    fun initPlayer(playerView: PlayerView) {
        if (player == null) {
            player = ExoPlayer.Builder(context).build()
        }
        playerView.player = player
    }

    fun clearStream() {
        player?.stop()
        player?.clearMediaItems()
    }

    @OptIn(UnstableApi::class)
    fun play(sourceId: String, stream: ResolvedPlayStream, positionMs: Long, playWhenReady: Boolean) {
        val userAgent = stream.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf(String::isNotBlank) ?: DEFAULT_USER_AGENT
        // 每次解析使用独立的请求头快照，包含 HLS 播放列表和分片。
        val session = TVBoxApplication.repository.activeSession(sourceId)
        val calls = TVBoxApplication.networkClient.mediaCalls(session, image = false)
        val httpFactory = OkHttpDataSource.Factory(calls)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(stream.headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) })
        val mediaSource = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(httpFactory)
            .createMediaSource(MediaItem.fromUri(stream.url))
        player?.setMediaSource(mediaSource, positionMs.coerceAtLeast(0L))
        player?.playWhenReady = playWhenReady
        player?.prepare()
    }

    /**
     * 设置播放状态监听器
     * @param listener 回调参数为 Player.STATE_* 常量
     */
    fun setPlaybackStateListener(listener: (Int) -> Unit) {
        player?.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                listener(state)
            }
        })
    }

    /**
     * 设置单集播完监听器，仅在状态首次进入 STATE_ENDED 时触发一次，避免重复回调。
     */
    fun setOnPlaybackEndedListener(listener: () -> Unit) {
        player?.addListener(object : Player.Listener {
            private var endedHandled = false

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    if (!endedHandled) {
                        endedHandled = true
                        listener()
                    }
                } else {
                    endedHandled = false
                }
            }
        })
    }

    /**
     * 设置首帧渲染监听器，视频真正显示画面时回调
     */
    fun setOnFirstFrameRenderedListener(listener: () -> Unit) {
        player?.addListener(object : Player.Listener {
            private var firstFrameRendered = false

            override fun onRenderedFirstFrame() {
                if (!firstFrameRendered) {
                    firstFrameRendered = true
                    listener()
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_IDLE || state == Player.STATE_ENDED || state == Player.STATE_BUFFERING) {
                    firstFrameRendered = false
                }
            }
        })
    }

    fun setPlaybackErrorListener(listener: (PlaybackException) -> Unit) {
        player?.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                listener(error)
            }
        })
    }

    fun seekBy(ms: Long) {
        player?.let {
            val target = (it.currentPosition + ms).coerceAtLeast(0)
            it.seekTo(target)
        }
    }

    fun seekTo(ms: Long) {
        player?.seekTo(ms.coerceAtLeast(0))
    }

    fun getCurrentPosition() = player?.currentPosition ?: 0L
    fun getDuration() = player?.duration ?: 0L

    fun setVolume(volume: Float) {
        player?.volume = volume
    }

    fun pause() {
        player?.pause()
    }

    fun resume() {
        player?.playWhenReady = true
    }

    fun isPlaying(): Boolean = player?.isPlaying == true

    fun isEnded(): Boolean = player?.playbackState == Player.STATE_ENDED

    /**
     * 返回播放器当前是否处于播放意图状态。
     * 缓冲期间 isPlaying 会暂时为 false，但此时仍应显示为“播放”而不是“暂停”；
     * 播完（STATE_ENDED）时视为非播放态。
     */
    fun isPlayWhenReady(): Boolean = player?.playWhenReady == true && !isEnded()

    fun release() {
        player?.release()
        player = null
    }
}
