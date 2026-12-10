package ch.jachermann.shieldlauncher

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

/** Ein Titel, wie ihn der Launcher anzeigt. */
@Immutable
data class PlexItem(
    val serverId: String,
    val ratingKey: String,
    val type: String,
    val title: String,
    val subtitle: String,
    val year: String,
    val durationMs: Long,
    val viewOffsetMs: Long,
    val posterUrl: String?,
    val landscapeUrl: String?,
    val backdropUrl: String?,
    val resolution: String,
    val audio: String,
    val summary: String,
    val guid: String? = null,
    val fromWatchlist: Boolean = false,
    val logoUrl: String? = null,
    val contentRating: String = "",
    val genres: String = "",
    val rating: String = "",
    val titleSort: String = "",
    val addedAt: Long = 0
) {
    val progress: Float
        get() = if (durationMs > 0 && viewOffsetMs > 0) (viewOffsetMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /** Anfangsbuchstabe für die A–Z-Leiste. */
    val letter: String
        get() {
            val c = (titleSort.ifEmpty { title }).trim().firstOrNull()?.uppercaseChar() ?: '#'
            return if (c in 'A'..'Z') c.toString() else "#"
        }
}

@Immutable
data class PlexRow(val title: String, val items: List<PlexItem>, val landscape: Boolean, val resume: Boolean)

/** kind: "lokal", "extern" oder "Relay" (wie der Server erreicht wird). */
data class PlexServer(val id: String, val name: String, val base: String, val token: String, val kind: String = "")

/** Eine Mediathek auf einem Server. id = "serverId:key" */
data class LibrarySection(val serverId: String, val serverName: String, val key: String, val title: String, val type: String) {
    val id: String get() = "$serverId:$key"
}

class PlexRepo(context: Context) {

    private val prefs = context.getSharedPreferences("launcher_test", Context.MODE_PRIVATE)
    private val filesDir = context.filesDir

    val clientId: String
        get() {
            var id = prefs.getString("client_id", null)
            if (id == null) {
                id = UUID.randomUUID().toString()
                prefs.edit().putString("client_id", id).apply()
            }
            return id
        }

    val userToken: String? get() = prefs.getString("token", null)

    /** Abmelden: Token, Server und zwischengespeicherte Inhalte löschen. */
    fun logout() {
        prefs.edit().remove("token").remove("servers").remove("new_sections").apply()
        filesDir.listFiles()?.filter { it.name.endsWith(".json") }?.forEach { it.delete() }
    }

    /**
     * Mediatheken für die Reihen "Neu in Filme" und "Neu in Serien".
     * null = Standard: alle Mediatheken mit "4K" im Namen.
     */
    var newSections: Set<String>?
        get() = prefs.getStringSet("new_sections", null)?.toSet()
        set(v) {
            prefs.edit().apply { if (v == null) remove("new_sections") else putStringSet("new_sections", v) }.apply()
        }

    private fun isNewSection(sec: Section): Boolean {
        val chosen = newSections ?: return sec.title.lowercase().contains("4k")
        return "${sec.server.id}:${sec.key}" in chosen
    }

    /** Alle Film- und Serien-Mediatheken der Server. */
    suspend fun librarySections(servers: List<PlexServer>): List<LibrarySection> = withContext(Dispatchers.IO) {
        sections(servers).filter { it.type == "movie" || it.type == "show" }
            .map { LibrarySection(it.server.id, it.server.name, it.key, it.title, it.type) }
    }

    private fun headers(token: String? = null): Map<String, String> {
        val h = mutableMapOf(
            "Accept" to "application/json",
            "X-Plex-Product" to "Shield Launcher",
            "X-Plex-Version" to "0.4",
            "X-Plex-Client-Identifier" to clientId,
            "X-Plex-Platform" to "Android",
            "X-Plex-Device" to "SHIELD Android TV",
            "X-Plex-Device-Name" to "Shield Launcher"
        )
        if (token != null) h["X-Plex-Token"] = token
        return h
    }

    private fun http(method: String, url: String, headers: Map<String, String>, timeoutMs: Int = 15000): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs * 2
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (method == "POST") {
            conn.doOutput = true
            conn.outputStream.use { it.write(ByteArray(0)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return Pair(code, body)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ---------- Anmeldung ----------

    suspend fun createPin(): Pair<Long, String> = withContext(Dispatchers.IO) {
        val (code, body) = http("POST", "https://plex.tv/api/v2/pins", headers())
        if (code !in 200..299) throw IllegalStateException("PIN-Anfrage fehlgeschlagen ($code)")
        val o = JSONObject(body)
        Pair(o.getLong("id"), o.getString("code"))
    }

    suspend fun checkPin(pinId: Long): Boolean = withContext(Dispatchers.IO) {
        val (code, body) = http("GET", "https://plex.tv/api/v2/pins/$pinId", headers())
        if (code !in 200..299) return@withContext false
        val token = JSONObject(body).optString("authToken", "")
        if (token.isNotEmpty() && token != "null") {
            prefs.edit().putString("token", token).apply()
            true
        } else false
    }

    // ---------- Server ----------

    suspend fun findServers(): List<PlexServer> = withContext(Dispatchers.IO) {
        val token = userToken ?: return@withContext emptyList()
        val (code, body) = http("GET", "https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1", headers(token))
        if (code !in 200..299) return@withContext emptyList()
        val res = JSONArray(body)
        val out = mutableListOf<PlexServer>()
        for (i in 0 until res.length()) {
            val r = res.getJSONObject(i)
            if (!r.optString("provides").contains("server")) continue
            val serverToken = r.optString("accessToken", token)
            val conns = r.optJSONArray("connections") ?: JSONArray()
            // Reihenfolge: lokal im selben Netz (schnell), dann direkt über Internet, zuletzt Relay.
            // Wer den Server zuhause hat, bekommt so die lokale Adresse, alle anderen die externe.
            data class Conn(val uri: String, val rank: Int)
            val uris = mutableListOf<Conn>()
            for (j in 0 until conns.length()) {
                val c = conns.getJSONObject(j)
                val rank = when {
                    c.optBoolean("relay") -> 2
                    c.optBoolean("local") -> 0
                    else -> 1
                }
                uris.add(Conn(c.optString("uri"), rank))
            }
            uris.sortBy { it.rank }
            for ((uri, rank) in uris) {
                val ok = try {
                    // Lokale Adressen antworten sofort oder gar nicht
                    http("GET", "$uri/identity", headers(serverToken), if (rank == 0) 2000 else 4000).first in 200..299
                } catch (e: Exception) {
                    false
                }
                if (ok) {
                    val kind = when (rank) { 0 -> "lokal"; 1 -> "extern"; else -> "Relay" }
                    out.add(PlexServer(r.optString("clientIdentifier"), r.optString("name"), uri, serverToken, kind))
                    break
                }
            }
        }
        out
    }

    // ---------- Umwandlung ----------

    private fun img(s: PlexServer, path: String, w: Int, h: Int, png: Boolean = false): String? {
        if (path.isEmpty()) return null
        if (path.startsWith("http")) return path
        val fmt = if (png) "&format=png" else ""
        return "${s.base}/photo/:/transcode?width=$w&height=$h&minSize=1&upscale=1$fmt&url=${enc(path)}&X-Plex-Token=${s.token}"
    }

    private fun audioLabel(codec: String, channels: Int): String {
        val name = when (codec.lowercase()) {
            "truehd" -> "TrueHD"
            "eac3" -> "Dolby Digital+"
            "ac3" -> "Dolby Digital"
            "dca", "dts" -> "DTS"
            "aac" -> "AAC"
            "" -> ""
            else -> codec.uppercase()
        }
        val ch = when (channels) {
            8 -> " 7.1"
            6 -> " 5.1"
            2 -> " Stereo"
            else -> ""
        }
        return (name + ch).trim()
    }

    private fun tags(m: JSONObject, key: String, max: Int): String {
        val arr = m.optJSONArray(key) ?: return ""
        return (0 until minOf(arr.length(), max)).mapNotNull { arr.optJSONObject(it)?.optString("tag") }.joinToString(", ")
    }

    private fun logoPath(m: JSONObject): String {
        val arr = m.optJSONArray("Image") ?: return ""
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("type") == "clearLogo") return o.optString("url")
        }
        return ""
    }

    private fun parse(s: PlexServer, m: JSONObject): PlexItem {
        val type = m.optString("type")
        val title = when (type) {
            "episode" -> m.optString("grandparentTitle")
            "season" -> m.optString("parentTitle")
            else -> m.optString("title")
        }
        val subtitle = when (type) {
            "episode" -> "S${m.optInt("parentIndex")} E${m.optInt("index")} · ${m.optString("title")}"
            "season" -> m.optString("title")
            else -> ""
        }
        val year = m.optInt("year", m.optInt("parentYear", 0)).let { if (it > 0) it.toString() else "" }
        val poster = when (type) {
            "episode" -> m.optString("grandparentThumb").ifEmpty { m.optString("thumb") }
            "season" -> m.optString("thumb").ifEmpty { m.optString("parentThumb") }
            else -> m.optString("thumb")
        }
        val backdrop = when (type) {
            "episode", "season" -> m.optString("grandparentArt").ifEmpty { m.optString("art") }
            else -> m.optString("art")
        }
        val landscape = if (type == "episode") m.optString("thumb").ifEmpty { backdrop } else backdrop.ifEmpty { m.optString("thumb") }
        val media = m.optJSONArray("Media")?.optJSONObject(0)
        val res = when (media?.optString("videoResolution")?.lowercase()) {
            "4k" -> "4K"
            "1080", "720" -> "HD"
            null, "" -> ""
            else -> "SD"
        }
        val audio = if (media != null) audioLabel(media.optString("audioCodec"), media.optInt("audioChannels")) else ""
        val rating = m.optDouble("audienceRating", m.optDouble("rating", 0.0)).let {
            if (it > 0) String.format(Locale.GERMANY, "%.1f", it) else ""
        }
        return PlexItem(
            serverId = s.id,
            ratingKey = m.optString("ratingKey"),
            type = type,
            title = title,
            subtitle = subtitle,
            year = year,
            durationMs = m.optLong("duration"),
            viewOffsetMs = m.optLong("viewOffset"),
            posterUrl = img(s, poster, 220, 330),
            landscapeUrl = img(s, landscape, 400, 225),
            backdropUrl = img(s, backdrop, 1920, 1080),
            resolution = res,
            audio = audio,
            summary = m.optString("summary"),
            guid = m.optString("guid"),
            logoUrl = img(s, logoPath(m), 600, 200, png = true),
            contentRating = m.optString("contentRating").substringAfterLast('/'),
            genres = tags(m, "Genre", 2),
            rating = rating,
            titleSort = m.optString("titleSort").ifEmpty { title },
            addedAt = m.optLong("addedAt")
        )
    }

    private fun list(s: PlexServer, path: String, size: Int = 30): List<PlexItem> {
        val sep = if (path.contains("?")) "&" else "?"
        val (code, body) = http("GET", "${s.base}$path${sep}X-Plex-Container-Start=0&X-Plex-Container-Size=$size&includeImages=1", headers(s.token))
        if (code !in 200..299) throw java.io.IOException("Plex ${s.name}: HTTP $code für $path")
        val arr = JSONObject(body).optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: return emptyList()
        return (0 until arr.length()).map { parse(s, arr.getJSONObject(it)) }
    }

    private data class Section(val server: PlexServer, val key: String, val title: String, val type: String)

    private fun sections(servers: List<PlexServer>): List<Section> {
        val out = mutableListOf<Section>()
        for (s in servers) {
            try {
                val (c, b) = http("GET", "${s.base}/library/sections", headers(s.token))
                if (c !in 200..299) continue
                val dirs = JSONObject(b).optJSONObject("MediaContainer")?.optJSONArray("Directory") ?: continue
                for (i in 0 until dirs.length()) {
                    val d = dirs.getJSONObject(i)
                    out += Section(s, d.optString("key"), d.optString("title"), d.optString("type"))
                }
            } catch (e: Exception) {
                logW(e)
            }
        }
        return out
    }

    /** Gleiche Titel aus mehreren Mediatheken (z. B. HD und 4K) zusammenführen, 4K bevorzugen. */
    private fun dedupe(items: List<PlexItem>): List<PlexItem> {
        val map = LinkedHashMap<String, PlexItem>()
        for (i in items) {
            val key = i.guid?.takeIf { it.isNotEmpty() && !it.startsWith("local") } ?: "${i.title}|${i.year}|${i.type}"
            val existing = map[key]
            if (existing == null || (i.resolution == "4K" && existing.resolution != "4K")) map[key] = i
        }
        return map.values.toList()
    }

    // ---------- Startseite ----------

    /** Anzahl Server, die beim letzten Laden nicht erreichbar waren. */
    @Volatile var unreachableServers = 0
        private set

    suspend fun loadRows(servers: List<PlexServer>): List<PlexRow> = withContext(Dispatchers.IO) {
        val onDeck = mutableListOf<PlexItem>()
        val recent = mutableListOf<PlexItem>()
        var failed = 0
        for (s in servers) {
            try {
                onDeck += list(s, "/library/onDeck")
                recent += list(s, "/library/recentlyAdded")
            } catch (e: Exception) {
                logW(e)
                failed++
            }
        }
        unreachableServers = failed
        // Eine eigene Reihe pro gewählter Mediathek, benannt nach der Mediathek (z. B. "Neu in Filme 4K")
        val newRows = mutableListOf<PlexRow>()
        val chosen = sections(servers).filter { isNewSection(it) && (it.type == "movie" || it.type == "show") }
        val sameName = chosen.groupBy { it.title }.filterValues { it.size > 1 }.keys
        // Reihenfolge: Filme vor Serien, innerhalb davon 4K-Mediatheken zuerst
        val ordered = chosen.sortedWith(compareBy(
            { if (it.type == "movie") 0 else 1 },
            { if (it.title.lowercase().contains("4k")) 0 else 1 },
            { it.title.lowercase() }
        ))
        for (sec in ordered) {
            try {
                val is4k = sec.title.lowercase().contains("4k")
                val items = list(sec.server, "/library/sections/${sec.key}/recentlyAdded")
                    .map { if (is4k && it.resolution.isEmpty()) it.copy(resolution = "4K") else it }
                val name = sec.title + if (sec.title in sameName) " (${sec.server.name})" else ""
                if (items.isNotEmpty()) newRows += PlexRow("Neu in $name", items, landscape = true, resume = false)
            } catch (e: Exception) {
                logW(e)
            }
        }
        val rows = mutableListOf<PlexRow>()
        if (onDeck.isNotEmpty()) rows += PlexRow("Weiterschauen", onDeck, landscape = true, resume = true)
        rows += newRows
        if (recent.isNotEmpty()) rows += PlexRow("Zuletzt hinzugefügt", recent, landscape = true, resume = false)
        val watch = loadWatchlist()
        if (watch.isNotEmpty()) rows += PlexRow("Watchlist", watch, landscape = true, resume = false)
        rows
    }

    // ---------- Filme / Serien ----------

    /** type = "movie" oder "show". Liefert (neu hinzugefügt, alle Titel A–Z). */
    suspend fun loadLibrary(servers: List<PlexServer>, type: String): Pair<List<PlexItem>, List<PlexItem>> = withContext(Dispatchers.IO) {
        val all = mutableListOf<PlexItem>()
        val recent = mutableListOf<PlexItem>()
        for (sec in sections(servers).filter { it.type == type }) {
            try {
                // Serien haben selbst keine Qualitätsangabe: aus einer 4K-Mediathek gilt 4K als Hinweis
                val is4k = sec.title.lowercase().contains("4k")
                fun hint(i: PlexItem) = if (is4k && i.resolution.isEmpty()) i.copy(resolution = "4K") else i
                all += list(sec.server, "/library/sections/${sec.key}/all?sort=titleSort", size = 10000).map { hint(it) }
                recent += list(sec.server, "/library/sections/${sec.key}/recentlyAdded", size = 20).map { hint(it) }
            } catch (e: Exception) {
                logW(e)
            }
        }
        val newest = dedupe(recent.sortedByDescending { it.addedAt }).take(20)
        val sorted = dedupe(all).sortedBy { it.titleSort.lowercase(Locale.GERMANY) }
        Pair(newest, sorted)
    }

    /** Nur eine Mediathek laden (für die Auswahl auf den Seiten Filme und Serien). id = "serverId:key" */
    suspend fun loadSection(servers: List<PlexServer>, id: String): Pair<List<PlexItem>, List<PlexItem>> = withContext(Dispatchers.IO) {
        val sec = sections(servers).firstOrNull { "${it.server.id}:${it.key}" == id } ?: return@withContext Pair(emptyList(), emptyList())
        val is4k = sec.title.lowercase().contains("4k")
        fun hint(i: PlexItem) = if (is4k && i.resolution.isEmpty()) i.copy(resolution = "4K") else i
        val all = list(sec.server, "/library/sections/${sec.key}/all?sort=titleSort", size = 10000).map { hint(it) }
        val recent = list(sec.server, "/library/sections/${sec.key}/recentlyAdded", size = 20).map { hint(it) }
        Pair(recent, all.sortedBy { it.titleSort.lowercase(Locale.GERMANY) })
    }

    /** Qualität und Ton einer Serie/Staffel anhand der ersten Folge. */
    suspend fun leafMedia(item: PlexItem, servers: List<PlexServer>): Pair<String, String>? = withContext(Dispatchers.IO) {
        val s = servers.firstOrNull { it.id == item.serverId } ?: return@withContext null
        try {
            val e = list(s, "/library/metadata/${item.ratingKey}/allLeaves", size = 1).firstOrNull() ?: return@withContext null
            Pair(e.resolution, e.audio)
        } catch (ex: Exception) {
            null
        }
    }

    // ---------- Watchlist ----------

    private fun loadWatchlist(): List<PlexItem> {
        val token = userToken ?: return emptyList()
        return try {
            val (code, body) = http(
                "GET",
                "https://discover.provider.plex.tv/library/sections/watchlist/all?X-Plex-Container-Start=0&X-Plex-Container-Size=30&includeImages=1",
                headers(token)
            )
            if (code !in 200..299) return emptyList()
            val arr = JSONObject(body).optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: return emptyList()
            (0 until arr.length()).map {
                val m = arr.getJSONObject(it)
                PlexItem(
                    serverId = "",
                    ratingKey = m.optString("ratingKey"),
                    type = m.optString("type"),
                    title = m.optString("title"),
                    subtitle = "",
                    year = m.optInt("year").let { y -> if (y > 0) y.toString() else "" },
                    durationMs = m.optLong("duration"),
                    viewOffsetMs = 0,
                    posterUrl = m.optString("thumb").ifEmpty { null },
                    landscapeUrl = m.optString("art").ifEmpty { m.optString("thumb") }.ifEmpty { null },
                    backdropUrl = m.optString("art").ifEmpty { null },
                    resolution = "",
                    audio = "",
                    summary = m.optString("summary"),
                    guid = m.optString("guid"),
                    fromWatchlist = true,
                    contentRating = m.optString("contentRating").substringAfterLast('/'),
                    genres = tags(m, "Genre", 2)
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun resolveOnServer(item: PlexItem, servers: List<PlexServer>): PlexItem? = withContext(Dispatchers.IO) {
        val guid = item.guid ?: return@withContext null
        for (s in servers) {
            try {
                val found = list(s, "/library/all?guid=${enc(guid)}")
                if (found.isNotEmpty()) return@withContext found.first()
            } catch (e: Exception) {
                logW(e)
            }
        }
        null
    }

    // ---------- Zwischenspeicher ----------

    fun saveServers(servers: List<PlexServer>) {
        val arr = JSONArray()
        servers.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("base", it.base).put("token", it.token).put("kind", it.kind))
        }
        prefs.edit().putString("servers", arr.toString()).apply()
    }

    fun loadServers(): List<PlexServer> = try {
        val arr = JSONArray(prefs.getString("servers", "[]"))
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            PlexServer(o.getString("id"), o.getString("name"), o.getString("base"), o.getString("token"), o.optString("kind"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun itemToJson(i: PlexItem): JSONObject = JSONObject()
        .put("serverId", i.serverId).put("ratingKey", i.ratingKey).put("type", i.type)
        .put("title", i.title).put("subtitle", i.subtitle).put("year", i.year)
        .put("durationMs", i.durationMs).put("viewOffsetMs", i.viewOffsetMs)
        .put("posterUrl", i.posterUrl ?: "").put("landscapeUrl", i.landscapeUrl ?: "").put("backdropUrl", i.backdropUrl ?: "")
        .put("resolution", i.resolution).put("audio", i.audio).put("summary", i.summary)
        .put("guid", i.guid ?: "").put("fromWatchlist", i.fromWatchlist)
        .put("logoUrl", i.logoUrl ?: "").put("contentRating", i.contentRating).put("genres", i.genres)
        .put("rating", i.rating).put("titleSort", i.titleSort).put("addedAt", i.addedAt)

    private fun itemFromJson(o: JSONObject): PlexItem = PlexItem(
        serverId = o.optString("serverId"), ratingKey = o.optString("ratingKey"), type = o.optString("type"),
        title = o.optString("title"), subtitle = o.optString("subtitle"), year = o.optString("year"),
        durationMs = o.optLong("durationMs"), viewOffsetMs = o.optLong("viewOffsetMs"),
        posterUrl = o.optString("posterUrl").ifEmpty { null },
        landscapeUrl = o.optString("landscapeUrl").ifEmpty { null },
        backdropUrl = o.optString("backdropUrl").ifEmpty { null },
        resolution = o.optString("resolution"), audio = o.optString("audio"), summary = o.optString("summary"),
        guid = o.optString("guid").ifEmpty { null }, fromWatchlist = o.optBoolean("fromWatchlist"),
        logoUrl = o.optString("logoUrl").ifEmpty { null }, contentRating = o.optString("contentRating"),
        genres = o.optString("genres"), rating = o.optString("rating"), titleSort = o.optString("titleSort"),
        addedAt = o.optLong("addedAt")
    )

    private fun itemsToJson(items: List<PlexItem>): JSONArray = JSONArray().also { a -> items.forEach { a.put(itemToJson(it)) } }
    private fun itemsFromJson(a: JSONArray): List<PlexItem> = (0 until a.length()).map { itemFromJson(a.getJSONObject(it)) }

    fun saveCache(rows: List<PlexRow>) = saveRowsFile("rows_v4.json", rows)

    fun loadCache(): List<PlexRow> = loadRowsFile("rows_v4.json")

    fun saveRowsFile(name: String, rows: List<PlexRow>) {
        try {
            val arr = JSONArray()
            rows.forEach { r ->
                arr.put(JSONObject().put("title", r.title).put("landscape", r.landscape).put("resume", r.resume).put("items", itemsToJson(r.items)))
            }
            File(filesDir, name).writeText(arr.toString())
        } catch (e: Exception) {
            logW(e)
        }
    }

    fun loadRowsFile(name: String): List<PlexRow> = try {
        val f = File(filesDir, name)
        if (!f.exists()) emptyList() else {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { idx ->
                val o = arr.getJSONObject(idx)
                PlexRow(o.getString("title"), itemsFromJson(o.getJSONArray("items")), o.optBoolean("landscape"), o.optBoolean("resume"))
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    fun saveLibraryCache(type: String, newest: List<PlexItem>, all: List<PlexItem>) {
        try {
            val o = JSONObject().put("newest", itemsToJson(newest)).put("all", itemsToJson(all))
            File(filesDir, "library_$type.json").writeText(o.toString())
        } catch (e: Exception) {
            logW(e)
        }
    }

    fun loadLibraryCache(type: String): Pair<List<PlexItem>, List<PlexItem>> = try {
        val f = File(filesDir, "library_$type.json")
        if (!f.exists()) Pair(emptyList(), emptyList()) else {
            val o = JSONObject(f.readText())
            Pair(itemsFromJson(o.getJSONArray("newest")), itemsFromJson(o.getJSONArray("all")))
        }
    } catch (e: Exception) {
        Pair(emptyList(), emptyList())
    }

    // ---------- Links in die Plex-App ----------

    fun playUri(item: PlexItem): String {
        val inner = "server://${item.serverId}/com.plexapp.plugins.library/library/metadata/${item.ratingKey}"
        return "plex://watch/video?uri=${enc(inner)}"
    }

    fun detailsUri(item: PlexItem): String {
        val tv = if (item.type == "show") "tv/" else ""
        return "plex://libraries/${enc(item.serverId)}/unmatched/$tv${enc("/library/metadata/${item.ratingKey}")}"
    }
}
