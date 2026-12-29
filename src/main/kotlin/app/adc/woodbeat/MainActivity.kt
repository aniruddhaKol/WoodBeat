package app.adc.woodbeat

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONArray
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_FILES = 2
        private const val REQ_FOLDER = 3
    }

    var controller: MediaController? = null
        private set
    private var future: ListenableFuture<MediaController>? = null
    val queue = ArrayList<Track>()
    val io = Executors.newSingleThreadExecutor()
    /** Hourglass lightbox (same as PriKosh) for screen-blocking work: searching, reading folders, opening streams. */
    val busy by lazy { Busy(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val pending = ArrayList<Uri>()

    lateinit var playerPage: PlayerPage
    lateinit var eqPage: EqPage
    lateinit var libraryPage: LibraryPage
    private var pager: ViewPager2? = null
    private val tabs = ArrayList<Plaque>()
    private var firstTab = 0 // 0 on phones (Player is a tab), 1 on tablets (Player always shown)
    private lateinit var strip: View
    private lateinit var stripTitle: android.widget.TextView
    private lateinit var stripPlay: WoodButton

    private val tick = object : Runnable {
        override fun run() {
            playerPage.tick()
            updateStrip()
            handler.postDelayed(this, 200)
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        Engine.loadDsp(this) // saved EQ/balance before the sliders are built
        LcdColours.apply(this) // saved display colour before the LCD pieces are built
        playerPage = PlayerPage(this)
        eqPage = EqPage(this)
        libraryPage = LibraryPage(this)
        // App area only: the system bars stay plain black (window background), the wood starts below/above them.
        val outer = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        outer.addView(buildShell(), FrameLayout.LayoutParams(MATCH, MATCH))
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        setContentView(outer)
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback as android.window.OnBackInvokedCallback,
        )
        askPermissions()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        future = f
        f.addListener({
            val c = runCatching { f.get() }.getOrNull() ?: return@addListener
            controller = c
            c.addListener(listener)
            if (c.mediaItemCount == 0) restoreQueue(c)
            rebuildQueue()
            playerPage.onConnected()
            flushPending()
        }, ContextCompat.getMainExecutor(this))
        handler.post(tick)
        // Cast: look for TVs quietly while the app is open, so "Cast to TV…" can list them straight away.
        Cast.init(this)?.let { ctx ->
            ctx.sessionManager.addSessionManagerListener(castToasts, com.google.android.gms.cast.framework.CastSession::class.java)
            androidx.mediarouter.media.MediaRouter.getInstance(this)
                .addCallback(Cast.selector, castScan, androidx.mediarouter.media.MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        }
    }

    private val castToasts by lazy { CastToasts(this) }
    private val castScan = object : androidx.mediarouter.media.MediaRouter.Callback() {}

    override fun onStop() {
        if (Cast.available) {
            Cast.init(this)?.sessionManager?.removeSessionManagerListener(castToasts, com.google.android.gms.cast.framework.CastSession::class.java)
            androidx.mediarouter.media.MediaRouter.getInstance(this).removeCallback(castScan)
        }
        saveQueue()
        handler.removeCallbacks(tick)
        controller?.removeListener(listener)
        future?.let { MediaController.releaseFuture(it) }
        controller = null
        future = null
        super.onStop()
    }

    /**
     * Back: inside a Library sub-screen → one level up; on Equalizer / Library → Player tab; on Player → exit.
     * (Music keeps playing in the background service after exit.)
     */
    private fun handleBack() {
        if (libraryPage.back()) return
        val p = pager
        if (p != null && firstTab == 0 && p.currentItem != 0) { p.currentItem = 0; return }
        if (p != null && firstTab == 1 && p.currentItem != 0) { p.currentItem = 0; return }
        finish()
    }

    // Android 13+ (and always for apps targeting Android 16) delivers Back through this callback, not onBackPressed.
    private val backCallback: Any? = if (Build.VERSION.SDK_INT >= 33)
        android.window.OnBackInvokedCallback { handleBack() } else null

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = handleBack()

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) { rebuildQueue(); saveQueue() }
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                player.currentMediaItem?.mediaMetadata?.genre?.let { eqPage.autoLoad(it.toString()) }
            }
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || player.isPlaying) lastError = null
            if (player.isPlaying) relocated.clear()
            playerPage.refreshState()
            updateStrip()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            val causes = generateSequence<Throwable>(error) { it.cause }.toList()
            val net = causes.any {
                it is java.net.UnknownHostException || it is java.net.SocketTimeoutException ||
                    it is java.net.ConnectException || it is java.net.NoRouteToHostException
            }
            lastError = if (net) "NO CONNECTION" else "CAN'T PLAY THIS"
            val track = queue.getOrNull(controller?.currentMediaItemIndex ?: -1)
            if (track != null && isDlna(track)) {
                // A song from a DLNA server: the server was switched off, left the Wi-Fi, or stopped sharing it.
                // Playback stops here (as for any failed song); Play tries again once the server is back.
                val status = causes.filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()?.responseCode
                val server = track.folder.ifBlank { "the DLNA server" }
                if (net && status == null && relocate(track)) {
                    return // looking for the server at a new address; it says what happened when done
                }
                toast(when {
                    status == 404 -> "\"${track.title}\" is no longer shared on $server"
                    status == 503 -> "$server: storage drive not available. Press Play to retry."
                    net || status != null -> "Can't reach $server. Press Play to try again when it is back."
                    else -> "Can't play \"${track.title}\": ${error.errorCodeName}"
                })
                if (status == 404) lastError = "NOT SHARED"
                if (status == 503) lastError = "NO STORAGE"
                return
            }
            toast(if (net) "No internet connection — can't reach the stream" else "Can't play: ${error.errorCodeName}")
        }
    }

    /** Server addresses already searched for after a failure (one search each until a song plays again). */
    private val relocated = HashSet<String>()

    /**
     * A DLNA server that can't be reached may only have moved (the computer got a new address on this or another
     * network). Looks for a server of the same name; if it answers at a new address, every playlist entry and saved
     * playlist pointing at the old address is updated and the song plays again. Returns false (nothing to try) when
     * this address was already searched for.
     */
    private fun relocate(track: Track): Boolean {
        val old = origin(track.uri) ?: return false
        if (!relocated.add(old)) return false
        val name = track.folder
        io.execute {
            val found = Dlna.discover(this).firstOrNull { it.name == name }?.let { origin(it.location) }
            runOnUiThread {
                val c = controller
                if (found == null || found == old || c == null) {
                    toast("Can't reach ${name.ifBlank { "the DLNA server" }}. Press Play to try again when it is back.")
                    return@runOnUiThread
                }
                val moved = { t: Track -> if (isDlna(t) && t.uri.startsWith("$old/")) t.copy(uri = found + t.uri.removePrefix(old)) else t }
                // The same song may already be in the playlist at the new address: keep one of each.
                val current = queue.getOrNull(c.currentMediaItemIndex)?.let(moved)?.uri
                val list = queue.map(moved).distinctBy { it.uri }
                val index = list.indexOfFirst { it.uri == current }.coerceAtLeast(0)
                c.setMediaItems(list.map { it.toItem() }, index, 0)
                c.prepare()
                c.play()
                lastError = null
                relocated.clear()
                io.execute {
                    for (pl in Library.playlistNames(this)) {
                        val tracks = Library.loadPlaylist(this, pl)
                        val fixed = tracks.map(moved).distinctBy { it.uri }
                        if (fixed != tracks) Library.savePlaylist(this, pl, fixed)
                    }
                }
                toast("Found ${name.ifBlank { "the DLNA server" }} at its new address")
            }
        }
        return true
    }

    /** scheme://host:port of a link, or null. */
    private fun origin(url: String): String? = runCatching {
        val u = java.net.URL(url)
        "${u.protocol}://${u.host}${if (u.port >= 0) ":${u.port}" else ""}"
    }.getOrNull()

    /** Last playback error, shown on the LCD until something plays again. */
    var lastError: String? = null

    // ------------------------------------------------------------ shell

    private fun buildShell(): View {
        val root = vbox()
        root.background = Skin.wood(this)

        // Logo bar with overflow menu
        val logoBar = FrameLayout(this)
        val logo = ImageView(this).apply {
            setImageBitmap(Skin.bmp(this@MainActivity, R.drawable.logo))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Woodbeat"
        }
        // Header row: the trimmed logo fills 96 % of its height (2 % gap top and bottom).
        val rowH = dpi(42f)
        val moreW = dpi(36f)
        logoBar.addView(logo, FrameLayout.LayoutParams(MATCH, (rowH * 0.96f).toInt(), Gravity.CENTER_VERTICAL))
        val more = ImageView(this).apply {
            setImageBitmap(Skin.bmp(this@MainActivity, R.drawable.glyph_overflow))
            setPadding(dpi(6f), dpi(7f), dpi(4f), dpi(7f))
            setOnClickListener { overflow(it) }
        }
        logoBar.addView(more, FrameLayout.LayoutParams(moreW, rowH, Gravity.END or Gravity.CENTER_VERTICAL))
        root.addView(logoBar, lp(MATCH, rowH))

        val cfg = resources.configuration
        val twoPane = cfg.smallestScreenWidthDp >= 600 && cfg.screenWidthDp >= 720
        val pages: List<View>
        val names: List<String>
        if (twoPane) {
            firstTab = 1
            pages = listOf(eqPage.view, libraryPage.view)
            names = listOf("EQUALIZER", "LIBRARY")
        } else {
            pages = listOf(playerPage.view, eqPage.view, libraryPage.view)
            names = listOf("PLAYER", "EQUALIZER", "LIBRARY")
        }

        val tabRow = hbox()
        names.forEachIndexed { i, n ->
            val t = Plaque(this, n, 12f).apply {
                toggle = true
                lit = i == 0
                setOnClickListener {
                    // The LIBRARY tab always opens the library's home, however deep it was (swiping keeps the place).
                    if (pages[i] === libraryPage.view) libraryPage.home()
                    pager?.currentItem = i
                }
            }
            tabs += t
            tabRow.addView(t, lp(0, dpi(36f), 1f).margins(this, 3f, 0f, 3f, 0f))
        }

        val vp = ViewPager2(this).apply {
            offscreenPageLimit = pages.size
            adapter = PageAdapter(pages)
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    tabs.forEachIndexed { i, t -> t.lit = i == position }
                    updateStrip()
                    if (firstTab == 0 && position == 0) playerPage.revealCurrent()   // back on Player: show what's playing
                }
            })
        }
        pager = vp

        val right = vbox().apply {
            addView(tabRow, lp(MATCH, WRAP).margins(this@MainActivity, 8f, 2f, 8f, 8f))
            addView(vp, lp(MATCH, 0, 1f))
        }
        if (twoPane) {
            val row = hbox(Gravity.TOP)
            row.addView(playerPage.view, lp(0, MATCH, 1f))
            row.addView(right, lp(0, MATCH, 1f))
            root.addView(row, lp(MATCH, 0, 1f))
        } else {
            root.addView(right, lp(MATCH, 0, 1f))
        }

        strip = buildStrip()
        // 1.5 dp above + the panel's own shadow = the 6 dp below (measured equal on screen)
        root.addView(strip, lp(MATCH, WRAP).margins(this, 8f, 1.5f, 8f, 6f))
        updateStrip()
        return root
    }

    private class PageAdapter(val pages: List<View>) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = pages.size
        override fun getItemViewType(position: Int) = position
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = pages[viewType]
            (v.parent as? ViewGroup)?.removeView(v)
            v.layoutParams = RecyclerView.LayoutParams(MATCH, MATCH)
            return object : RecyclerView.ViewHolder(v) {}
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
    }

    /** Slim now-playing bar shown on the EQ / Library pages. */
    private fun buildStrip(): View {
        val row = hbox()
        // Single dark LCD strip holding the title and the three buttons.
        stripTitle = text(14f, Colors.LCD, mono = true).lcdSize(14f).apply {
            ellipsize = TextUtils.TruncateAt.MARQUEE; marqueeRepeatLimit = -1; isSelected = true
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(stripTitle, lp(0, dpi(34f), 1f).margins(this, 4f, 0f, 6f, 0f))
        val prev = WoodButton(this, R.drawable.glyph_previous).apply { setOnClickListener { controller?.seekToPreviousMediaItem() } }
        stripPlay = WoodButton(this, R.drawable.glyph_play).apply { setOnClickListener { playPause() } }
        val next = WoodButton(this, R.drawable.glyph_next).apply { setOnClickListener { controller?.seekToNextMediaItem() } }
        // Buttons sized to sit inside the copper rim (the frame's rim is ~12 dp, so pad 12 dp all round)
        for (b in listOf(prev, stripPlay, next)) row.addView(b, lp(dpi(34f), dpi(34f)).margins(this, 3f, 0f, 3f, 0f))
        return framed(row, raised = false, padDp = 12f)
    }

    private fun updateStrip() {
        val p = pager ?: return
        strip.visibility = if (firstTab == 0 && p.currentItem != 0) View.VISIBLE else View.GONE
        val c = controller
        val i = c?.currentMediaItemIndex ?: -1
        val t = queue.getOrNull(i)
        val label = if (t == null) "Woodbeat" else "${i + 1}. ${playerPage.nowTitle(t)}"
        if (stripTitle.text.toString() != label) stripTitle.text = label
        stripTitle.setTextColor(Colors.LCD)
        stripPlay.setGlyph(if (c?.isPlaying == true) R.drawable.glyph_pause else R.drawable.glyph_play)
    }

    /** After the display colour changes: redraw every LCD piece and re-colour texts. */
    fun recolour() {
        fun redraw(v: View) {
            v.invalidate()
            if (v is ViewGroup) for (i in 0 until v.childCount) redraw(v.getChildAt(i))
        }
        playerPage.refreshList()
        playerPage.tick()
        updateStrip()
        redraw(window.decorView)
        for (p in listOf(playerPage.view, eqPage.view, libraryPage.view)) redraw(p)
    }

    fun showPage(tab: Int) {
        pager?.currentItem = (tab - firstTab).coerceAtLeast(0)
    }

    val isTwoPane get() = firstTab == 1

    private fun overflow(anchor: View) {
        // About + splash screen come later.
        val items = ArrayList(listOf("Play URL…", "Rescan library"))
        if (Cast.init(this) != null) {
            items += if (Cast.deviceName() != null) "Stop casting" else "Cast to TV…"
        }
        items += "Settings…"
        woodMenu(anchor, items) {
            when (it) {
                "Play URL…" -> askUrl(playNow = true)
                "Cast to TV…" -> castToTv()
                "Stop casting" -> Cast.stop()
                "Settings…" -> showSettings()
                else -> libraryPage.reload(showBusy = true)
            }
        }
    }

    // ------------------------------------------------------------ permissions + pickers

    fun hasAudioPermission(): Boolean {
        val p = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    }

    fun askPermissions() {
        val want = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            want += Manifest.permission.READ_MEDIA_AUDIO
            want += Manifest.permission.POST_NOTIFICATIONS
        } else {
            want += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS) else libraryPage.reload()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) libraryPage.reload()
    }

    fun pickFiles() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }, REQ_FILES)
    }

    fun pickFolder() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        when (requestCode) {
            REQ_FILES -> {
                val uris = ArrayList<Uri>()
                data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris += cd.getItemAt(i).uri }
                data.data?.let { if (uris.isEmpty()) uris += it }
                uris.forEach { runCatching { contentResolver.takePersistableUriPermission(it, flags) } }
                addUris(uris, play = false)
            }
            REQ_FOLDER -> {
                val tree = data.data ?: return
                runCatching { contentResolver.takePersistableUriPermission(tree, flags) }
                busy.show("Reading folder…")
                io.execute {
                    val uris = runCatching { Library.audioInTree(this, tree) }.getOrDefault(emptyList())
                    runOnUiThread {
                        busy.hide()
                        if (uris.isEmpty()) toast("No audio files in that folder") else addUris(uris, play = false)
                    }
                }
            }
        }
    }

    private fun addUris(uris: List<Uri>, play: Boolean) {
        if (uris.isEmpty()) return
        busy.show(if (uris.size == 1) "Reading file…" else "Reading ${uris.size} files…")
        io.execute {
            val tracks = uris.map { Library.describe(this, it) }
            runOnUiThread { busy.hide(); if (play) playTracks(tracks) else enqueue(tracks) }
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        intent.action = null
        pending += uri
        flushPending()
    }

    private fun flushPending() {
        if (controller == null || pending.isEmpty()) return
        val list = ArrayList(pending)
        pending.clear()
        io.execute {
            val tracks = list.map { Library.describe(this, it) }
            runOnUiThread {
                enqueue(tracks) { playAt(it) }
            }
        }
    }

    fun askUrl(playNow: Boolean) {
        askText("Play URL", hint = "http://… stream, .pls or .m3u", url = true) { url ->
            busy.show("Opening stream…")
            io.execute {
                val stream = Radio.unwrap(url)
                val t = Track(stream, url.substringAfter("://").substringBefore('/'), radio = true)
                runOnUiThread {
                    busy.hide()
                    enqueue(listOf(t)) { if (playNow) playAt(it) }
                }
            }
        }
    }

    // ------------------------------------------------------------ queue

    fun rebuildQueue() {
        val c = controller ?: return
        queue.clear()
        for (i in 0 until c.mediaItemCount) queue += Track.fromItem(c.getMediaItemAt(i))
        playerPage.refreshList()
    }

    /**
     * Replaces the playlist with list and plays from start. Asks first when that would throw away a different,
     * non-empty playlist; if the list is already the playlist (e.g. another song from the same album), just jumps.
     */
    fun playTracks(list: List<Track>, start: Int = 0) {
        val c = controller ?: return toast("Player not ready")
        if (list.isEmpty()) return
        val from = start.coerceIn(0, list.size - 1)
        if (queue.map { it.uri } == list.map { it.uri }) { playAt(from); return }
        val go = {
            c.setMediaItems(list.map { it.toItem() }, from, 0)
            c.prepare()
            c.play()
        }
        if (queue.isEmpty()) go()
        else confirm("Replace playlist", "Replace the current playlist (${count(queue.size)}) with ${count(list.size)}?", "REPLACE") { go() }
    }

    /** Clears the playlist, asking first when it isn't empty. */
    fun clearPlaylist(after: () -> Unit = {}) {
        val c = controller ?: return
        if (queue.isEmpty()) { after(); return }
        confirm("Clear playlist", "Remove all ${count(queue.size)} from the playlist?", "CLEAR") { c.clearMediaItems(); after() }
    }

    private fun count(n: Int) = if (n == 1) "1 item" else "$n items"

    /**
     * True when list is of the other kind than the playlist (stations vs songs). They are never mixed: a failed
     * stream stops playback instead of moving on, so a mixed list would stall. (DLNA music: decide when it's added.)
     */
    /** A song streamed from a DLNA server (local songs are content:// URIs, stations are marked radio). */
    fun isDlna(t: Track) = !t.radio && (t.uri.startsWith("http://") || t.uri.startsWith("https://"))

    fun mixesWithQueue(list: List<Track>) = queue.isNotEmpty() && list.isNotEmpty() && queue[0].radio != list[0].radio

    private fun kind(radio: Boolean, n: Int) = when {
        radio -> if (n == 1) "1 station" else "$n stations"
        else -> if (n == 1) "1 song" else "$n songs"
    }

    /**
     * Adds to the end of the playlist, skipping anything (song or station, same URI) already in it, and says so.
     * Then calls then with the playlist index of list[0] (newly added or already there). If list is of the other
     * kind than the playlist, offers to replace the playlist instead (then gets index 0).
     */
    fun enqueue(list: List<Track>, then: ((Int) -> Unit)? = null) {
        val c = controller ?: run { toast("Player not ready"); return }
        if (list.isEmpty()) return
        if (mixesWithQueue(list)) {
            val have = kind(queue[0].radio, queue.size)
            confirm("Replace playlist",
                "Radio stations and songs can't share a playlist. Replace the current playlist ($have) with ${kind(list[0].radio, list.size)}?",
                "REPLACE") {
                c.setMediaItems(list.distinctBy { it.uri }.map { it.toItem() }, 0, 0)
                prepareQuiet(c)
                toast("Playlist replaced")
                then?.invoke(0)
            }
            return
        }
        val present = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }
        val fresh = list.distinctBy { it.uri }.filter { it.uri !in present }
        val skipped = list.distinctBy { it.uri }.size - fresh.size
        val start = c.mediaItemCount
        if (fresh.isNotEmpty()) {
            c.addMediaItems(fresh.map { it.toItem() })
            if (start == 0) prepareQuiet(c)
        }
        toast(when {
            fresh.isEmpty() && skipped == 1 -> "\"${list[0].label}\" is already in the playlist"
            fresh.isEmpty() -> "All $skipped are already in the playlist"
            skipped > 0 -> "Added ${count(fresh.size)} ($skipped already in the playlist)"
            fresh.size == 1 -> "Added: ${fresh[0].label}"
            else -> "Added ${fresh.size} items"
        })
        val first = list[0].uri
        val at = present.indexOf(first).takeIf { it >= 0 } ?: fresh.indexOfFirst { it.uri == first }.takeIf { it >= 0 }?.let { start + it }
        if (at != null) then?.invoke(at)
    }

    fun playAt(index: Int) {
        val c = controller ?: return
        if (index !in 0 until c.mediaItemCount) return
        c.seekToDefaultPosition(index)
        c.prepare()
        c.play()
    }

    /**
     * prepare() for an update that shouldn't start playback. Skipped while a station is current and not playing:
     * preparing it would connect and buffer the stream while the player shows Stop. Play prepares it later.
     */
    private fun prepareQuiet(c: MediaController) {
        val radio = c.currentMediaItem?.mediaMetadata?.extras?.getBoolean("radio") == true
        if (!radio || c.isPlaying) c.prepare()
    }

    fun playPause() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(c.currentMediaItemIndex)
            c.play()
        }
    }

    /** Re-orders / filters the playlist; order holds old indices. Keeps the current song playing. */
    fun reorder(order: List<Int>) {
        val c = controller ?: return
        val cur = c.currentMediaItemIndex
        val newCur = order.indexOf(cur)
        val pos = c.currentPosition
        val items = order.map { queue[it].toItem() }
        if (items.isEmpty()) { c.clearMediaItems(); return }
        c.setMediaItems(items, if (newCur >= 0) newCur else 0, if (newCur >= 0) pos else 0)
        prepareQuiet(c)
    }

    fun removeIndices(indices: Collection<Int>) {
        val c = controller ?: return
        for (i in indices.sortedDescending()) if (i in 0 until c.mediaItemCount) c.removeMediaItem(i)
    }

    private fun saveQueue() {
        val c = controller ?: return
        Engine.prefs(this).edit()
            .putString("queue", JSONArray(queue.map { it.toJson() }).toString())
            .putInt("queue_index", c.currentMediaItemIndex)
            .putLong("queue_pos", if (c.isCurrentMediaItemLive) 0 else c.currentPosition)
            .apply()
    }

    private fun restoreQueue(c: MediaController) {
        val p = Engine.prefs(this)
        val a = runCatching { JSONArray(p.getString("queue", "[]")) }.getOrNull() ?: return
        if (a.length() == 0) return
        val list = List(a.length()) { Track.fromJson(a.getJSONObject(it)) }
        val idx = p.getInt("queue_index", 0).coerceIn(0, list.size - 1)
        c.setMediaItems(list.map { it.toItem() }, idx, p.getLong("queue_pos", 0))
        prepareQuiet(c)
    }

    /** True when the phone is on Wi-Fi or Ethernet (a local network DLNA servers can be on). */
    fun onLocalNetwork(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

fun LinearLayout.addAll(vararg v: View) = v.forEach { addView(it) }
