package com.luc4n3x.levyra.data.yandex

import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class YandexMusicClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(YandexResilientDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    suspend fun startDeviceAuth(): YandexDeviceCode = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("device_id", UUID.randomUUID().toString().replace("-", ""))
            .add("device_name", "Levyra")
            .build()

        val urls = listOf(
            "https://oauth.yandex.ru/device/code",
            "https://oauth.yandex.com/device/code"
        )

        var lastException: Exception? = null
        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()

                return@withContext httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Yandex device code error: ${response.code}")
                    val json = JSONObject(response.body?.string().orEmpty())
                    YandexDeviceCode(
                        deviceCode = json.getString("device_code"),
                        userCode = json.getString("user_code"),
                        verificationUrl = json.optString("verification_url", "https://ya.ru/device"),
                        expiresIn = json.optInt("expires_in", 300),
                        interval = json.optInt("interval", 5)
                    )
                }
            } catch (e: Exception) {
                lastException = e
            }
        }
        throw lastException ?: IOException("Failed to reach Yandex OAuth servers")
    }

    suspend fun pollDeviceAuth(deviceCode: String): String? = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("grant_type", "device_code")
            .add("code", deviceCode)
            .add("client_id", CLIENT_ID)
            .add("client_secret", CLIENT_SECRET)
            .build()

        val urls = listOf(
            "https://oauth.yandex.ru/token",
            "https://oauth.yandex.com/token"
        )

        var lastException: Exception? = null
        for (url in urls) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()

                return@withContext httpClient.newCall(request).execute().use { response ->
                    val json = JSONObject(response.body?.string().orEmpty())
                    if (response.isSuccessful) {
                        return@use json.optString("access_token").takeIf { it.isNotBlank() }
                    }
                    val error = json.optString("error")
                    if (error == "authorization_pending") return@use null
                    if (error == "slow_down") return@use null
                    throw IOException("Yandex auth error: $error (${json.optString("error_description")})")
                }
            } catch (e: Exception) {
                if (e.message?.contains("authorization_pending") == true || e.message?.contains("slow_down") == true) {
                    return@withContext null
                }
                lastException = e
            }
        }
        throw lastException ?: IOException("Failed to poll Yandex OAuth")
    }

    suspend fun fetchAccount(token: String): YandexAccount = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://api.music.yandex.net/account/status")
            .header("Authorization", "OAuth $token")
            .header("User-Agent", "Yandex-Music-API")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Failed to fetch Yandex account: ${response.code}")
            val json = JSONObject(response.body?.string().orEmpty())
            val result = json.optJSONObject("result") ?: JSONObject()
            val accountObj = result.optJSONObject("account") ?: JSONObject()
            val plusObj = result.optJSONObject("plus") ?: JSONObject()
            val uid = accountObj.optString("uid")
            val login = accountObj.optString("login")
            val displayName = accountObj.optString("displayName").ifBlank {
                "${accountObj.optString("firstName")} ${accountObj.optString("secondName")}".trim()
            }.ifBlank { login }

            val avatarUri = accountObj.optString("avatarUrl")
            val avatarUrl = if (avatarUri.isNotBlank()) {
                if (avatarUri.startsWith("http")) avatarUri else "https://$avatarUri"
            } else ""

            YandexAccount(
                uid = uid,
                login = login,
                displayName = displayName,
                avatarUrl = avatarUrl,
                hasPlus = plusObj.optBoolean("hasPlus", false)
            )
        }
    }

    suspend fun search(query: String, token: String? = null): List<YandexTrack> = withContext(Dispatchers.IO) {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val builder = Request.Builder()
            .url("https://api.music.yandex.net/search?type=track&nocorrect=false&text=$encodedQuery&page=0")
            .header("User-Agent", "Yandex-Music-API")
            .get()

        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "OAuth $token")
        }

        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList()
            val json = JSONObject(response.body?.string().orEmpty())
            val tracksObj = json.optJSONObject("result")?.optJSONObject("tracks") ?: return@use emptyList()
            val results = tracksObj.optJSONArray("results") ?: return@use emptyList()
            val list = mutableListOf<YandexTrack>()
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                parseTrackItem(item)?.let { list.add(it) }
            }
            list
        }
    }

    /**
     * The user's liked tracks, fully hydrated. `/users/{uid}/likes/tracks` returns ids only, so
     * the ids are batched through `/tracks` for metadata. Order is preserved. A blank [token] or
     * [uid] yields an empty list rather than an error, so a signed-out state degrades quietly.
     */
    suspend fun likedTracks(uid: String, token: String?): List<YandexTrack> = withContext(Dispatchers.IO) {
        if (uid.isBlank() || token.isNullOrBlank()) return@withContext emptyList()
        val ids = authedGet("https://api.music.yandex.net/users/${enc(uid)}/likes/tracks", token)
            ?.let(::parseLikedTrackIds).orEmpty()
        if (ids.isEmpty()) return@withContext emptyList()
        tracksByIds(ids, token)
    }

    /** Add a track to user's likes on Yandex Music servers. */
    suspend fun likeTrack(uid: String, trackId: String, token: String?): Boolean = withContext(Dispatchers.IO) {
        if (uid.isBlank() || token.isNullOrBlank() || trackId.isBlank()) return@withContext false
        val body = FormBody.Builder().add("track-ids", trackId).build()
        val url = "https://api.music.yandex.net/users/${enc(uid)}/likes/tracks/add-multiple"
        authedPost(url, body, token) != null
    }

    /** Remove a track from user's likes on Yandex Music servers. */
    suspend fun unlikeTrack(uid: String, trackId: String, token: String?): Boolean = withContext(Dispatchers.IO) {
        if (uid.isBlank() || token.isNullOrBlank() || trackId.isBlank()) return@withContext false
        val body = FormBody.Builder().add("track-ids", trackId).build()
        val url = "https://api.music.yandex.net/users/${enc(uid)}/likes/tracks/remove"
        authedPost(url, body, token) != null
    }

    /** Batch-fetch full track metadata for [ids] via POST `/tracks`, chunked and fetched in parallel. */
    suspend fun tracksByIds(ids: List<String>, token: String?): List<YandexTrack> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val chunkResults = coroutineScope {
            ids.chunked(TRACK_BATCH_SIZE).map { chunk ->
                async {
                    val body = FormBody.Builder().add("track-ids", chunk.joinToString(",")).build()
                    val builder = Request.Builder()
                        .url("https://api.music.yandex.net/tracks")
                        .header("User-Agent", "Yandex-Music-API")
                        .post(body)
                    if (!token.isNullOrBlank()) builder.header("Authorization", "OAuth $token")
                    httpClient.newCall(builder.build()).execute().use { response ->
                        if (!response.isSuccessful) emptyList() else parseTrackArray(response.body?.string().orEmpty())
                    }
                }
            }.awaitAll()
        }
        val byId = HashMap<String, YandexTrack>()
        chunkResults.forEach { chunk -> chunk.forEach { byId[it.id] = it } }
        // Preserve the requested order; drop ids the server did not return (unavailable tracks).
        ids.mapNotNull { byId[it] }
    }

    /** The user's own and saved playlists (headers only; tracks are fetched by [playlistTracks]). */
    suspend fun userPlaylists(uid: String, token: String?): List<YandexPlaylist> = withContext(Dispatchers.IO) {
        if (uid.isBlank() || token.isNullOrBlank()) return@withContext emptyList()
        authedGet("https://api.music.yandex.net/users/${enc(uid)}/playlists/list", token)
            ?.let(::parsePlaylists).orEmpty()
    }

    /** Tracks of one playlist. Uses the embedded track objects when present, batching any id-only entries. */
    suspend fun playlistTracks(uid: String, kind: String, token: String?): List<YandexTrack> = withContext(Dispatchers.IO) {
        if (uid.isBlank() || kind.isBlank() || token.isNullOrBlank()) return@withContext emptyList()
        val body = authedGet("https://api.music.yandex.net/users/${enc(uid)}/playlists/${enc(kind)}", token)
            ?: return@withContext emptyList()
        val parsed = parsePlaylistTracks(body)
        if (parsed.missingIds.isEmpty()) return@withContext parsed.tracks
        // Some entries carried only an id; hydrate them and splice back in original position.
        val hydrated = tracksByIds(parsed.missingIds, token).associateBy { it.id }
        parsed.ordered.mapNotNull { entry ->
            when (entry) {
                is PlaylistEntry.Full -> entry.track
                is PlaylistEntry.IdOnly -> hydrated[entry.id]
            }
        }
    }

    /**
     * A batch of tracks from a rotor station (e.g. "user:onyourwave" — «Моя волна»). [queue] is the
     * id of the last track already played; passing it asks rotor for the continuation, which backs
     * the endless autoplay wave. Returns empty when signed out.
     */
    suspend fun rotorStationTracks(
        stationId: String,
        token: String?,
        queue: String? = null
    ): List<YandexTrack> = withContext(Dispatchers.IO) {
        if (token.isNullOrBlank()) return@withContext emptyList()
        val base = "https://api.music.yandex.net/rotor/station/${enc(stationId)}/tracks?settings2=true"
        val url = if (!queue.isNullOrBlank()) "$base&queue=${enc(queue)}" else base
        authedGet(url, token)?.let(::parseRotorSequence).orEmpty()
    }

    suspend fun searchAll(query: String, token: String? = null): YandexSearchAll = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext YandexSearchAll(emptyList(), emptyList(), emptyList(), emptyList())
        val url = "https://api.music.yandex.net/search?type=all&nocorrect=false&text=${enc(query)}&page=0"
        authedGet(url, token)?.let(::parseSearchAll)
            ?: YandexSearchAll(emptyList(), emptyList(), emptyList(), emptyList())
    }

    suspend fun similarTracks(trackId: String, token: String?): List<YandexTrack> = withContext(Dispatchers.IO) {
        if (trackId.isBlank()) return@withContext emptyList()
        val url = "https://api.music.yandex.net/tracks/${enc(trackId)}/similar"
        authedGet(url, token)?.let(::parseSimilarTracks).orEmpty()
    }

    suspend fun albumWithTracks(albumId: String, token: String?): YandexAlbumDetail? = withContext(Dispatchers.IO) {
        if (albumId.isBlank()) return@withContext null
        val url = "https://api.music.yandex.net/albums/${enc(albumId)}/with-tracks"
        authedGet(url, token)?.let(::parseAlbumWithTracks)
    }

    suspend fun artistBriefInfo(artistId: String, token: String?): YandexArtistBrief? = withContext(Dispatchers.IO) {
        if (artistId.isBlank()) return@withContext null
        val url = "https://api.music.yandex.net/artists/${enc(artistId)}/brief-info"
        authedGet(url, token)?.let(::parseArtistBriefInfo)
    }

    suspend fun likedArtists(uid: String, token: String?): List<YandexArtist> = withContext(Dispatchers.IO) {
        if (uid.isBlank() || token.isNullOrBlank()) return@withContext emptyList()
        val url = "https://api.music.yandex.net/users/${enc(uid)}/likes/artists"
        authedGet(url, token)?.let(::parseLikedArtists).orEmpty()
    }

    suspend fun likedAlbums(uid: String, token: String?): List<YandexAlbum> = withContext(Dispatchers.IO) {
        if (uid.isBlank() || token.isNullOrBlank()) return@withContext emptyList()
        val url = "https://api.music.yandex.net/users/${enc(uid)}/likes/albums"
        authedGet(url, token)?.let(::parseLikedAlbums).orEmpty()
    }

    /** Full playlist header plus hydrated tracks for `/users/{uid}/playlists/{kind}`. */
    suspend fun playlistWithTracks(
        uid: String,
        kind: String,
        token: String?
    ): Pair<YandexPlaylist, List<YandexTrack>>? = withContext(Dispatchers.IO) {
        if (uid.isBlank() || kind.isBlank()) return@withContext null
        val body = authedGet("https://api.music.yandex.net/users/${enc(uid)}/playlists/${enc(kind)}", token)
            ?: return@withContext null
        val resultObj = runCatching { JSONObject(body).optJSONObject("result") }.getOrNull()
            ?: return@withContext null
        val header = parsePlaylistItem(resultObj) ?: YandexPlaylist(
            kind = kind,
            title = optNonNullString(resultObj, "title").ifBlank { "Плейлист" },
            trackCount = resultObj.optInt("trackCount", 0),
            coverUrl = "",
            ownerUid = uid
        )
        val parsed = parsePlaylistTracks(body)
        val tracks = if (parsed.missingIds.isEmpty()) {
            parsed.tracks
        } else {
            val hydrated = tracksByIds(parsed.missingIds, token).associateBy { it.id }
            parsed.ordered.mapNotNull { entry ->
                when (entry) {
                    is PlaylistEntry.Full -> entry.track
                    is PlaylistEntry.IdOnly -> hydrated[entry.id]
                }
            }
        }
        header to tracks
    }

    /** The personalized home feed (`/landing3`). Returns an empty landing when signed out. */
    suspend fun landing(token: String?): YandexLanding = withContext(Dispatchers.IO) {
        if (token.isNullOrBlank()) return@withContext YandexLanding()
        val url = "https://api.music.yandex.net/landing3?blocks=personalplaylists,chart,new-releases,new-playlists"
        authedGet(url, token)?.let(::parseLanding) ?: YandexLanding()
    }

    private fun authedGet(url: String, token: String?): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Yandex-Music-API")
            .get()
        if (!token.isNullOrBlank()) builder.header("Authorization", "OAuth $token")
        return httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    }

    private fun authedPost(url: String, body: RequestBody, token: String?): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Yandex-Music-API")
            .post(body)
        if (!token.isNullOrBlank()) builder.header("Authorization", "OAuth $token")
        return httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    suspend fun resolveStreamUrl(trackId: String, token: String? = null): String? = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url("https://api.music.yandex.net/tracks/${URLEncoder.encode(trackId, "UTF-8")}/download-info")
            .header("User-Agent", "Yandex-Music-API")
            .get()

        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "OAuth $token")
        }

        val downloadInfoUrl = httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val json = JSONObject(response.body?.string().orEmpty())
            val results = json.optJSONArray("result") ?: return@use null
            var bestUrl: String? = null
            var maxBitrate = -1
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val codec = item.optString("codec")
                val bitrate = item.optInt("bitrateInKbps", 0)
                val url = item.optString("downloadInfoUrl")
                val isDirect = item.optBoolean("direct", false)
                val isPreview = item.optBoolean("preview", false)

                if (codec.equals("mp3", ignoreCase = true) && !isPreview) {
                    if (isDirect && url.isNotBlank()) return@use url
                    if (bitrate > maxBitrate) {
                        maxBitrate = bitrate
                        bestUrl = url
                    }
                }
            }
            bestUrl
        } ?: return@withContext null

        val xmlRequest = Request.Builder().url(downloadInfoUrl).get().build()
        httpClient.newCall(xmlRequest).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val xml = response.body?.string().orEmpty()
            val host = extractXmlTag(xml, "host") ?: return@use null
            val path = extractXmlTag(xml, "path") ?: return@use null
            val ts = extractXmlTag(xml, "ts") ?: return@use null
            val salt = extractXmlTag(xml, "s") ?: return@use null

            val signTarget = SIGN_SECRET + path.removePrefix("/") + salt
            val md5Digest = MessageDigest.getInstance("MD5").digest(signTarget.toByteArray(Charsets.UTF_8))
            val signature = md5Digest.joinToString("") { "%02x".format(it) }

            "https://$host/get-mp3/$signature/$ts$path?track-id=$trackId&play=false"
        }
    }

    private fun extractXmlTag(xml: String, tag: String): String? {
        val matcher = Pattern.compile("<$tag>(.*?)</$tag>").matcher(xml)
        return if (matcher.find()) matcher.group(1) else null
    }

    companion object {
        const val CLIENT_ID = "23cabbbdc6cd418abb4b39c32c41195d"
        const val CLIENT_SECRET = "53bc75238f0c4d08a118e51fe9203300"
        const val SIGN_SECRET = "XGRlBW9FXlekgbPrRHuSiA"
        private const val TRACK_BATCH_SIZE = 150
    }
}

