package app.adc.woodbeat

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Library window: songs / albums / artists / folders / genres / playlists / radio. */
class LibraryPage(private val a: MainActivity) {

    private class Row(
        val icon: Int, val title: String, val sub: String = "", val right: String = "", val chevron: Boolean = false,
        val click: () -> Unit, val long: ((View) -> Unit)? = null,
        /** A notice ("No music here"): fills the list, text centred and blinking so it is noticed. */
        val notice: Boolean = false,
        /** Rows that play (songs, stations): like the playlist, a tap highlights, a double tap runs click, a long press runs long. */
        val doubleTap: Boolean = false,
    )

    private sealed class Screen(val title: String) {
        object Root : Screen("")
        class Group(title: String, val kind: String) : Screen(title)
        class Songs(title: String, val tracks: List<Track>, val playlistName: String? = null) : Screen(title)
        object Stations : Screen("Radio")
        class Results(val query: String, val tracks: List<Track>) : Screen("“$query”")
        class DlnaServers(val servers: List<Dlna.Server>) : Screen("DLNA")
        class DlnaFolder(title: String, val server: Dlna.Server, val entries: List<Dlna.Entry>) : Screen(title)
    }

    val view: LinearLayout = a.vbox()
    private val stack = ArrayList<Screen>()
    private var rows: List<Row> = emptyList()
    private val nav = a.hbox()
    private val back = IconButton(a, R.drawable.icon_back, "Back", R.drawable.icon_back_pressed)
    private val heading = a.text(15f, Colors.IVORY, bold = true)
    private val actions = a.hbox()
    private val list = RecyclerView(a)
    private val adapter = Adapter()
    private var loading = false
    /** The row a single tap highlighted (double-tap rows only); -1 for none. */
    private var highlighted = -1

    init { build() }

    private fun build() {
        // Single frame: the back / title / actions row sits on the wood (like the tabs), the list in one dark frame.
        view.setPadding(a.dpi(8f), 0, a.dpi(8f), a.dpi(4f))
        back.setOnClickListener { back() }
        nav.addView(back, lp(a.dpi(42f), a.dpi(42f)))
        nav.addView(heading, lp(0, WRAP, 1f).margins(a, 10f, 0f, 6f, 0f))
        nav.addView(actions, lp(WRAP, WRAP))
        view.addView(nav, lp(MATCH, WRAP).margins(a, 3f, 0f, 3f, 8f))
        list.layoutManager = LinearLayoutManager(a)
        list.adapter = adapter
        list.addItemDecoration(RowLines(a))
        view.addView(a.framedList(list), lp(MATCH, 0, 1f))
        stack += Screen.Root
        render()
    }

    fun reload(showBusy: Boolean = false) {
        if (!a.hasAudioPermission() || loading) { render(); return }
        loading = true
        if (showBusy) a.busy.show("Scanning your music…")
        a.io.execute {
            runCatching { Library.scan(a) }
            a.runOnUiThread { loading = false; if (showBusy) a.busy.hide(); render() }
        }
    }

    /** Back inside the library; false when already at the top. */
    fun back(): Boolean {
        if (stack.size <= 1) return false
        stack.removeAt(stack.size - 1)
        render()
        return true
    }

    /** Back to the library's home (Radio, DLNA, All Songs, …) from any depth. */
    fun home() {
        if (stack.size <= 1) {
            list.scrollToPosition(0)
            return
        }
        while (stack.size > 1) {
            stack.removeAt(stack.size - 1)
        }
        render()
        list.scrollToPosition(0)
    }

    private fun open(s: Screen) { stack += s; render(); list.scrollToPosition(0) }

    /** Ready-made icon button art (search, URL). */
    private fun action(icon: Int, label: String, click: () -> Unit) = addAction(IconButton(a, icon, label), click)

    /** Square wooden button with a glyph (play all, add all) — same family as the transport buttons. */
    private fun glyphAction(glyph: Int, label: String, click: () -> Unit) =
        addAction(WoodButton(a, glyph).apply { contentDescription = label; tooltipText = label }, click)

    private fun addAction(v: View, click: () -> Unit) {
        v.setOnClickListener { click() }
        actions.addView(v, lp(a.dpi(42f), a.dpi(42f)).margins(a, 6f, 0f, 0f, 0f))
    }

