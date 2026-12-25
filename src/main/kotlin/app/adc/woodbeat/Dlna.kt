package app.adc.woodbeat

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL

/**
 * DLNA (UPnP) media servers on the local network: find them, browse their folders, and keep only music.
 * Songs from a DLNA server are ordinary songs for the playlist (they have a length and can be seeked); they are
 * streamed over HTTP by the player like any URL. Every call here is blocking: run it off the main thread.
 */
object Dlna {

    data class Server(val name: String, val controlUrl: String, val location: String, val udn: String = "")

    /** A folder (container) or a song on a server. */
    sealed class Entry {
        data class Folder(val id: String, val title: String) : Entry()
        data class Song(val track: Track) : Entry()
    }

    private const val SSDP_HOST = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val MEDIA_SERVER = "urn:schemas-upnp-org:device:MediaServer:1"
    private const val CONTENT_DIRECTORY = "urn:schemas-upnp-org:service:ContentDirectory:1"

    /** Folders at the top of a server that hold pictures or videos only (PriKosh, MiniDLNA, Windows, …). */
    private val NOT_MUSIC = setOf(
        "video", "videos", "video(s)", "photo", "photos", "photo(s)", "picture", "pictures", "picture(s)",
        "image", "images", "image(s)", "movie", "movies", "movie(s)",
    )

    // ------------------------------------------------------------ discovery

    /**
     * Media servers answering on this network within [waitMs].
     * No Wi-Fi multicast lock: servers answer a search with unicast, and on a Samsung S25 (Android 17) holding the
     * lock stopped every multicast search from leaving the phone. Wi-Fi drops some multicast, so the search is sent
     * several times.
     */
    fun discover(ctx: Context, waitMs: Long = 3000): List<Server> {
        val locations = LinkedHashMap<String, String>() // location -> address it answered from
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                onWifi(ctx, socket)
                socket.soTimeout = 100
                val search = ("M-SEARCH * HTTP/1.1\r\nHOST: $SSDP_HOST:$SSDP_PORT\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                    "ST: $MEDIA_SERVER\r\nUSER-AGENT: Android UPnP/1.0 Woodbeat/1\r\n\r\n").toByteArray()
                val group = InetAddress.getByName(SSDP_HOST)
                val start = System.currentTimeMillis()
                val sendAt = mutableListOf(0L, 150L, 300L, 1000L, 1500L)
                val until = start + waitMs
                val buffer = ByteArray(4096)
                while (System.currentTimeMillis() < until) {
                    while (sendAt.isNotEmpty() && System.currentTimeMillis() - start >= sendAt.first()) {
                        sendAt.removeAt(0)
                        socket.send(DatagramPacket(search, search.size, group, SSDP_PORT))
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    val reply = String(packet.data, 0, packet.length)
                    val location = header(reply, "LOCATION") ?: continue
                    locations.putIfAbsent(location, packet.address.hostAddress ?: "")
                }
            }
        } catch (e: Exception) {
            // No multicast on this network: only the emulator probe below can still find a server.
            android.util.Log.w("Woodbeat", "DLNA discovery failed", e)
        }
        if (isEmulator()) {
            // The emulator's network can't pass multicast to the computer it runs on; ask PriKosh there directly.
            for (port in emulatorPorts()) locations.putIfAbsent("http://$EMULATOR_HOST:$port/dlna/description.xml", EMULATOR_HOST)
        }
        val servers = ArrayList<Server>()
        for ((location, from) in locations) {
            val server = runCatching { describe(fixLoopback(location, from)) }.getOrNull() ?: continue
            // One server can answer on two routes (the Wi-Fi address and the emulator's route): keep the first.
            if (servers.none { it.controlUrl == server.controlUrl || (server.udn.isNotEmpty() && it.udn == server.udn) }) servers += server
        }
        return servers.sortedBy { it.name.lowercase() }
    }

