package app.adc.woodbeat

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.cast.MediaItemConverter
import androidx.media3.common.MediaItem
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private const val RECEIVER = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

/**
 * Cast to TV with Google's Default Media Receiver: nothing to install or host on the TV side. The TV fetches each
 * song itself: stations and DLNA songs by their own link, songs on the phone from [LocalServer].
 */
object Cast {

    private var context: CastContext? = null

    /** Cast framework, or null where Google Play services are missing (casting is then not offered). */
    fun init(ctx: Context): CastContext? {
        if (context == null) {
            @Suppress("DEPRECATION")
            context = runCatching { CastContext.getSharedInstance(ctx.applicationContext) }.getOrNull()
        }
        return context
    }

    val available: Boolean get() = context != null

    /** The TV's name while a cast session is connected, else null. */
    fun deviceName(): String? {
        val s = context?.sessionManager?.currentCastSession ?: return null
        if (!s.isConnected) return null
        return s.castDevice?.friendlyName?.ifBlank { null } ?: "TV"
    }

    fun stop() {
        context?.sessionManager?.endCurrentSession(true)
    }

    val selector: MediaRouteSelector by lazy {
        MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(RECEIVER)).build()
    }

    fun tvs(router: MediaRouter): List<MediaRouter.RouteInfo> =
        router.routes.filter { !it.isDefault && !it.isBluetooth && it.isEnabled && it.matchesSelector(selector) }
}

/** Cast framework options (read by the framework from the manifest). Woodbeat's own session drives notifications. */
class WoodCastOptions : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions {
        val media = CastMediaOptions.Builder()
            .setMediaSessionEnabled(false)
            .setNotificationOptions(null)
            .build()
        return CastOptions.Builder()
            .setReceiverApplicationId(RECEIVER)
            .setCastMediaOptions(media)
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Playlist items ⇄ Cast queue items. The TV gets a link it can fetch; Woodbeat keeps the original item (local URI,
 * all its metadata) so the playlist looks the same while casting and goes back to the phone unchanged.
 */
class CastItems(private val ctx: Context) : MediaItemConverter {

    private val origin = ConcurrentHashMap<String, MediaItem>()

    override fun toMediaQueueItem(item: MediaItem): MediaQueueItem {
        val uri = item.localConfiguration?.uri ?: item.requestMetadata.mediaUri ?: Uri.parse(item.mediaId)
        val m = item.mediaMetadata
        val x = m.extras
        val radio = x?.getBoolean("radio") == true
        val meta = com.google.android.gms.cast.MediaMetadata(com.google.android.gms.cast.MediaMetadata.MEDIA_TYPE_MUSIC_TRACK)
        val title = (if (radio) m.station ?: m.title else m.title)?.toString() ?: uri.lastPathSegment ?: "Woodbeat"
        meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE, title)
        m.artist?.let { meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_ARTIST, it.toString()) }
        m.albumTitle?.let { meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_ALBUM_TITLE, it.toString()) }
        val info = MediaInfo.Builder(LocalServer.urlFor(ctx, uri))
            .setContentType(mimeOf(uri))
            .setStreamType(if (radio) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setMetadata(meta)
            .setCustomData(JSONObject().put("id", item.mediaId))
        val dur = x?.getLong("dur") ?: 0
        if (!radio && dur > 0) {
            info.setStreamDuration(dur)
        }
        origin[item.mediaId] = item
        return MediaQueueItem.Builder(info.build()).build()
    }

    override fun toMediaItem(item: MediaQueueItem): MediaItem {
        val info = item.media
        val id = info?.customData?.optString("id")?.ifBlank { null } ?: info?.contentId ?: ""
        origin[id]?.let { return it }
        val title = info?.metadata?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE) ?: id
        return Track(id, title).toItem()
    }

    private fun mimeOf(uri: Uri): String {
        if (uri.scheme == "content") {
            ctx.contentResolver.getType(uri)?.let { return it }
        }
        val path = (uri.lastPathSegment ?: uri.toString()).lowercase().substringBefore('?')
        return when (path.substringAfterLast('.', "")) {
            "m3u8" -> "application/x-mpegurl"
            "aac" -> "audio/aac"
            "m4a", "mp4" -> "audio/mp4"
            "ogg", "oga", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            else -> "audio/mpeg"
        }
    }
}