    private fun render() {
        highlighted = -1
        val s = stack.last()
        nav.visibility = if (s is Screen.Root) View.GONE else View.VISIBLE
        heading.text = s.title
        actions.removeAllViews()
        rows = when (s) {
            is Screen.Root -> rootRows()
            is Screen.Group -> groupRows(s.kind)
            is Screen.Songs -> {
                glyphAction(R.drawable.glyph_play, "Play all") { a.playTracks(s.tracks) }
                glyphAction(R.drawable.glyph_plus, "Add all to playlist") { a.enqueue(s.tracks) }
                songRows(s)
            }
            is Screen.Stations -> {
                action(R.drawable.icon_search, "Search stations") { search() }
                action(R.drawable.icon_url, "Play URL") { a.askUrl(playNow = true) }
                stationRows()
            }
            is Screen.Results -> resultRows(s)
            is Screen.DlnaServers -> serverRows(s)
            is Screen.DlnaFolder -> {
                val songs = s.entries.filterIsInstance<Dlna.Entry.Song>().map { it.track }
                if (songs.isNotEmpty()) {
                    glyphAction(R.drawable.glyph_play, "Play all") { a.playTracks(songs) }
                    glyphAction(R.drawable.glyph_plus, "Add all to playlist") { a.enqueue(songs) }
                }
                dlnaRows(s, songs)
            }
        }
        adapter.notifyDataSetChanged()
    }

    // ------------------------------------------------------------ screens

    private fun rootRows(): List<Row> {
        val out = ArrayList<Row>()
        val songs = Library.songs
        if (!a.hasAudioPermission()) out += Row(R.drawable.glyph_song, "Allow access to your music", "Needed to list songs on this device",
            click = { a.askPermissions() })
        else if (loading && songs.isEmpty()) out += Row(R.drawable.glyph_song, "Reading your music…", click = {})
        // Order: Radio, DLNA, All Songs, Folders, Playlists, then Albums, Artists, Genres.
        out += Row(R.drawable.glyph_radio, "Radio", right = "${Radio.stations(a).size}", chevron = true,
            click = { open(Screen.Stations) })
        out += Row(R.drawable.glyph_dlna, "DLNA", chevron = true, click = { openDlna() })
        out += Row(R.drawable.glyph_all_songs, "All Songs", right = "${songs.size}", chevron = true,
            click = { open(Screen.Songs("All Songs", songs)) })
        out += Row(R.drawable.glyph_folder, "Folders", right = "${songs.map { it.folder }.distinct().size}", chevron = true,
            click = { open(Screen.Group("Folders", "folder")) })
        out += Row(R.drawable.glyph_playlist, "Playlists", right = "${Library.playlistNames(a).size}", chevron = true,
            click = { open(Screen.Group("Playlists", "playlist")) })
        out += Row(R.drawable.glyph_album, "Albums", right = "${songs.map { it.album }.filter { it.isNotBlank() }.distinct().size}", chevron = true,
            click = { open(Screen.Group("Albums", "album")) })
        out += Row(R.drawable.glyph_artist, "Artists", right = "${songs.map { it.artist }.filter { it.isNotBlank() }.distinct().size}", chevron = true,
            click = { open(Screen.Group("Artists", "artist")) })
        out += Row(R.drawable.glyph_genre, "Genres", right = "${songs.map { it.genre }.filter { it.isNotBlank() }.distinct().size}", chevron = true,
            click = { open(Screen.Group("Genres", "genre")) })
        return out
    }

    private fun groupRows(kind: String): List<Row> {
        if (kind == "playlist") {
            return Library.playlistNames(a).map { n ->
                val tracks = Library.loadPlaylist(a, n)
                Row(R.drawable.glyph_playlist, n, right = "${tracks.size}", chevron = true,
                    click = { open(Screen.Songs(n, tracks, n)) },
                    long = { v -> popup(v, "Play", "Enqueue", "Delete") { when (it) {
                        "Play" -> a.playTracks(tracks); "Enqueue" -> a.enqueue(tracks)
                        else -> a.confirm("Delete playlist", "Delete the saved playlist \"$n\"? This can't be undone.", "DELETE") {
                            Library.deletePlaylist(a, n); render(); a.toast("Deleted playlist \"$n\"")
                        }
                    } } })
            }
        }
        val key: (Track) -> String = when (kind) {
            "album" -> { t -> t.album }
            "artist" -> { t -> t.artist }
            "folder" -> { t -> t.folder }
            else -> { t -> t.genre }
        }
        val icon = when (kind) {
            "album" -> R.drawable.glyph_album; "artist" -> R.drawable.glyph_artist
            "folder" -> R.drawable.glyph_folder; else -> R.drawable.glyph_genre
        }
        return Library.songs.groupBy { key(it).ifBlank { "Unknown" } }.toSortedMap(String.CASE_INSENSITIVE_ORDER).map { (name, tracks) ->
            val sorted = if (kind == "album") tracks else tracks.sortedBy { it.title.lowercase() }
            val sub = if (kind == "album") tracks.firstOrNull()?.artist ?: "" else ""
            Row(icon, name, sub, "${tracks.size}", chevron = true,
                click = { open(Screen.Songs(name, sorted)) },
                long = { v -> popup(v, "Play", "Enqueue") { if (it == "Play") a.playTracks(sorted) else a.enqueue(sorted) } })
        }
    }