internal fun formatCoverUri(coverUri: String?, size: String = "400x400"): String {
    val clean = coverUri?.trim().orEmpty()
    if (clean.isBlank() || clean.equals("null", ignoreCase = true)) return ""
    val sized = clean.replace("%%", size)
    return when {
        sized.startsWith("https://", ignoreCase = true) || sized.startsWith("http://", ignoreCase = true) -> sized
        sized.startsWith("//") -> "https:$sized"
        else -> "https://$sized"
    }
}

private fun jsonIdString(obj: JSONObject?, key: String): String {
    if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
    return obj.opt(key)?.toString()?.trim().orEmpty()
}

private fun optNonNullString(obj: JSONObject?, key: String): String {
    if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
    return obj.optString(key).trim()
}

private fun extractPlaylistCoverUri(obj: JSONObject?): String {
    if (obj == null) return ""
    val coverObj = obj.optJSONObject("cover")
    val direct = optNonNullString(coverObj, "uri")
    if (direct.isNotBlank()) return direct
    val itemsUri = coverObj?.optJSONArray("itemsUri")
    if (itemsUri != null) {
        for (i in 0 until itemsUri.length()) {
            val candidate = itemsUri.optString(i).trim()
            if (candidate.isNotBlank() && !candidate.equals("null", ignoreCase = true)) {
                return candidate
            }
        }
    }
    return optNonNullString(obj, "ogImage")
}