/**
 * Tiny HTTP server for the TV: serves the phone's own songs (content:// and file:// URIs) on the Wi-Fi address,
 * with byte ranges so the TV can seek. Only registered songs, under a random token; runs only while casting.
 */
object LocalServer {

    private var socket: ServerSocket? = null
    private val token = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
    private val files = ConcurrentHashMap<String, Uri>()
    private val ids = ConcurrentHashMap<String, String>()
    private lateinit var app: Context

    /** A link the TV can fetch: web links as they are, the phone's own files through this server. */
    @Synchronized
    fun urlFor(ctx: Context, uri: Uri): String {
        if (uri.scheme == "http" || uri.scheme == "https") {
            return uri.toString()
        }
        app = ctx.applicationContext
        val ip = wifiAddress(app) ?: return uri.toString()
        val s = socket ?: start() ?: return uri.toString()
        val id = ids.getOrPut(uri.toString()) { (ids.size + 1).toString() }
        files[id] = uri
        return "http://$ip:${s.localPort}/$token/$id"
    }

    @Synchronized
    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun start(): ServerSocket? {
        val s = runCatching { ServerSocket(0) }.getOrNull() ?: return null
        socket = s
        thread(name = "wb-cast-http", isDaemon = true) {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(name = "wb-cast-conn", isDaemon = true) {
                    runCatching { c.use { serve(it) } }
                }
            }
        }
        return s
    }

    private fun wifiAddress(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks.filter {
            val caps = cm.getNetworkCapabilities(it)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        }
        return nets.firstNotNullOfOrNull { n ->
            cm.getLinkProperties(n)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        }?.hostAddress
    }

    private fun serve(c: Socket) {
        c.soTimeout = 30_000
        val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.ISO_8859_1))
        val request = reader.readLine() ?: return
        var range: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) {
                break
            }
            if (line.startsWith("range:", ignoreCase = true)) {
                range = line.substringAfter(':').trim()
            }
        }
        val parts = request.split(' ')
        val method = parts.getOrNull(0) ?: ""
        val path = parts.getOrNull(1)?.trim('/')?.split('/') ?: emptyList()
        val out = c.getOutputStream()
        val uri = if (path.size == 2 && path[0] == token) files[path[1]] else null
        if ((method != "GET" && method != "HEAD") || uri == null) {
            head(out, "404 Not Found", "text/plain", 0, null)
            return
        }
        val total = sizeOf(uri)
        val type = (if (uri.scheme == "content") app.contentResolver.getType(uri) else null) ?: "audio/mpeg"
        var from = 0L
        var to = total - 1
        val partial = range != null && total > 0 && range.startsWith("bytes=")
        if (partial) {
            val spec = range!!.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-').trim()
            val b = spec.substringAfter('-', "").trim()
            if (a.isEmpty()) {
                from = (total - (b.toLongOrNull() ?: 0)).coerceAtLeast(0)
            } else {
                from = a.toLongOrNull() ?: 0
                b.toLongOrNull()?.let { to = minOf(it, total - 1) }
            }
            if (from >= total) {
                head(out, "416 Range Not Satisfiable", type, 0, "bytes */$total")
                return
            }
        }
        val length = if (total > 0) to - from + 1 else -1
        head(
            out,
            if (partial) "206 Partial Content" else "200 OK",
            type,
            length,
            if (partial) "bytes $from-$to/$total" else null,
        )
        if (method == "HEAD") {
            return
        }
        open(uri).use { input ->
            if (input is FileInputStream) {
                input.channel.position(from)
            } else {
                var skip = from
                while (skip > 0) {
                    val n = input.skip(skip)
                    if (n <= 0) {
                        break
                    }
                    skip -= n
                }
            }
            val buf = ByteArray(64 * 1024)
            var left = if (length >= 0) length else Long.MAX_VALUE
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) {
                    break
                }
                out.write(buf, 0, n)
                left -= n
            }
            out.flush()
        }
    }

    private fun head(out: OutputStream, status: String, type: String, length: Long, contentRange: String?) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(type).append("\r\n")
        if (length >= 0) {
            sb.append("Content-Length: ").append(length).append("\r\n")
        }
        contentRange?.let { sb.append("Content-Range: ").append(it).append("\r\n") }
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun sizeOf(uri: Uri): Long {
        if (uri.scheme == "file") {
            return File(uri.path ?: "").length()
        }
        return runCatching {
            app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0) afd.length else afd.parcelFileDescriptor.statSize
            }
        }.getOrNull() ?: -1
    }

    private fun open(uri: Uri): InputStream =
        if (uri.scheme == "file") {
            FileInputStream(File(uri.path ?: ""))
        } else {
            app.contentResolver.openAssetFileDescriptor(uri, "r")!!.createInputStream()
        }
}