    private fun songRows(s: Screen.Songs): List<Row> = s.tracks.mapIndexed { i, t -> songRow(t, s.tracks, i) }

    /**
     * One song in a list of songs (local or DLNA): like the playlist, a tap highlights it, a double tap plays it and a
     * long press offers play / enqueue / play next / all.
     */
    private fun songRow(t: Track, all: List<Track>, i: Int): Row =
        Row(R.drawable.glyph_song, t.title, listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" · "),
            if (t.radio) "LIVE" else if (t.durationMs > 0) fmt(t.durationMs) else "",
            click = { playOne(t) },
            long = { v -> popup(v, "Play", "Enqueue", "Play next", "Play all", "Enqueue all") { when (it) {
                "Play" -> playOne(t)
                "Enqueue" -> a.enqueue(listOf(t))
                "Play all" -> a.playTracks(all, i)
                "Enqueue all" -> a.enqueue(all)
                else -> a.controller?.let { c ->
                    if (a.mixesWithQueue(listOf(t))) a.enqueue(listOf(t))
                    else if ((0 until c.mediaItemCount).any { j -> c.getMediaItemAt(j).mediaId == t.uri }) a.toast("\"${t.label}\" is already in the playlist")
                    else { c.addMediaItem(c.currentMediaItemIndex + 1, t.toItem()); a.toast("Plays next: ${t.label}") }
                }
            } } },
            doubleTap = true)

    /** Plays just this song: jumps to it if it's already in the playlist, else replaces the playlist with it. */
    private fun playOne(t: Track) {
        val at = a.queue.indexOfFirst { it.uri == t.uri }
        if (at >= 0) {
            a.playAt(at)
        } else {
            a.playTracks(listOf(t))
        }
    }

    private fun stationRows(): List<Row> {
        val stations = Radio.stations(a)
        return stations.mapIndexed { i, st ->
            Row(R.drawable.glyph_radio, st.title, st.artist, if (st.kbps > 0) "${st.kbps}k" else "",
                click = { a.playTracks(listOf(st)) },
                long = { v -> popup(v, "Play", "Enqueue", "Rename…", "Delete") { when (it) {
                    "Play" -> a.playTracks(listOf(st))
                    "Enqueue" -> a.enqueue(listOf(st))
                    "Rename…" -> a.askText("Rename station", st.title) { n -> stations[i] = st.copy(title = n); Radio.save(a, stations); render() }
                    else -> a.confirm("Delete station", "Remove \"${st.title}\" from your saved stations? This can't be undone.", "DELETE") {
                        stations.removeAt(i); Radio.save(a, stations); render(); a.toast("Deleted station \"${st.title}\"")
                    }
                } } },
                doubleTap = true)
        }
    }

    private fun resultRows(s: Screen.Results): List<Row> {
        if (s.tracks.isEmpty()) return listOf(Row(R.drawable.glyph_radio, "No stations found", click = {}, notice = true))
        return s.tracks.map { st ->
            Row(R.drawable.glyph_radio, st.title, st.artist, if (st.kbps > 0) "${st.kbps}k" else "",
                click = { a.playTracks(listOf(st)) },
                long = { v -> popup(v, "Play", "Save station", "Enqueue") { when (it) {
                    "Play" -> a.playTracks(listOf(st))
                    "Enqueue" -> a.enqueue(listOf(st))
                    else -> {
                        val list = Radio.stations(a)
                        if (list.any { x -> x.uri == st.uri }) a.toast("\"${st.title}\" is already in your stations")
                        else { list += st; Radio.save(a, list); a.toast("Saved: ${st.title}") }
                    }
                } } },
                doubleTap = true)
        }
    }

    /** DLNA servers live on the local network, so Wi-Fi (or Ethernet) is required before anything else. */
    private fun openDlna() {
        if (!a.onLocalNetwork()) {
            a.info("DLNA", "Connect to Wi-Fi network in order to use this feature.")
            return
        }
        findServers { servers ->
            if (servers.isEmpty()) {
                a.info(
                    "DLNA",
                    "No DLNA server found on this Wi-Fi.\n\nMake sure the server is on, its DLNA is turned on, " +
                        "and it is connected to the same Wi-Fi network.",
                )
            } else {
                open(Screen.DlnaServers(servers))
            }
        }
    }

    private fun findServers(found: (List<Dlna.Server>) -> Unit) {
        a.busy.show("Looking for DLNA servers…")
        a.io.execute {
            val servers = runCatching { Dlna.discover(a) }.getOrDefault(emptyList())
            a.runOnUiThread { a.busy.hide(); found(servers) }
        }
    }

    private fun serverRows(s: Screen.DlnaServers): List<Row> {
        return s.servers.map { server ->
            Row(R.drawable.glyph_dlna, server.name, java.net.URL(server.controlUrl).authority, chevron = true,
                click = { openFolder(server, "0", server.name) })
        }
    }

    private fun openFolder(server: Dlna.Server, id: String, title: String) {
        a.busy.show("Reading $title…")
        a.io.execute {
            val entries = runCatching { Dlna.browse(server, id) }
            a.runOnUiThread {
                a.busy.hide()
                entries.onSuccess { open(Screen.DlnaFolder(title, server, it)) }
                    .onFailure { a.toast("Could not read $title — check the server and the Wi-Fi") }
            }
        }
    }

    /** Folders first, then the songs in this folder; pictures and videos are not shown. */
    private fun dlnaRows(s: Screen.DlnaFolder, songs: List<Track>): List<Row> {
        val folders = s.entries.filterIsInstance<Dlna.Entry.Folder>().map { f ->
            Row(R.drawable.glyph_folder, f.title, chevron = true, click = { openFolder(s.server, f.id, f.title) })
        }
        if (folders.isEmpty() && songs.isEmpty()) return listOf(Row(R.drawable.glyph_song, "No music here", click = {}, notice = true))
        return folders + songs.mapIndexed { i, t -> songRow(t, songs, i) }
    }

    private fun search() {
        a.askSearch { q, india ->
            a.busy.show("Searching stations…")
            a.io.execute {
                val found = runCatching { Radio.search(q, india) }
                a.runOnUiThread {
                    a.busy.hide()
                    found.onSuccess { open(Screen.Results(q, it)) }
                        .onFailure { a.toast("Search failed — check the internet connection") }
                }
            }
        }
    }

    private fun popup(anchor: View, vararg items: String, act: (String) -> Unit) = a.woodMenu(anchor, items.toList(), act = act)

    // ------------------------------------------------------------ rows

    private val NOTICE = "notice"   // row.tag of a notice row (see onCreateViewHolder's layout listener)

    private class Holder(
        val row: LinearLayout, val icon: ImageView, val title: TextView, val sub: TextView, val right: TextView, val chev: ImageView,
        val picture: ImageView,
    ) : RecyclerView.ViewHolder(row)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = a.hbox().apply { setPadding(a.dpi(8f), a.dpi(10f), a.dpi(6f), a.dpi(10f)); isClickable = true }
            val icon = ImageView(a)
            row.addView(icon, lp(a.dpi(32f), a.dpi(32f)))
            val col = a.vbox()
            // Notice picture above the words (notice rows only; it does not blink)
            val picture = ImageView(a).apply { visibility = View.GONE }
            col.addView(picture, lp(a.dpi(120f), a.dpi(120f)).margins(a, 0f, 0f, 0f, 14f).apply { gravity = Gravity.CENTER_HORIZONTAL })
            val title = a.text(16f, Colors.IVORY)
            val sub = a.text(12f, Colors.IVORY_DIM)
            col.addView(title); col.addView(sub)
            row.addView(col, lp(0, WRAP, 1f).margins(a, 12f, 0f, 8f, 0f))
            val right = a.text(14f, Colors.IVORY).apply { gravity = Gravity.END }
            row.addView(right, lp(WRAP, WRAP))
            val chev = ImageView(a)
            row.addView(chev, lp(a.dpi(20f), a.dpi(20f)).margins(a, 6f, 0f, 0f, 0f))
            row.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
            // Notice rows: picture + words sit 10 % down the free space (10 % above, 90 % below), not in the middle.
            row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                col.translationY = if (row.tag == NOTICE) {
                    // measured from the row's edges (its padding included), so the visible gaps are 10 / 90
                    (row.height - col.height).coerceAtLeast(0) * 0.1f - row.paddingTop
                } else {
                    0f
                }
            }
            return Holder(row, icon, title, sub, right, chev, picture)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val r = rows[position]
            (h.title.tag as? android.animation.Animator)?.cancel()
            h.title.tag = null
            h.title.setTextColor(Colors.IVORY)
            if (r.notice) {
                bindNotice(h, r)
                return
            }
            h.row.layoutParams = h.row.layoutParams.apply { height = WRAP }
            h.row.tag = null
            h.row.gravity = Gravity.CENTER_VERTICAL
            (h.title.parent as View).translationY = 0f
            h.picture.visibility = View.GONE
            h.icon.visibility = View.VISIBLE
            h.title.gravity = Gravity.START
            h.title.background = null
            h.title.setPadding(0, 0, 0, 0)
            h.title.layoutParams = (h.title.layoutParams as LinearLayout.LayoutParams).apply { width = MATCH; gravity = Gravity.NO_GRAVITY }
            h.icon.setImageBitmap(Skin.bmp(a, r.icon))
            h.title.text = r.title
            h.sub.text = r.sub
            h.sub.visibility = if (r.sub.isBlank()) View.GONE else View.VISIBLE
            h.right.text = r.right
            h.chev.visibility = if (r.chevron) View.VISIBLE else View.INVISIBLE
            if (r.chevron) h.chev.setImageBitmap(Skin.bmp(a, R.drawable.glyph_chevron))
            h.row.setBackgroundColor(if (r.doubleTap && position == highlighted) Colors.ROW_SELECTED else 0)
            if (r.doubleTap) {
                bindDoubleTap(h, r)
                return
            }
            h.row.setOnTouchListener(null)
            h.row.setOnClickListener { r.click() }
            h.row.setOnLongClickListener { v -> r.long?.invoke(v); r.long != null }
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        private fun bindDoubleTap(h: Holder, r: Row) {
            h.row.setOnClickListener(null)
            h.row.setOnLongClickListener(null)
            val gestures = android.view.GestureDetector(a, object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: android.view.MotionEvent) = true
                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                    highlight(h.bindingAdapterPosition)
                    return true
                }
                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    highlight(h.bindingAdapterPosition)
                    r.click()
                    return true
                }
                override fun onLongPress(e: android.view.MotionEvent) {
                    h.row.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    r.long?.invoke(h.row)
                }
            })
            h.row.setOnTouchListener { _, e -> gestures.onTouchEvent(e) }
        }

        private fun highlight(position: Int) {
            if (position < 0 || position == highlighted) {
                return
            }
            val before = highlighted
            highlighted = position
            if (before >= 0) {
                notifyItemChanged(before)
            }
            notifyItemChanged(position)
        }

        /**
         * Centred in the middle of the list inside a copper-edged box. Only the words blink (500 ms on / 500 ms off,
         * like BUFFERING on the display); the box stays, so the place never looks empty.
         */
        private fun bindNotice(h: Holder, r: Row) {
            h.row.setBackgroundColor(0)
            h.row.setOnTouchListener(null)
            h.row.layoutParams = h.row.layoutParams.apply {
                height = if (list.height > 0) list.height - list.paddingTop - list.paddingBottom else WRAP
            }
            h.icon.visibility = View.GONE
            h.chev.visibility = View.GONE
            h.sub.visibility = View.GONE
            h.picture.visibility = View.VISIBLE
            h.picture.setImageBitmap(Skin.bmp(a, R.drawable.notice_empty))
            h.row.tag = NOTICE
            h.row.gravity = Gravity.TOP
            h.row.requestLayout()
            h.right.text = ""
            h.title.text = r.title
            h.title.gravity = Gravity.CENTER
            h.title.layoutParams = (h.title.layoutParams as LinearLayout.LayoutParams).apply { width = WRAP; gravity = Gravity.CENTER_HORIZONTAL }
            h.title.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = a.dp(10f)
                setColor(0x33000000)
                setStroke(a.dpi(1.5f), Colors.COPPER)
            }
            h.title.setPadding(a.dpi(28f), a.dpi(14f), a.dpi(28f), a.dpi(14f))
            h.row.setOnClickListener(null)
            h.row.setOnLongClickListener(null)
            h.row.isClickable = false
            val blink = android.animation.ValueAnimator.ofInt(0, 1).apply {
                duration = 1000
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.animation.TimeInterpolator { if (it < 0.5f) 0f else 1f }
                addUpdateListener { h.title.setTextColor(if (it.animatedValue == 0) Colors.IVORY else android.graphics.Color.TRANSPARENT) }
                start()
            }
            h.title.tag = blink
        }
    }
}
