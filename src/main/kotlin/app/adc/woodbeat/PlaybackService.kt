package app.adc.woodbeat

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Background playback: ExoPlayer + media library session (notification, lock screen, Bluetooth/headset keys,
 * Android Auto browsing).
 */
class PlaybackService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null
    private val io: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onCreate() {
        super.onCreate()
        Engine.loadDsp(this)

        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(Engine.dsp))
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .build()
        }
        val player = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true, // audio focus: pause for calls, duck for other sounds
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.volume = Engine.prefs(this).getFloat("volume", 1f)
        Engine.player = player
        radioPauseStops(player)
        exo = player

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaLibrarySession.Builder(this, player, LibraryCallback())
            .setSessionActivity(open)
            .build()

        val notifications = DefaultMediaNotificationProvider.Builder(this).build()
        notifications.setSmallIcon(R.drawable.ic_notification)
        setMediaNotificationProvider(notifications)

        setUpCast()
    }

    /**
     * Radio: pausing a live stream would resume from stale buffered audio, so a pause on a station acts as Stop;
     * Play then reconnects to the live broadcast. Applies to the app, notification, headset, Bluetooth and car.
     */
    private fun radioPauseStops(player: Player) {
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady || player.playbackState == Player.STATE_IDLE) {
                    return
                }
                if (isRadio(player)) {
                    // Same as the Stop button: back to 0:00 on this station
                    player.stop()
                    player.seekTo(player.currentMediaItemIndex, 0)
                }
            }
        })
    }

    private fun isRadio(player: Player) =
        player.currentMediaItem?.mediaMetadata?.extras?.getBoolean("radio") == true || player.isCurrentMediaItemLive

    // ------------------------------------------------------------ Cast to TV

    private lateinit var exo: ExoPlayer
    private var cast: CastPlayer? = null
    /** Last known TV playlist, in case the TV's queue is already gone when the cast session ends. */
    private var castItems: List<MediaItem> = emptyList()
    private var castIndex = 0

    private fun setUpCast() {
        val ctx = Cast.init(this) ?: return
        val player = CastPlayer(ctx, CastItems(this))
        cast = player
        radioPauseStops(player)
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (p.mediaItemCount > 0) {
                    castItems = List(p.mediaItemCount) { p.getMediaItemAt(it) }
                    castIndex = p.currentMediaItemIndex
                }
            }
        })
        player.setSessionAvailabilityListener(object : SessionAvailabilityListener {
            override fun onCastSessionAvailable() = toTv()
            override fun onCastSessionUnavailable() = toPhone()
        })
        if (player.isCastSessionAvailable) {
            toTv()
        }
    }

    /** Casting started: the playlist, song and position move to the TV; the phone player stops. */
    private fun toTv() {
        val s = session ?: return
        val tv = cast ?: return
        if (s.player === tv) {
            return
        }
        val items = List(exo.mediaItemCount) { exo.getMediaItemAt(it) }
        val index = exo.currentMediaItemIndex
        val position = if (isRadio(exo)) 0 else exo.currentPosition
        val play = exo.playWhenReady && exo.playbackState != Player.STATE_IDLE && exo.playbackState != Player.STATE_ENDED
        val repeat = exo.repeatMode
        exo.stop()
        s.player = tv
        if (items.isNotEmpty()) {
            tv.setMediaItems(items, index, position)
            tv.repeatMode = repeat
            tv.playWhenReady = play
            tv.prepare()
        }
    }

    /** Casting ended: the playlist comes back to the phone at the same song and spot, paused. */
    private fun toPhone() {
        val s = session ?: return
        val tv = cast ?: return
        if (s.player !== tv) {
            return
        }
        val items = if (tv.mediaItemCount > 0) List(tv.mediaItemCount) { tv.getMediaItemAt(it) } else castItems
        val index = (if (tv.mediaItemCount > 0) tv.currentMediaItemIndex else castIndex).coerceIn(0, maxOf(items.size - 1, 0))
        val radio = items.getOrNull(index)?.mediaMetadata?.extras?.getBoolean("radio") == true
        val position = if (radio || tv.mediaItemCount == 0) 0 else tv.currentPosition
        s.player = exo
        LocalServer.stop()
        castItems = emptyList()
        if (items.isNotEmpty()) {
            exo.setMediaItems(items.map { Engine.resolve(it) }, index, position)
            exo.playWhenReady = false
            if (!radio) {
                exo.prepare()
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        cast?.setSessionAvailabilityListener(null)
        cast?.release()
        cast = null
        LocalServer.stop()
        session?.release()
        exo.release()
        session = null
        Engine.player = null
        io.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------ Android Auto browse tree

    /**
     * Tree: Radio, Playlists, Folders, Albums, Artists, All Songs. Every song list starts with a "Play all" row;
     * tapping a song plays only that song (same as the app).
     */
    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Woodbeat"), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = background {
            val all = children(parentId)
            val from = (page.toLong() * pageSize).coerceAtMost(all.size.toLong()).toInt()
            val to = (from.toLong() + pageSize).coerceAtMost(all.size.toLong()).toInt()
            LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, to)), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = background {
            val t = lookup(mediaId)
            if (t != null) {
                LibraryResult.ofItem(playable(t), null)
            } else {
                LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
            }
        }

        /** Items from the app arrive complete; items from the car carry only a media id. "Play all" expands. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = background {
            val out = ArrayList<MediaItem>()
            for (item in mediaItems) {
                val id = item.mediaId
                when {
                    id.startsWith(ALL) -> out += tracksOf(id.removePrefix(ALL)).map { it.toItem() }
                    item.localConfiguration != null || item.requestMetadata.mediaUri != null -> out += Engine.resolve(item)
                    else -> out += lookup(id)?.toItem() ?: Engine.resolve(item)
                }
            }
            out
        }
    }

    private fun <T> background(work: () -> T): ListenableFuture<T> = Futures.submit(Callable { work() }, io)

    private fun songs(): List<Track> {
        if (Library.songs.isEmpty()) {
            runCatching { Library.scan(this) }
        }
        return Library.songs
    }

    private fun children(parentId: String): List<MediaItem> = when {
        parentId == ROOT -> listOf(
            folder(RADIO, "Radio"),
            folder(PLAYLISTS, "Playlists"),
            folder(FOLDERS, "Folders"),
            folder(ALBUMS, "Albums"),
            folder(ARTISTS, "Artists"),
            folder(SONGS, "All Songs"),
        )
        parentId == RADIO -> Radio.stations(this).map { playable(it) }
        parentId == PLAYLISTS -> Library.playlistNames(this).map { folder("$PLAYLIST$it", it) }
        parentId == FOLDERS -> groups("folder").map { folder("$FOLDER$it", it) }
        parentId == ALBUMS -> groups("album").map { folder("$ALBUM$it", it) }
        parentId == ARTISTS -> groups("artist").map { folder("$ARTIST$it", it) }
        else -> {
            val tracks = tracksOf(parentId)
            if (tracks.isEmpty()) {
                emptyList()
            } else {
                listOf(playAll(parentId, tracks.size)) + tracks.map { playable(it) }
            }
        }
    }

    private fun key(kind: String, t: Track): String {
        val value = when (kind) {
            "album" -> t.album
            "artist" -> t.artist
            else -> t.folder
        }
        return value.ifBlank { "Unknown" }
    }

    private fun groups(kind: String): List<String> =
        songs().map { key(kind, it) }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    /** Songs of a song-list node, in the same order the app's library shows them. */
    private fun tracksOf(id: String): List<Track> = when {
        id == SONGS -> songs()
        id.startsWith(PLAYLIST) -> Library.loadPlaylist(this, id.removePrefix(PLAYLIST))
        id.startsWith(ALBUM) -> songs().filter { key("album", it) == id.removePrefix(ALBUM) }
        id.startsWith(ARTIST) -> songs().filter { key("artist", it) == id.removePrefix(ARTIST) }.sortedBy { it.title.lowercase() }
        id.startsWith(FOLDER) -> songs().filter { key("folder", it) == id.removePrefix(FOLDER) }.sortedBy { it.title.lowercase() }
        else -> emptyList()
    }

    private fun lookup(uri: String): Track? =
        songs().firstOrNull { it.uri == uri } ?: Radio.stations(this).firstOrNull { it.uri == uri }

    private fun folder(id: String, title: String): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            .build()
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta).build()
    }

    private fun playAll(parentId: String, n: Int): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle("Play all")
            .setSubtitle(if (n == 1) "1 song" else "$n songs")
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
            .build()
        return MediaItem.Builder().setMediaId(ALL + parentId).setMediaMetadata(meta).build()
    }

    private fun playable(t: Track): MediaItem {
        val item = t.toItem()
        val meta = item.mediaMetadata.buildUpon()
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(if (t.radio) MediaMetadata.MEDIA_TYPE_RADIO_STATION else MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        return item.buildUpon().setMediaMetadata(meta).build()
    }

    private companion object {
        const val ROOT = "wb:root"
        const val RADIO = "wb:radio"
        const val PLAYLISTS = "wb:playlists"
        const val FOLDERS = "wb:folders"
        const val ALBUMS = "wb:albums"
        const val ARTISTS = "wb:artists"
        const val SONGS = "wb:songs"
        const val PLAYLIST = "wb:playlist/"
        const val FOLDER = "wb:folder/"
        const val ALBUM = "wb:album/"
        const val ARTIST = "wb:artist/"
        const val ALL = "wb:all|"
    }
}