// ------------------------------------------------------------ ⋮ → Cast to TV… / Stop casting

/** Wooden list of the TVs on this Wi-Fi; picking one starts casting (the service moves the playlist over). */
fun MainActivity.castToTv() {
    if (!onLocalNetwork()) {
        toast("Connect to Wi-Fi to cast to a TV")
        return
    }
    val router = MediaRouter.getInstance(this)
    val scan = object : MediaRouter.Callback() {}
    router.addCallback(Cast.selector, scan, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
    val handler = Handler(Looper.getMainLooper())
    val started = android.os.SystemClock.uptimeMillis()
    val stopScan = Runnable { router.removeCallback(scan) }
    val show = { tvs: List<MediaRouter.RouteInfo> ->
        if (tvs.isEmpty()) {
            router.removeCallback(scan)
            toast("No TV found on this Wi-Fi")
        } else {
            // Keep searching while the list is open: once the search stops, Android drops the TVs and ignores a pick.
            handler.postDelayed(stopScan, 60_000)
            woodMenu(null, tvs.map { it.name }, "Cast to TV") { name ->
                val tv = Cast.tvs(router).firstOrNull { it.name == name } ?: tvs.firstOrNull { it.name == name }
                if (tv == null) {
                    toast("$name is no longer on this Wi-Fi")
                } else {
                    toast("Connecting to $name…")
                    router.selectRoute(tv)
                }
                handler.removeCallbacks(stopScan)
                handler.postDelayed(stopScan, 15_000) // until the connection is set up
            }
        }
    }
    val now = Cast.tvs(router)
    if (now.isNotEmpty()) {
        show(now)
        return
    }
    // Nothing found yet: look for up to 5 s behind the hourglass, stop as soon as a TV turns up.
    busy.show("Looking for TVs…")
    handler.post(object : Runnable {
        override fun run() {
            val tvs = Cast.tvs(router)
            if (tvs.isNotEmpty() || android.os.SystemClock.uptimeMillis() - started > 5000) {
                busy.hide()
                show(tvs)
            } else {
                handler.postDelayed(this, 300)
            }
        }
    })
}

/** Toasts for the cast connection (registered while the app is on screen). */
class CastToasts(private val a: MainActivity) : SessionManagerListener<CastSession> {
    override fun onSessionStarted(session: CastSession, sessionId: String) {
        a.toast("Casting to ${Cast.deviceName() ?: "TV"}")
    }

    override fun onSessionStartFailed(session: CastSession, error: Int) {
        a.toast("Couldn't connect to the TV")
    }

    override fun onSessionEnded(session: CastSession, error: Int) {
        a.toast("Stopped casting")
    }

    override fun onSessionStarting(session: CastSession) {}
    override fun onSessionEnding(session: CastSession) {}
    override fun onSessionResuming(session: CastSession, sessionId: String) {}
    override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {}
    override fun onSessionResumeFailed(session: CastSession, error: Int) {}
    override fun onSessionSuspended(session: CastSession, reason: Int) {}
}