/**
 * Map one Yandex track JSON object (shared by search `result.tracks.results[]`, batch `/tracks`
 * `result[]`, and playlist `result.tracks[].track`) to a [YandexTrack]. Returns null when the
 * object has no usable id.
 */
internal fun parseTrackItem(item: JSONObject): YandexTrack? {
    val id = jsonIdString(item, "id").ifBlank { jsonIdString(item, "realId") }
    if (id.isBlank()) return null
    val artistsArr = item.optJSONArray("artists") ?: JSONArray()
    val artists = mutableListOf<String>()
    val artistIds = mutableListOf<String>()
    for (a in 0 until artistsArr.length()) {
        val artistObj = artistsArr.optJSONObject(a) ?: continue
        optNonNullString(artistObj, "name").takeIf { it.isNotBlank() }?.let(artists::add)
        jsonIdString(artistObj, "id").takeIf { it.isNotBlank() }?.let(artistIds::add)
    }
    val artist = if (artists.isNotEmpty()) artists.joinToString(", ") else "Неизвестный исполнитель"
    val albumsArr = item.optJSONArray("albums") ?: JSONArray()
    val firstAlbum = albumsArr.optJSONObject(0)
    val album = optNonNullString(firstAlbum, "title").ifBlank { "Без альбома" }
    val albumId = jsonIdString(firstAlbum, "id")
    val genre = optNonNullString(firstAlbum, "genre").ifBlank { optNonNullString(item, "genre") }
    val year = firstAlbum?.optInt("year", 0)?.takeIf { it > 0 }
        ?: item.optInt("year", 0).takeIf { it > 0 }
    val explicit = optNonNullString(item, "contentWarning").equals("explicit", ignoreCase = true) ||
        item.optBoolean("explicit", false)
    val coverUri = optNonNullString(item, "coverUri").ifBlank {
        optNonNullString(firstAlbum, "coverUri")
    }
    val coverUrl = formatCoverUri(coverUri)
    return YandexTrack(
        id = id,
        title = optNonNullString(item, "title"),
        artist = artist,
        album = album,
        durationMs = item.optLong("durationMs", 0L),
        coverUrl = coverUrl,
        available = item.optBoolean("available", true),
        artistIds = artistIds,
        albumId = albumId,
        genre = genre,
        year = year,
        explicit = explicit
    )
}