    /**
     * Binds the search socket to this phone's IPv4 address on the Wi-Fi network (SSDP is IPv4), so the search goes
     * out on the Wi-Fi even with mobile data on. Without a Wi-Fi IPv4 address it falls back to any address.
     */
    private fun onWifi(ctx: Context, socket: DatagramSocket) {
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = cm?.allNetworks?.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        val address = wifi?.let { network ->
            cm.getLinkProperties(network)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address }
        }
        socket.bind(InetSocketAddress(address ?: InetAddress.getByName("0.0.0.0"), 0))
        if (wifi != null) {
            runCatching { wifi.bindSocket(socket) }
        }
    }

    private const val EMULATOR_HOST = "10.0.2.2"

    private fun isEmulator() =
        Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish") || Build.FINGERPRINT.startsWith("generic")

    /** PriKosh's default port, plus a test port set with `adb shell setprop debug.woodbeat.dlna_port <port>`. */
    private fun emulatorPorts(): List<Int> {
        val extra = runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.woodbeat.dlna_port")).inputStream.bufferedReader().readText().trim().toInt()
        }.getOrNull()
        return listOfNotNull(8000, extra).distinct()
    }

    /** A server that names itself on 127.0.0.1 is reached at the address it answered from. */
    private fun fixLoopback(location: String, from: String): String {
        val url = URL(location)
        if (!(url.host.startsWith("127.") || url.host == "localhost") || from.isBlank()) return location
        return URL(url.protocol, from, url.port, url.file).toString()
    }

    private fun header(reply: String, name: String): String? = reply.split("\r\n")
        .firstOrNull { it.substringBefore(':').trim().equals(name, ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.ifBlank { null }

    /** Reads a server's description: its name and where to send Browse requests. */
    private fun describe(location: String): Server? {
        val xml = get(location)
        val parser = parser(xml)
        var name = ""
        var urlBase = ""
        var udn = ""
        var serviceType = ""
        var controlUrl = ""
        var found: String? = null
        var tag = ""
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> tag = parser.name
                XmlPullParser.TEXT -> {
                    val text = parser.text.trim()
                    when (tag) {
                        "friendlyName" -> if (name.isEmpty()) name = text
                        "URLBase" -> urlBase = text
                        "UDN" -> if (udn.isEmpty()) udn = text
                        "serviceType" -> serviceType = text
                        "controlURL" -> controlUrl = text
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "service") {
                        if (serviceType.startsWith(CONTENT_DIRECTORY.substringBeforeLast(':'))) found = controlUrl
                        serviceType = ""
                        controlUrl = ""
                    }
                    tag = ""
                }
            }
            parser.next()
        }
        val control = found ?: return null
        val base = URL(urlBase.ifBlank { location })
        return Server(name.ifBlank { base.host }, URL(base, control).toString(), location, udn)
    }

    // ------------------------------------------------------------ browsing

    /** Folders and songs inside a folder ("0" is the top). Pictures and videos are left out. */
    fun browse(server: Server, folderId: String): List<Entry> {
        val out = ArrayList<Entry>()
        var start = 0
        while (true) {
            val (didl, returned, total) = browsePage(server, folderId, start, 200)
            out += parseDidl(didl, server, top = folderId == "0")
            start += returned
            if (returned == 0 || start >= total) break
        }
        return out
    }

    private fun browsePage(server: Server, id: String, start: Int, count: Int): Triple<String, Int, Int> {
        val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>
<u:Browse xmlns:u="$CONTENT_DIRECTORY"><ObjectID>${escape(id)}</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag>
<Filter>*</Filter><StartingIndex>$start</StartingIndex><RequestedCount>$count</RequestedCount><SortCriteria></SortCriteria>
</u:Browse></s:Body></s:Envelope>"""
        val connection = URL(server.controlUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = 6000
        connection.readTimeout = 15000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        connection.setRequestProperty("SOAPACTION", "\"$CONTENT_DIRECTORY#Browse\"")
        connection.outputStream.use { it.write(body.toByteArray()) }
        val reply = connection.inputStream.bufferedReader().use { it.readText() }
        connection.disconnect()
        val parser = parser(reply)
        var result = ""
        var returned = 0
        var total = 0
        var tag = ""
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> tag = parser.name
                XmlPullParser.TEXT -> when (tag) {
                    "Result" -> result += parser.text
                    "NumberReturned" -> returned = parser.text.trim().toIntOrNull() ?: 0
                    "TotalMatches" -> total = parser.text.trim().toIntOrNull() ?: 0
                }
                XmlPullParser.END_TAG -> tag = ""
            }
            parser.next()
        }
        return Triple(result, returned, total)
    }

    private fun parseDidl(didl: String, server: Server, top: Boolean): List<Entry> {
        if (didl.isBlank()) return emptyList()
        val out = ArrayList<Entry>()
        val parser = parser(didl)
        var kind = ""
        var id = ""
        var title = ""
        var upnpClass = ""
        var artist = ""
        var album = ""
        var genre = ""
        var url = ""
        var mime = ""
        var duration = 0L
        var size = 0L
        var tag = ""
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name
                    when (tag) {
                        "container", "item" -> {
                            kind = tag
                            id = parser.getAttributeValue(null, "id") ?: ""
                            title = ""; upnpClass = ""; artist = ""; album = ""; genre = ""
                            url = ""; mime = ""; duration = 0; size = 0
                        }
                        "res" -> if (url.isEmpty()) {
                            mime = parser.getAttributeValue(null, "protocolInfo")?.split(':')?.getOrNull(2) ?: ""
                            duration = parseDuration(parser.getAttributeValue(null, "duration"))
                            size = parser.getAttributeValue(null, "size")?.toLongOrNull() ?: 0
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text
                    when (tag) {
                        "title" -> title += text
                        "class" -> upnpClass += text.trim()
                        "creator", "artist" -> if (artist.isBlank()) artist = text.trim()
                        "album" -> album += text
                        "genre" -> if (genre.isBlank()) genre = text.trim()
                        "res" -> if (url.isEmpty()) url = text.trim()
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "container" -> if (!(top && title.trim().lowercase() in NOT_MUSIC)) out += Entry.Folder(id, title.trim())
                        "item" -> if (url.isNotEmpty() && (upnpClass.startsWith("object.item.audioItem") || mime.startsWith("audio/"))) {
                            out += Entry.Song(Track(
                                uri = url, title = title.trim().substringBeforeLast('.').ifBlank { title.trim() },
                                artist = artist, album = album.trim(), durationMs = duration, sizeBytes = size,
                                folder = server.name, genre = genre,
                            ))
                        }
                    }
                    tag = ""
                }
            }
            parser.next()
        }
        return out
    }

    /** "H:MM:SS(.fff)" -> milliseconds. */
    private fun parseDuration(value: String?): Long {
        val parts = value?.split(':') ?: return 0
        if (parts.size != 3) return 0
        val h = parts[0].toLongOrNull() ?: return 0
        val m = parts[1].toLongOrNull() ?: return 0
        val s = parts[2].toDoubleOrNull() ?: return 0
        return (h * 3600_000 + m * 60_000 + (s * 1000).toLong())
    }

    // ------------------------------------------------------------ helpers

    private fun parser(xml: String): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        setInput(StringReader(xml))
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Woodbeat/0.1 UPnP/1.0")
        return c.inputStream.bufferedReader().use { it.readText() }.also { c.disconnect() }
    }
}
