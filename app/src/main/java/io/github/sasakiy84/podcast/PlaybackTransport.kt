package io.github.sasakiy84.podcast

import androidx.media3.common.Player

/** Seeking also works for restored, unprepared media, without starting playback. */
fun seekPlayback(player: Player, positionMs: Long): Unit {
    val duration = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
    val wasPlaying = player.playWhenReady && player.playbackState != Player.STATE_ENDED
    player.playWhenReady = wasPlaying
    player.seekTo(positionMs.coerceIn(0, duration))
    if (player.playbackState == Player.STATE_IDLE) player.prepare()
}

fun playbackStart(episode: Episode, progress: ListeningProgress, options: PodcastOptions): Long {
    return progress.resumePositionMs ?: (options.skipStartSeconds * 1000L).coerceAtMost((episode.durationMs - 1000).coerceAtLeast(0).takeIf { episode.durationMs > 0 } ?: Long.MAX_VALUE)
}

private val ListeningProgress.resumePositionMs: Long?
    get() = positionMs.takeIf { it > 0 && !completed }

/** Automatic skips are a playback policy, independent of the screen or media controller. */
class PlaybackSkipController(
    private val player: Player,
    private val settings: PlaybackPreferences,
    private val progressFor: (String) -> ListeningProgress = { ListeningProgress() },
) : Player.Listener {
    private var pendingStartReason: Int? = null
    init { player.addListener(this) }
    override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int): Unit { pendingStartReason = reason; applyStart() }
    override fun onPlaybackStateChanged(playbackState: Int): Unit { if (playbackState == Player.STATE_READY) applyStart() }
    private fun applyStart(): Unit {
        val reason = pendingStartReason ?: return
        val item = player.currentMediaItem ?: return
        if (player.playbackState == Player.STATE_IDLE) return
        pendingStartReason = null
        val duration = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            val resume = progressFor(item.mediaId).resumePositionMs?.takeIf { it < duration }
            if (resume != null) {
                player.seekTo(resume)
                return
            }
        }
        val extras = item.mediaMetadata.extras
        val feed = extras?.getString("feed_url") ?: return
        if (!extras.getBoolean("apply_start_skip", true)) return
        val start = (settings.options(feed).skipStartSeconds * 1000L).coerceAtMost((duration - 1000).coerceAtLeast(0))
        val position = player.currentPosition
        // Automatic transitions can be delivered after playback has advanced past zero.
        // Keep positive resume/seek positions intact for explicitly selected items.
        if (start > 0 && (position == 0L || (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && position < start))) player.seekTo(start)
    }
    fun endReached(): Boolean {
        if (!player.isPlaying) return false
        val feed = player.currentMediaItem?.mediaMetadata?.extras?.getString("feed_url") ?: return false
        val end = settings.options(feed).skipEndSeconds * 1000L
        return end > 0 && player.duration > end && player.currentPosition >= player.duration - end
    }
    fun close(): Unit { player.removeListener(this) }
}

/** Advance before publishing completion, so queue synchronization cannot advance twice. */
internal suspend fun finishSkippedEpisode(
    player: Player,
    continueQueue: Boolean = false,
    progressFor: (String) -> ListeningProgress = { ListeningProgress() },
    complete: suspend (String, Long) -> Unit,
): Unit {
    val id = player.currentMediaItem?.mediaId ?: return
    val duration = player.duration
    // Preserve the queue's playback request for fallback; standalone playback stops.
    if (player.hasNextMediaItem()) {
        val nextIndex = player.nextMediaItemIndex
        val resume = progressFor(player.getMediaItemAt(nextIndex).mediaId).resumePositionMs
        if (resume != null) player.seekTo(nextIndex, resume) else player.seekToNextMediaItem()
    } else {
        if (!continueQueue) player.pause()
        player.seekTo(duration)
    }
    complete(id, duration)
}