internal fun parseAlbumItem(item: JSONObject): YandexAlbum? {
    val id = jsonIdString(item, "id")
    if (id.isBlank()) return null
    val title = optNonNullString(item, "title")
    if (title.isBlank()) return null
    val artistsArr = item.optJSONArray("artists") ?: JSONArray()
    val artistNames = mutableListOf<String>()
    var primaryArtistId = ""
    for (i in 0 until artistsArr.length()) {
        val artistObj = artistsArr.optJSONObject(i) ?: continue
        val name = optNonNullString(artistObj, "name")
        if (name.isNotBlank()) artistNames.add(name)
        if (primaryArtistId.isBlank()) {
            primaryArtistId = jsonIdString(artistObj, "id")
        }
    }
    val coverUri = optNonNullString(item, "coverUri").ifBlank { optNonNullString(item, "ogImage") }
    val coverUrl = formatCoverUri(coverUri).takeIf { it.isNotBlank() }
    return YandexAlbum(
        id = id,
        title = title,
        artist = artistNames.joinToString(", "),
        artistId = primaryArtistId,
        coverUrl = coverUrl,
        year = item.optInt("year", 0).takeIf { it > 0 },
        genre = optNonNullString(item, "genre"),
        trackCount = item.optInt("trackCount", 0),
        releaseDate = optNonNullString(item, "releaseDate"),
        type = optNonNullString(item, "type").ifBlank { optNonNullString(item, "metaType") }
    )
}

