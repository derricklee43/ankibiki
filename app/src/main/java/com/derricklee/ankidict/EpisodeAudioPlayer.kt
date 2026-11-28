package com.derricklee.ankidict

import android.media.MediaPlayer

/**
 * Lightweight single-stream audio player for inline row playback in episode dialog lists
 * ([StremioEpisodeTranscriptActivity] and [SentenceContextActivity]).
 *
 * Plays one cue at a time; tapping the active cue stops it, tapping another cue switches
 * cleanly, and [stop] releases the [MediaPlayer] on lifecycle stop/destroy.
 */
internal class EpisodeAudioPlayer(
    private val onStateChanged: (playingCueId: Long?) -> Unit,
    private val onError: (Throwable) -> Unit = {},
) {
    private var mediaPlayer: MediaPlayer? = null
    var playingCueId: Long? = null
        private set

    fun toggle(cueId: Long, audioFilePath: String) {
        if (playingCueId == cueId) {
            stop()
            return
        }
        stop(notify = false)
        runCatching {
            val fresh = MediaPlayer().apply {
                setDataSource(audioFilePath)
                setOnCompletionListener {
                    stop()
                }
                setOnErrorListener { _, _, _ ->
                    stop()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = fresh
            playingCueId = cueId
            onStateChanged(cueId)
        }.onFailure { err ->
            stop(notify = true)
            onError(err)
        }
    }

    fun stop(notify: Boolean = true) {
        val wasPlaying = playingCueId != null
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        playingCueId = null
        if (notify && wasPlaying) {
            onStateChanged(null)
        }
    }
}