internal fun parseArtistItem(item: JSONObject): YandexArtist? {
    val id = jsonIdString(item, "id")
    val name = optNonNullString(item, "name")
    if (id.isBlank() || name.isBlank()) return null
    val coverUri = optNonNullString(item.optJSONObject("cover"), "uri")
        .ifBlank { optNonNullString(item, "coverUri") }
        .ifBlank { optNonNullString(item, "ogImage") }
    val genresArr = item.optJSONArray("genres") ?: JSONArray()
    val genres = buildList {
        for (i in 0 until genresArr.length()) {
            val genre = genresArr.optString(i).trim()
            if (genre.isNotBlank() && !genre.equals("null", ignoreCase = true)) add(genre)
        }
    }
    return YandexArtist(
        id = id,
        name = name,
        coverUrl = formatCoverUri(coverUri).takeIf { it.isNotBlank() },
        genres = genres
    )
}

internal fun parsePlaylistItem(item: JSONObject): YandexPlaylist? {
    val kind = jsonIdString(item, "kind")
    if (kind.isBlank()) return null
    val ownerObj = item.optJSONObject("owner")
    val ownerUid = jsonIdString(item, "uid").ifBlank { jsonIdString(ownerObj, "uid") }
    val ownerName = optNonNullString(ownerObj, "name").ifBlank { optNonNullString(ownerObj, "login") }
    return YandexPlaylist(
        kind = kind,
        title = optNonNullString(item, "title").ifBlank { "Плейлист" },
        trackCount = item.optInt("trackCount", 0),
        coverUrl = formatCoverUri(extractPlaylistCoverUri(item)),
        generatedType = optNonNullString(item, "generatedPlaylistType"),
        description = optNonNullString(item, "description"),
        ownerUid = ownerUid,
        ownerName = ownerName
    )
}

/** Parse the id-only track list from `/users/{uid}/likes/tracks`. */
internal fun parseLikedTrackIds(body: String): List<String> {
    val tracks = JSONObject(body)
        .optJSONObject("result")
        ?.optJSONObject("library")
        ?.optJSONArray("tracks")
        ?: return emptyList()
    return buildList {
        for (i in 0 until tracks.length()) {
            val obj = tracks.optJSONObject(i) ?: continue
            // Entries are {id, albumId, ...}; the track id alone is enough to batch-hydrate.
            obj.optString("id").takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }
}

/** Parse a batch `/tracks` response (`result` is a flat array of full track objects). */
internal fun parseTrackArray(body: String): List<YandexTrack> {
    val arr = JSONObject(body).optJSONArray("result") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseTrackItem)?.let { add(it) }
        }
    }
}

/** Parse `/users/{uid}/playlists/list` playlist headers. */
internal fun parsePlaylists(body: String): List<YandexPlaylist> {
    val arr = JSONObject(body).optJSONArray("result") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parsePlaylistItem)?.let(::add)
        }
    }
}

/** Parse `/tracks/{trackId}/similar` (`result.similarTracks[]`). */
internal fun parseSimilarTracks(body: String): List<YandexTrack> {
    val arr = runCatching {
        JSONObject(body).optJSONObject("result")?.optJSONArray("similarTracks")
    }.getOrNull() ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseTrackItem)?.let(::add)
        }
    }
}

/** Parse `/albums/{albumId}/with-tracks` (`result` album + flattened `volumes[][]`). */
internal fun parseAlbumWithTracks(body: String): YandexAlbumDetail? {
    val result = runCatching { JSONObject(body).optJSONObject("result") }.getOrNull() ?: return null
    val album = parseAlbumItem(result) ?: return null
    val volumes = result.optJSONArray("volumes") ?: JSONArray()
    val tracks = buildList {
        for (v in 0 until volumes.length()) {
            val volume = volumes.optJSONArray(v) ?: continue
            for (t in 0 until volume.length()) {
                val trackObj = volume.optJSONObject(t) ?: continue
                val parsed = parseTrackItem(trackObj) ?: continue
                add(
                    parsed.copy(
                        album = parsed.album.takeUnless { it == "Без альбома" } ?: album.title,
                        albumId = parsed.albumId.ifBlank { album.id },
                        coverUrl = parsed.coverUrl.ifBlank { album.coverUrl.orEmpty() },
                        genre = parsed.genre.ifBlank { album.genre },
                        year = parsed.year ?: album.year
                    )
                )
            }
        }
    }
    return YandexAlbumDetail(album = album, tracks = tracks)
}

/** Parse `/artists/{artistId}/brief-info`. */
internal fun parseArtistBriefInfo(body: String): YandexArtistBrief? {
    val result = runCatching { JSONObject(body).optJSONObject("result") }.getOrNull() ?: return null
    val artist = result.optJSONObject("artist")?.let(::parseArtistItem) ?: return null
    val popularTracks = buildList {
        val arr = result.optJSONArray("popularTracks") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseTrackItem)?.let(::add)
        }
    }
    val albums = buildList {
        val arr = result.optJSONArray("albums") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseAlbumItem)?.let { parsed ->
                add(
                    if (parsed.artist.isBlank()) {
                        parsed.copy(artist = artist.name, artistId = parsed.artistId.ifBlank { artist.id })
                    } else {
                        parsed
                    }
                )
            }
        }
    }
    val similarArtists = buildList {
        val arr = result.optJSONArray("similarArtists") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseArtistItem)?.let(::add)
        }
    }
    return YandexArtistBrief(
        artist = artist,
        popularTracks = popularTracks,
        albums = albums,
        similarArtists = similarArtists
    )
}

/** Parse `/users/{uid}/likes/artists`. */
internal fun parseLikedArtists(body: String): List<YandexArtist> {
    val arr = runCatching { JSONObject(body).optJSONArray("result") }.getOrNull() ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val artistObj = entry.optJSONObject("artist") ?: entry
            parseArtistItem(artistObj)?.let(::add)
        }
    }
}

/** Parse `/users/{uid}/likes/albums`. */
internal fun parseLikedAlbums(body: String): List<YandexAlbum> {
    val arr = runCatching { JSONObject(body).optJSONArray("result") }.getOrNull() ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val albumObj = entry.optJSONObject("album") ?: entry
            parseAlbumItem(albumObj)?.let(::add)
        }
    }
}

/** Parse `/search?type=all...` across tracks, albums, artists, and playlists. */
internal fun parseSearchAll(body: String): YandexSearchAll {
    val result = runCatching { JSONObject(body).optJSONObject("result") }.getOrNull()
        ?: return YandexSearchAll(emptyList(), emptyList(), emptyList(), emptyList())
    val tracks = buildList {
        val arr = result.optJSONObject("tracks")?.optJSONArray("results") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseTrackItem)?.let(::add)
        }
    }
    val albums = buildList {
        val arr = result.optJSONObject("albums")?.optJSONArray("results") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseAlbumItem)?.let(::add)
        }
    }
    val artists = buildList {
        val arr = result.optJSONObject("artists")?.optJSONArray("results") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parseArtistItem)?.let(::add)
        }
    }
    val playlists = buildList {
        val arr = result.optJSONObject("playlists")?.optJSONArray("results") ?: JSONArray()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::parsePlaylistItem)?.let(::add)
        }
    }
    return YandexSearchAll(
        tracks = tracks,
        albums = albums,
        artists = artists,
        playlists = playlists
    )
}

/**
 * Parse `/landing3` into [YandexLanding]. `result.blocks[]` each carry a `type` and `entities[]`;
 * entity payloads differ per block (chart wraps a track, playlist blocks carry a playlist object
 * — nested under `data` for personal playlists, new-releases wraps album objects).
 */
internal fun parseLanding(body: String): YandexLanding {
    val blocks = JSONObject(body).optJSONObject("result")?.optJSONArray("blocks")
        ?: return YandexLanding()
    val chart = mutableListOf<YandexTrack>()
    val personal = mutableListOf<YandexPlaylistRef>()
    val newPlaylists = mutableListOf<YandexPlaylistRef>()
    val newReleases = mutableListOf<YandexAlbum>()
    for (i in 0 until blocks.length()) {
        val block = blocks.optJSONObject(i) ?: continue
        val entities = block.optJSONArray("entities") ?: continue
        when (block.optString("type")) {
            "chart" -> for (e in 0 until entities.length()) {
                val track = entities.optJSONObject(e)?.optJSONObject("data")?.optJSONObject("track")
                track?.let(::parseTrackItem)?.let(chart::add)
            }
            "personal-playlists" -> for (e in 0 until entities.length()) {
                // Playlist object is nested one level deeper for personal playlists.
                val outer = entities.optJSONObject(e)?.optJSONObject("data")
                val inner = outer?.optJSONObject("data")
                playlistRef(inner, outer)?.let(personal::add)
            }
            "new-playlists" -> for (e in 0 until entities.length()) {
                playlistRef(entities.optJSONObject(e)?.optJSONObject("data"))?.let(newPlaylists::add)
            }
            "new-releases" -> for (e in 0 until entities.length()) {
                entities.optJSONObject(e)?.optJSONObject("data")?.let(::parseAlbumItem)?.let(newReleases::add)
            }
        }
    }
    return YandexLanding(
        chart = chart,
        personalPlaylists = personal,
        newPlaylists = newPlaylists,
        newReleases = newReleases
    )
}

private fun playlistRef(obj: JSONObject?, outer: JSONObject? = null): YandexPlaylistRef? {
    if (obj == null) return null
    val uid = jsonIdString(obj, "uid")
    val kind = jsonIdString(obj, "kind")
    if (uid.isBlank() || kind.isBlank()) return null
    val generatedType = optNonNullString(obj, "generatedPlaylistType")
        .ifBlank { optNonNullString(outer, "type") }
    val description = optNonNullString(obj, "description")
        .ifBlank { optNonNullString(outer, "description") }
    val coverUrl = formatCoverUri(extractPlaylistCoverUri(obj))
    return YandexPlaylistRef(
        uid = uid,
        kind = kind,
        title = optNonNullString(obj, "title").ifBlank { "Плейлист" },
        generatedType = generatedType,
        description = description,
        coverUrl = coverUrl
    )
}

/** Parse a rotor tracks response (`result.sequence[].track`) into tracks, in order. */
internal fun parseRotorSequence(body: String): List<YandexTrack> {
    val sequence = JSONObject(body).optJSONObject("result")?.optJSONArray("sequence")
        ?: return emptyList()
    return buildList {
        for (i in 0 until sequence.length()) {
            val track = sequence.optJSONObject(i)?.optJSONObject("track")
            track?.let(::parseTrackItem)?.let(::add)
        }
    }
}

/** One entry of a playlist's track list: either a fully embedded track or just an id to hydrate. */
internal sealed interface PlaylistEntry {
    data class Full(val track: YandexTrack) : PlaylistEntry
    data class IdOnly(val id: String) : PlaylistEntry
}

internal data class ParsedPlaylistTracks(val ordered: List<PlaylistEntry>) {
    val tracks: List<YandexTrack> get() = ordered.filterIsInstance<PlaylistEntry.Full>().map { it.track }
    val missingIds: List<String> get() = ordered.filterIsInstance<PlaylistEntry.IdOnly>().map { it.id }
}

/**
 * Parse `/users/{uid}/playlists/{kind}` into ordered entries. Each `result.tracks[]` element holds
 * either an embedded `track` object or, for lazily-loaded playlists, only a numeric `id`.
 */
internal fun parsePlaylistTracks(body: String): ParsedPlaylistTracks {
    val arr = JSONObject(body).optJSONObject("result")?.optJSONArray("tracks")
        ?: return ParsedPlaylistTracks(emptyList())
    val ordered = buildList {
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val embedded = entry.optJSONObject("track")
            if (embedded != null) {
                parseTrackItem(embedded)?.let { add(PlaylistEntry.Full(it)) }
            } else {
                val id = if (entry.has("id")) entry.get("id").toString() else entry.optString("trackId")
                id.takeIf { it.isNotBlank() }?.let { add(PlaylistEntry.IdOnly(it)) }
            }
        }
    }
    return ParsedPlaylistTracks(ordered)
}
