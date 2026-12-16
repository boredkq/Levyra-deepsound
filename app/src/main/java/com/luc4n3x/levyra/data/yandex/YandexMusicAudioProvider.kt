package com.luc4n3x.levyra.data.yandex

import com.luc4n3x.levyra.data.YoutubeMusicPlaylistDetail
import com.luc4n3x.levyra.data.hqaudio.AlternativeTrackCandidate
import com.luc4n3x.levyra.data.hqaudio.AudioQualityTier
import com.luc4n3x.levyra.data.hqaudio.HighQualityAudioProvider
import com.luc4n3x.levyra.data.hqaudio.ProviderFailure
import com.luc4n3x.levyra.data.hqaudio.ProviderLookupOutcome
import com.luc4n3x.levyra.data.hqaudio.ProviderSearchOutcome
import com.luc4n3x.levyra.data.hqaudio.ProviderStreamOutcome
import com.luc4n3x.levyra.data.hqaudio.ResolvedHighQualityStream
import com.luc4n3x.levyra.data.hqaudio.StreamRejection
import com.luc4n3x.levyra.data.runCatchingPreservingCancellation
import com.luc4n3x.levyra.domain.AlbumDetail
import com.luc4n3x.levyra.domain.AlbumHit
import com.luc4n3x.levyra.domain.ArtistHit
import com.luc4n3x.levyra.domain.ArtistProfile
import com.luc4n3x.levyra.domain.ArtistRelease
import com.luc4n3x.levyra.domain.HomeSection
import com.luc4n3x.levyra.domain.PlaylistHit
import com.luc4n3x.levyra.domain.ReleaseRadarEntry
import com.luc4n3x.levyra.domain.ReleaseType
import com.luc4n3x.levyra.domain.SearchResults
import com.luc4n3x.levyra.domain.Track
import com.luc4n3x.levyra.domain.releaseTypeFromProviderLabel
import com.luc4n3x.levyra.feature.providers.LevyraCatalogProvider
import com.luc4n3x.levyra.feature.providers.LevyraPlaybackProvider
import com.luc4n3x.levyra.feature.providers.LevyraProviderMissException
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class YandexMusicAudioProvider(
    private val client: YandexMusicClient,
    private val sessionStore: YandexMusicSessionStore,
    private val favoritesStore: com.luc4n3x.levyra.data.FavoritesStore? = null,
    private val playlistStore: com.luc4n3x.levyra.data.PlaylistStore? = null
) : HighQualityAudioProvider, LevyraCatalogProvider, LevyraPlaybackProvider,
    com.luc4n3x.levyra.feature.source.SourceLibraryProvider,
    com.luc4n3x.levyra.feature.source.SourceHomeProvider,
    com.luc4n3x.levyra.feature.source.SourceRadioProvider {

    override val id: String = PROVIDER_ID
    override val displayName: String = "Яндекс Музыка"
    override val priority: Int = 20

    override val sourceId: com.luc4n3x.levyra.feature.source.SourceId =
        com.luc4n3x.levyra.feature.source.SourceId.YANDEX

    // Per-origin dispatch: only ever handle Yandex-origin tracks.
    override fun owns(track: Track): Boolean =
        track.source == PROVIDER_ID || track.id.startsWith(TRACK_ID_PREFIX)

    private val token: String?
        get() = sessionStore.loadToken()

    fun isAuthorized(): Boolean = !token.isNullOrBlank()

    // Lightweight TTL cache for `/landing3` keyed by token so parallel home/explore/discovery
    // loaders share a single network round-trip.
    private val landingMutex = Mutex()
    @Volatile
    private var cachedLandingEntry: CachedLanding? = null

    fun invalidateCaches() {
        cachedLandingEntry = null
        streamCache.clear()
    }

    private suspend fun cachedLanding(currentToken: String): YandexLanding {
        val now = System.currentTimeMillis()
        cachedLandingEntry?.takeIf { it.token == currentToken && now - it.fetchedAtMs < LANDING_CACHE_TTL_MS }
            ?.let { return it.landing }
        return landingMutex.withLock {
            val lockedNow = System.currentTimeMillis()
            cachedLandingEntry?.takeIf {
                it.token == currentToken && lockedNow - it.fetchedAtMs < LANDING_CACHE_TTL_MS
            }?.let { return@withLock it.landing }

            val fresh = client.landing(currentToken)
            val hasData = fresh.chart.isNotEmpty() ||
                fresh.personalPlaylists.isNotEmpty() ||
                fresh.newPlaylists.isNotEmpty() ||
                fresh.newReleases.isNotEmpty()
            if (hasData) {
                cachedLandingEntry = CachedLanding(
                    token = currentToken,
                    landing = fresh,
                    fetchedAtMs = System.currentTimeMillis()
                )
            }
            fresh
        }
    }

    suspend fun likeTrack(trackId: String): Boolean {
        val currentToken = token ?: return false
        val uid = sessionStore.loadAccount()?.uid.orEmpty()
        if (uid.isBlank()) return false
        val rawId = trackId.removePrefix(TRACK_ID_PREFIX)
        return client.likeTrack(uid, rawId, currentToken)
    }

    suspend fun unlikeTrack(trackId: String): Boolean {
        val currentToken = token ?: return false
        val uid = sessionStore.loadAccount()?.uid.orEmpty()
        if (uid.isBlank()) return false
        val rawId = trackId.removePrefix(TRACK_ID_PREFIX)
        return client.unlikeTrack(uid, rawId, currentToken)
    }

    override suspend fun search(query: String, page: Int): ProviderSearchOutcome = try {
        val tracks = client.search(query, token)
        val candidates = tracks.map { track ->
            AlternativeTrackCandidate(
                providerId = id,
                providerTrackId = track.id,
                title = track.title,
                primaryArtists = listOf(track.artist),
                featuredArtists = emptyList(),
                album = track.album,
                durationSeconds = (track.durationMs / 1000).toInt(),
                explicit = track.explicit,
                offers320 = true,
                mediaToken = track.id
            )
        }
        ProviderSearchOutcome.Found(candidates)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ProviderSearchOutcome.Failed(ProviderFailure.NETWORK)
    }

    override suspend fun lookup(providerTrackId: String): ProviderLookupOutcome = try {
        val streamUrl = client.resolveStreamUrl(providerTrackId, token)
        if (streamUrl != null) {
            ProviderLookupOutcome.Found(
                AlternativeTrackCandidate(
                    providerId = id,
                    providerTrackId = providerTrackId,
                    title = "",
                    primaryArtists = emptyList(),
                    featuredArtists = emptyList(),
                    album = "",
                    durationSeconds = 0,
                    explicit = null,
                    offers320 = true,
                    mediaToken = providerTrackId
                )
            )
        } else {
            ProviderLookupOutcome.Missing
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ProviderLookupOutcome.Failed(ProviderFailure.NETWORK)
    }

    override suspend fun resolveStream(candidate: AlternativeTrackCandidate): ProviderStreamOutcome = try {
        val trackId = candidate.mediaToken.ifBlank { candidate.providerTrackId }
        val streamUrl = client.resolveStreamUrl(trackId, token)
        if (streamUrl != null) {
            ProviderStreamOutcome.Resolved(
                ResolvedHighQualityStream(
                    providerId = id,
                    providerTrackId = trackId,
                    url = streamUrl,
                    tier = AudioQualityTier.KBPS_320,
                    mimeType = "audio/mpeg",
                    container = "mp3",
                    codec = "mp3",
                    contentLength = 0L,
                    estimatedKbps = 320,
                    expiresAtMs = System.currentTimeMillis() + STREAM_TTL_MS
                )
            )
        } else {
            ProviderStreamOutcome.Unavailable(listOf(StreamRejection.NO_MEDIA))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ProviderStreamOutcome.Failed(ProviderFailure.NETWORK)
    }

    override suspend fun searchEverything(query: String, languageCode: String): SearchResults {
        val raw = client.searchAll(query, token)
        return withContext(Dispatchers.Default) {
            val songs = raw.tracks.map(::toDomainTrack)
            val albums = raw.albums.map(::toAlbumHit)
            val artists = raw.artists.map(::toArtistHit)
            val playlists = raw.playlists.map(::toPlaylistHit)
            SearchResults(
                topTrack = songs.firstOrNull(),
                songs = songs,
                artists = artists,
                albums = albums,
                playlists = playlists
            )
        }
    }

    override suspend fun loadLibrary(): com.luc4n3x.levyra.feature.source.SourceLibrary {
        val currentToken = token ?: return com.luc4n3x.levyra.feature.source.SourceLibrary()
        val uid = sessionStore.loadAccount()?.uid.orEmpty()
        if (uid.isBlank()) return com.luc4n3x.levyra.feature.source.SourceLibrary()

        // Fetch (network, on IO inside the client) the likes and the playlist headers only, in
        // parallel. Playlist tracks are loaded lazily by [loadPlaylistTracks] when a playlist is
        // opened, so a large library (thousands of likes, many playlists) does not stall on connect.
        val (likes, playlistHeaders) = coroutineScope {
            val likesDeferred = async {
                runCatchingPreservingCancellation { client.likedTracks(uid, currentToken) }.getOrDefault(emptyList())
            }
            val playlistsDeferred = async {
                runCatchingPreservingCancellation { client.userPlaylists(uid, currentToken) }.getOrDefault(emptyList())
            }
            likesDeferred.await() to playlistsDeferred.await()
        }
        return withContext(Dispatchers.Default) {
            com.luc4n3x.levyra.feature.source.SourceLibrary(
                favorites = likes.map(::toDomainTrack),
                playlists = playlistHeaders.map { yp ->
                    com.luc4n3x.levyra.domain.Playlist(
                        id = "$PLAYLIST_ID_PREFIX${yp.kind}",
                        name = yp.title,
                        coverUrl = yp.coverUrl,
                        tracks = emptyList(),
                        createdAt = 0L,
                        updatedAt = 0L,
                        remoteTrackCount = yp.trackCount
                    )
                }
            )
        }
    }

    /**
     * Lazily load the tracks of a Yandex playlist (id "yandex:playlist:<kind>" or
     * "yandex:playlist:<uid>:<kind>").
     */
    suspend fun loadPlaylistTracks(playlistId: String): List<Track> {
        val currentToken = token ?: return emptyList()
        val (uid, kind) = parsePlaylistUidAndKind(playlistId) ?: return emptyList()
        val tracks = runCatchingPreservingCancellation {
            client.playlistTracks(uid, kind, currentToken)
        }.getOrDefault(emptyList())
        return withContext(Dispatchers.Default) { tracks.map(::toDomainTrack) }
    }

    override suspend fun loadHomeSections(): List<HomeSection> {
        val currentToken = token ?: return emptyList()
        val landing = runCatchingPreservingCancellation { cachedLanding(currentToken) }
            .getOrNull() ?: return emptyList()
        val sections = mutableListOf<HomeSection>()
        if (landing.chart.isNotEmpty()) {
            val chart = withContext(Dispatchers.Default) { landing.chart.map(::toDomainTrack) }
            sections.add(HomeSection("Чарт", chart))
        }
        // Personal + new editorial playlists become one track shelf each (titles from the feed).
        // Fetch all playlists' tracks in parallel; keep the feed order for the shelves.
        val refs = landing.personalPlaylists + landing.newPlaylists
        val playlistTrackLists = coroutineScope {
            refs.map { ref ->
                async {
                    runCatchingPreservingCancellation {
                        client.playlistTracks(ref.uid, ref.kind, currentToken)
                    }.getOrDefault(emptyList())
                }
            }.awaitAll()
        }
        withContext(Dispatchers.Default) {
            refs.forEachIndexed { index, ref ->
                val tracks = playlistTrackLists[index].map(::toDomainTrack)
                if (tracks.isNotEmpty()) {
                    sections.add(HomeSection(ref.title, tracks))
                }
            }
        }
        return sections
    }

    suspend fun loadChartTracks(limit: Int = 50): List<Track> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val landing = runCatchingPreservingCancellation { cachedLanding(currentToken) }
            .getOrNull() ?: return emptyList()
        return withContext(Dispatchers.Default) {
            landing.chart.take(max).map(::toDomainTrack)
        }
    }

    suspend fun loadNewReleaseAlbums(limit: Int = 20): List<AlbumHit> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val uid = sessionStore.loadAccount()?.uid.orEmpty()
        val (landing, liked) = coroutineScope {
            val landingDeferred = async {
                runCatchingPreservingCancellation { cachedLanding(currentToken) }.getOrNull() ?: YandexLanding()
            }
            val likedDeferred = async {
                if (uid.isBlank()) {
                    emptyList()
                } else {
                    runCatchingPreservingCancellation { client.likedAlbums(uid, currentToken) }.getOrDefault(emptyList())
                }
            }
            landingDeferred.await() to likedDeferred.await()
        }
        return withContext(Dispatchers.Default) {
            (landing.newReleases + liked)
                .asSequence()
                .filter { it.id.isNotBlank() && it.title.isNotBlank() }
                .distinctBy { it.id }
                .map(::toAlbumHit)
                .take(max)
                .toList()
        }
    }

    suspend fun loadHomeArtists(limit: Int = 20): List<ArtistHit> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val uid = sessionStore.loadAccount()?.uid.orEmpty()
        val (liked, landing) = coroutineScope {
            val likedDeferred = async {
                if (uid.isBlank()) {
                    emptyList()
                } else {
                    runCatchingPreservingCancellation { client.likedArtists(uid, currentToken) }.getOrDefault(emptyList())
                }
            }
            val landingDeferred = async {
                runCatchingPreservingCancellation { cachedLanding(currentToken) }.getOrNull() ?: YandexLanding()
            }
            likedDeferred.await() to landingDeferred.await()
        }

        val initialHits = LinkedHashMap<String, ArtistHit>()
        liked.forEach { artist ->
            val hit = toArtistHit(artist)
            initialHits.putIfAbsent(artistKey(hit), hit)
        }

        if (initialHits.size < max) {
            // Collect artist candidates from chart & new releases when liked artists are sparse.
            val fallbackById = LinkedHashMap<String, ArtistHit>()
            landing.chart.forEach { track ->
                val rawArtistId = track.artistIds.firstOrNull().orEmpty()
                val primaryName = track.artist.substringBefore(",").trim()
                if (primaryName.isBlank() || primaryName == "Неизвестный исполнитель") return@forEach
                val browseId = rawArtistId.takeIf { it.isNotBlank() }?.let { "$ARTIST_ID_PREFIX$it" }.orEmpty()
                val key = browseId.ifBlank { primaryName.lowercase(Locale.ROOT) }
                if (key !in initialHits && key !in fallbackById) {
                    fallbackById[key] = ArtistHit(
                        name = primaryName,
                        subscribers = "",
                        thumbnailUrl = upgradeYandexCoverUrl(track.coverUrl, "400x400"),
                        accentStart = YANDEX_ACCENT_START,
                        accentEnd = YANDEX_ACCENT_END,
                        browseId = browseId,
                        officialArtwork = track.coverUrl.isNotBlank()
                    )
                }
            }
            landing.newReleases.forEach { album ->
                val rawArtistId = album.artistId
                val primaryName = album.artist.substringBefore(",").trim()
                if (primaryName.isBlank()) return@forEach
                val browseId = rawArtistId.takeIf { it.isNotBlank() }?.let { "$ARTIST_ID_PREFIX$it" }.orEmpty()
                val key = browseId.ifBlank { primaryName.lowercase(Locale.ROOT) }
                if (key !in initialHits && key !in fallbackById) {
                    fallbackById[key] = ArtistHit(
                        name = primaryName,
                        subscribers = "",
                        thumbnailUrl = upgradeYandexCoverUrl(album.coverUrl.orEmpty(), "400x400"),
                        accentStart = YANDEX_ACCENT_START,
                        accentEnd = YANDEX_ACCENT_END,
                        browseId = browseId,
                        officialArtwork = !album.coverUrl.isNullOrBlank()
                    )
                }
            }

            // Enrich a bounded batch of extracted artists with official portraits via brief-info.
            val candidatesToEnrich = fallbackById.values
                .filter { it.browseId.startsWith(ARTIST_ID_PREFIX) }
                .take((max - initialHits.size).coerceAtMost(HOME_ARTIST_ENRICH_LIMIT))
            val enrichedMap = coroutineScope {
                candidatesToEnrich.map { candidate ->
                    async {
                        val rawId = candidate.browseId.removePrefix(ARTIST_ID_PREFIX)
                        val brief = runCatchingPreservingCancellation {
                            client.artistBriefInfo(rawId, currentToken)
                        }.getOrNull()
                        candidate.browseId to brief?.artist?.let(::toArtistHit)
                    }
                }.awaitAll().toMap()
            }

            fallbackById.forEach { (key, fallback) ->
                if (initialHits.size >= max) return@forEach
                val resolved = enrichedMap[fallback.browseId]?.let { enriched ->
                    if (enriched.thumbnailUrl.isBlank()) {
                        enriched.copy(thumbnailUrl = fallback.thumbnailUrl, officialArtwork = fallback.officialArtwork)
                    } else {
                        enriched
                    }
                } ?: fallback
                initialHits.putIfAbsent(key, resolved)
            }
        }

        return initialHits.values.take(max)
    }

    suspend fun loadDailyDiscoveryTracks(seedTracks: List<Track> = emptyList(), limit: Int = 30): List<Track> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val seedRawIds = seedTracks
            .asSequence()
            .filter(::owns)
            .map { it.id.removePrefix(TRACK_ID_PREFIX).trim() }
            .filter(String::isNotBlank)
            .distinct()
            .take(2)
            .toList()

        val (personalTracks, waveTracks, similarLists) = coroutineScope {
            val personalDeferred = async {
                val landing = runCatchingPreservingCancellation { cachedLanding(currentToken) }
                    .getOrNull() ?: return@async emptyList()
                val preferredRefs = landing.personalPlaylists.filter { ref ->
                    ref.generatedType.lowercase(Locale.ROOT) in DAILY_DISCOVERY_PLAYLIST_TYPES
                }.ifEmpty { landing.personalPlaylists.take(2) }.take(3)
                preferredRefs.map { ref ->
                    async {
                        runCatchingPreservingCancellation {
                            client.playlistTracks(ref.uid, ref.kind, currentToken)
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
            val waveDeferred = async {
                runCatchingPreservingCancellation {
                    client.rotorStationTracks(MY_WAVE_STATION, currentToken)
                }.getOrDefault(emptyList())
            }
            val similarDeferred = async {
                seedRawIds.map { rawId ->
                    async {
                        runCatchingPreservingCancellation {
                            client.similarTracks(rawId, currentToken)
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
            Triple(personalDeferred.await(), waveDeferred.await(), similarDeferred.await())
        }

        return withContext(Dispatchers.Default) {
            (personalTracks + waveTracks + similarLists)
                .asSequence()
                .distinctBy { it.id }
                .map(::toDomainTrack)
                .take(max)
                .toList()
        }
    }

    suspend fun loadOrbitDiscoveryTracks(seedTracks: List<Track> = emptyList(), limit: Int = 24): List<Track> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val seedRawIds = seedTracks
            .asSequence()
            .filter(::owns)
            .map { it.id.removePrefix(TRACK_ID_PREFIX).trim() }
            .filter(String::isNotBlank)
            .distinct()
            .take(3)
            .toList()
        val seedRawIdSet = seedRawIds.toHashSet()

        val (similarLists, waveTracks) = coroutineScope {
            val similarDeferred = async {
                seedRawIds.map { rawId ->
                    async {
                        runCatchingPreservingCancellation {
                            client.similarTracks(rawId, currentToken)
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
            val waveDeferred = async {
                runCatchingPreservingCancellation {
                    client.rotorStationTracks(MY_WAVE_STATION, currentToken)
                }.getOrDefault(emptyList())
            }
            similarDeferred.await() to waveDeferred.await()
        }

        return withContext(Dispatchers.Default) {
            (similarLists + waveTracks)
                .asSequence()
                .filter { it.id !in seedRawIdSet }
                .distinctBy { it.id }
                .map(::toDomainTrack)
                .take(max)
                .toList()
        }
    }

    suspend fun similarTracks(trackId: String, limit: Int = 20): List<Track> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val rawId = trackId.removePrefix(TRACK_ID_PREFIX).trim()
        if (rawId.isBlank()) return emptyList()

        val direct = runCatchingPreservingCancellation {
            client.similarTracks(rawId, currentToken)
        }.getOrDefault(emptyList())
        val resolved = if (direct.isNotEmpty()) {
            direct
        } else {
            runCatchingPreservingCancellation {
                client.rotorStationTracks("track:$rawId", currentToken)
            }.getOrDefault(emptyList())
        }
        return withContext(Dispatchers.Default) {
            resolved.asSequence()
                .filter { it.id != rawId }
                .distinctBy { it.id }
                .map(::toDomainTrack)
                .take(max)
                .toList()
        }
    }

    suspend fun artistProfile(browseId: String, name: String): ArtistProfile? {
        val currentToken = token
        val rawId = when {
            browseId.startsWith(ARTIST_ID_PREFIX) -> browseId.removePrefix(ARTIST_ID_PREFIX).trim()
            name.isNotBlank() -> {
                val searchResult = runCatchingPreservingCancellation {
                    client.searchAll(name, currentToken)
                }.getOrNull()
                val candidates = searchResult?.artists.orEmpty()
                val exact = candidates.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
                (exact ?: candidates.firstOrNull())?.id.orEmpty()
            }
            else -> ""
        }
        if (rawId.isBlank()) return null

        val brief = runCatchingPreservingCancellation {
            client.artistBriefInfo(rawId, currentToken)
        }.getOrNull() ?: return null

        return withContext(Dispatchers.Default) {
            val fullAlbums = mutableListOf<ArtistRelease>()
            val singles = mutableListOf<ArtistRelease>()
            val compilations = mutableListOf<ArtistRelease>()
            brief.albums.forEach { album ->
                val release = toArtistRelease(album)
                when (release.releaseType) {
                    ReleaseType.Single, ReleaseType.Ep -> singles.add(release)
                    ReleaseType.Compilation -> compilations.add(release)
                    else -> fullAlbums.add(release)
                }
            }
            val cover = brief.artist.coverUrl.orEmpty()
            ArtistProfile(
                browseId = "$ARTIST_ID_PREFIX${brief.artist.id}",
                name = brief.artist.name.ifBlank { name },
                biography = null,
                subscribers = brief.artist.genres.take(3).joinToString(" • "),
                monthlyListeners = "",
                thumbnailUrl = upgradeYandexCoverUrl(cover, "800x800"),
                bannerUrl = upgradeYandexCoverUrl(cover, "1000x1000"),
                topSongs = brief.popularTracks.map(::toDomainTrack),
                albums = fullAlbums,
                singles = singles,
                accentStart = YANDEX_ACCENT_START,
                accentEnd = YANDEX_ACCENT_END,
                relatedArtists = brief.similarArtists.map(::toArtistHit),
                compilations = compilations
            )
        }
    }

    suspend fun loadMoodStationTracks(moodOrGenre: String, limit: Int = 25): List<Track> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val stationId = resolveRotorStationId(moodOrGenre)
        val primary = runCatchingPreservingCancellation {
            client.rotorStationTracks(stationId, currentToken)
        }.getOrDefault(emptyList())
        val raw = if (primary.isNotEmpty() || stationId == MY_WAVE_STATION) {
            primary
        } else {
            runCatchingPreservingCancellation {
                client.rotorStationTracks(MY_WAVE_STATION, currentToken)
            }.getOrDefault(emptyList())
        }
        return withContext(Dispatchers.Default) {
            raw.asSequence()
                .distinctBy { it.id }
                .map(::toDomainTrack)
                .take(max)
                .toList()
        }
    }

    suspend fun loadReleaseRadarEntries(limit: Int = 20): List<ReleaseRadarEntry> {
        val max = limit.coerceAtLeast(0)
        if (max == 0) return emptyList()
        val currentToken = token ?: return emptyList()
        val uid = sessionStore.loadAccount()?.uid.orEmpty()
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)

        val (landing, likedArtists) = coroutineScope {
            val landingDeferred = async {
                runCatchingPreservingCancellation { cachedLanding(currentToken) }.getOrNull() ?: YandexLanding()
            }
            val artistsDeferred = async {
                if (uid.isBlank()) {
                    emptyList()
                } else {
                    runCatchingPreservingCancellation { client.likedArtists(uid, currentToken) }.getOrDefault(emptyList())
                }
            }
            landingDeferred.await() to artistsDeferred.await()
        }

        val likedArtistEntries = coroutineScope {
            likedArtists.take(RELEASE_RADAR_ARTIST_LIMIT).map { artist ->
                async {
                    val brief = runCatchingPreservingCancellation {
                        client.artistBriefInfo(artist.id, currentToken)
                    }.getOrNull() ?: return@async emptyList()
                    brief.albums
                        .sortedByDescending { it.year ?: 0 }
                        .take(2)
                        .map { album ->
                            ReleaseRadarEntry(
                                artistName = artist.name,
                                artistBrowseId = "$ARTIST_ID_PREFIX${artist.id}",
                                release = toArtistRelease(album),
                                isFresh = album.year != null && album.year >= currentYear
                            )
                        }
                }
            }.awaitAll().flatten()
        }

        return withContext(Dispatchers.Default) {
            val newReleaseEntries = landing.newReleases.map { album ->
                ReleaseRadarEntry(
                    artistName = album.artist.ifBlank { displayName },
                    artistBrowseId = album.artistId.takeIf { it.isNotBlank() }?.let { "$ARTIST_ID_PREFIX$it" }.orEmpty(),
                    release = toArtistRelease(album),
                    isFresh = true
                )
            }
            (likedArtistEntries + newReleaseEntries)
                .asSequence()
                .filter { it.release.browseId.isNotBlank() && it.release.title.isNotBlank() }
                .distinctBy { it.release.browseId }
                .sortedWith(
                    compareByDescending<ReleaseRadarEntry> { it.isFresh }
                        .thenByDescending { it.release.year.toIntOrNull() ?: 0 }
                )
                .take(max)
                .toList()
        }
    }

    override suspend fun radioTracks(seedTrackId: String?, excludeIds: Set<String>, limit: Int): List<Track> {
        val currentToken = token ?: return emptyList()
        // «Моя волна»: the personal wave; the seed id advances the rotor queue for continuation.
        val raw = client.rotorStationTracks(MY_WAVE_STATION, currentToken, queue = seedTrackId)
        return withContext(Dispatchers.Default) {
            raw.asSequence()
                .map(::toDomainTrack)
                .filter { it.id !in excludeIds }
                .take(limit.coerceAtLeast(0))
                .toList()
        }
    }

    private fun toDomainTrack(yt: YandexTrack): Track {
        val yearText = yt.year?.toString().orEmpty()
        val moodTags = yandexGenreToMoodTags(yt.genre)
        return Track(
            id = "$TRACK_ID_PREFIX${yt.id}",
            title = yt.title,
            artist = yt.artist,
            album = yt.album,
            durationMs = yt.durationMs,
            streamUrl = "",
            videoUrl = "",
            // Row thumbnails only need a small image; the player uses largeThumbnailUrl.
            thumbnailUrl = upgradeYandexCoverUrl(yt.coverUrl, "200x200"),
            largeThumbnailUrl = upgradeYandexCoverUrl(yt.coverUrl, "800x800"),
            source = PROVIDER_ID,
            moodTags = moodTags,
            energy = energyForGenre(yt.genre),
            vocal = 50,
            replayScore = 0,
            cacheScore = 0,
            accentStart = 0,
            accentEnd = 0,
            releaseDate = yearText,
            year = yearText,
            explicit = yt.explicit,
            albumBrowseId = yt.albumId.takeIf { it.isNotBlank() }?.let { "$ALBUM_ID_PREFIX$it" }.orEmpty(),
            artistBrowseIds = yt.artistIds.filter(String::isNotBlank).map { "$ARTIST_ID_PREFIX$it" }
        )
    }

    private fun toAlbumHit(album: YandexAlbum): AlbumHit = AlbumHit(
        title = album.title,
        artist = album.artist,
        year = album.year?.toString().orEmpty(),
        thumbnailUrl = upgradeYandexCoverUrl(album.coverUrl.orEmpty(), "400x400"),
        query = listOf(album.title, album.artist, "album").filter(String::isNotBlank).joinToString(" "),
        browseId = "$ALBUM_ID_PREFIX${album.id}",
        artistBrowseId = album.artistId.takeIf { it.isNotBlank() }?.let { "$ARTIST_ID_PREFIX$it" }.orEmpty(),
        releaseDate = album.releaseDate.ifBlank { album.year?.toString().orEmpty() },
        metadataProvider = PROVIDER_ID,
        metadataConfidence = 85,
        releaseType = releaseTypeForYandexAlbum(album)
    )

    private fun toArtistHit(artist: YandexArtist): ArtistHit = ArtistHit(
        name = artist.name,
        subscribers = artist.genres.take(2).joinToString(" • "),
        thumbnailUrl = upgradeYandexCoverUrl(artist.coverUrl.orEmpty(), "400x400"),
        accentStart = YANDEX_ACCENT_START,
        accentEnd = YANDEX_ACCENT_END,
        browseId = "$ARTIST_ID_PREFIX${artist.id}",
        officialArtwork = !artist.coverUrl.isNullOrBlank()
    )

    private fun toPlaylistHit(playlist: YandexPlaylist): PlaylistHit {
        val playlistId = if (playlist.ownerUid.isNotBlank()) {
            "$PLAYLIST_ID_PREFIX${playlist.ownerUid}:${playlist.kind}"
        } else {
            "$PLAYLIST_ID_PREFIX${playlist.kind}"
        }
        return PlaylistHit(
            title = playlist.title,
            author = playlist.ownerName.ifBlank { displayName },
            thumbnailUrl = upgradeYandexCoverUrl(playlist.coverUrl, "400x400"),
            playlistId = playlistId,
            browseId = playlistId,
            trackCountLabel = if (playlist.trackCount > 0) "${playlist.trackCount}" else ""
        )
    }

    private fun toArtistRelease(album: YandexAlbum): ArtistRelease = ArtistRelease(
        browseId = "$ALBUM_ID_PREFIX${album.id}",
        title = album.title,
        subtitle = listOfNotNull(album.year?.toString(), album.genre.takeIf { it.isNotBlank() })
            .joinToString(" • "),
        thumbnailUrl = upgradeYandexCoverUrl(album.coverUrl.orEmpty(), "400x400"),
        year = album.year?.toString().orEmpty(),
        releaseType = releaseTypeForYandexAlbum(album)
    )

    override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? {
        val currentToken = token
        val rawId = when {
            album.browseId.startsWith(ALBUM_ID_PREFIX) -> album.browseId.removePrefix(ALBUM_ID_PREFIX).trim()
            album.browseId.isBlank() && isAuthorized() && album.title.isNotBlank() -> {
                val query = listOf(album.title, album.artist).filter(String::isNotBlank).joinToString(" ")
                val results = runCatchingPreservingCancellation {
                    client.searchAll(query, currentToken)
                }.getOrNull()?.albums.orEmpty()
                val match = results.firstOrNull { it.title.equals(album.title.trim(), ignoreCase = true) }
                    ?: results.firstOrNull()
                match?.id.orEmpty()
            }
            else -> ""
        }
        if (rawId.isBlank()) return null

        val detail = runCatchingPreservingCancellation {
            client.albumWithTracks(rawId, currentToken)
        }.getOrNull() ?: return null

        return withContext(Dispatchers.Default) {
            val baseAlbum = toAlbumHit(detail.album)
            val resolvedAlbum = baseAlbum.copy(
                artist = baseAlbum.artist.ifBlank { album.artist },
                thumbnailUrl = baseAlbum.thumbnailUrl.ifBlank { album.thumbnailUrl },
                year = baseAlbum.year.ifBlank { album.year }
            )
            val tracks = detail.tracks.map(::toDomainTrack)
            AlbumDetail(
                album = resolvedAlbum,
                description = detail.album.genre,
                tracks = tracks,
                trackCount = tracks.size,
                durationMs = tracks.sumOf { it.durationMs }
            )
        }
    }

    override suspend fun playlist(
        playlistId: String,
        languageCode: String,
        limit: Int
    ): YoutubeMusicPlaylistDetail? {
        if (!playlistId.startsWith(PLAYLIST_ID_PREFIX)) return null
        val (uid, kind) = parsePlaylistUidAndKind(playlistId) ?: return null
        val (header, rawTracks) = runCatchingPreservingCancellation {
            client.playlistWithTracks(uid, kind, token)
        }.getOrNull() ?: return null

        return withContext(Dispatchers.Default) {
            val limitedTracks = if (limit > 0) rawTracks.take(limit) else rawTracks
            val tracks = limitedTracks.map(::toDomainTrack)
            val cover = header.coverUrl.ifBlank { tracks.firstOrNull()?.largeThumbnailUrl.orEmpty() }
            YoutubeMusicPlaylistDetail(
                playlistId = playlistId,
                title = header.title,
                description = header.description,
                author = header.ownerName.ifBlank { displayName },
                thumbnailUrl = upgradeYandexCoverUrl(cover, "800x800"),
                tracks = tracks
            )
        }
    }

    private fun parsePlaylistUidAndKind(playlistId: String): Pair<String, String>? {
        if (!playlistId.startsWith(PLAYLIST_ID_PREFIX)) return null
        val remainder = playlistId.removePrefix(PLAYLIST_ID_PREFIX).trim()
        if (remainder.isBlank()) return null
        val parts = remainder.split(":", limit = 2)
        val uid: String
        val kind: String
        if (parts.size == 2) {
            uid = parts[0].trim()
            kind = parts[1].trim()
        } else {
            uid = sessionStore.loadAccount()?.uid.orEmpty()
            kind = parts[0].trim()
        }
        return if (uid.isNotBlank() && kind.isNotBlank()) uid to kind else null
    }

    private fun artistKey(hit: ArtistHit): String =
        hit.browseId.ifBlank { hit.name.trim().lowercase(Locale.ROOT) }

    // Resolving a Yandex stream costs two sequential network hops (download-info -> signed XML).
    // Cache the result per track so re-selecting, swiping back or replaying a recently played track
    // is instant instead of hitting the network again. URLs are valid ~2h server-side; we expire
    // ours earlier with a safety margin.
    private val streamCache = ConcurrentHashMap<String, CachedStream>()

    override suspend fun resolve(track: Track, videoMode: Boolean): Track {
        if (!track.id.startsWith(TRACK_ID_PREFIX) && track.source != PROVIDER_ID) {
            throw LevyraProviderMissException("Track is not from Yandex Music")
        }
        val rawId = track.id.removePrefix(TRACK_ID_PREFIX)
        val now = System.currentTimeMillis()
        streamCache[rawId]?.takeIf { it.expiresAtMs > now }?.let { cached ->
            return track.copy(streamUrl = cached.url)
        }
        val url = client.resolveStreamUrl(rawId, token)
            ?: throw LevyraProviderMissException("Failed to resolve Yandex stream")
        if (streamCache.size > STREAM_CACHE_LIMIT) streamCache.clear()
        streamCache[rawId] = CachedStream(url, now + STREAM_CACHE_TTL_MS)
        return track.copy(streamUrl = url)
    }

    override suspend fun resolveForOffline(track: Track): Track {
        // A download keeps the file, so always fetch a fresh URL rather than a cached, soon-to-expire one.
        if (!track.id.startsWith(TRACK_ID_PREFIX) && track.source != PROVIDER_ID) {
            throw LevyraProviderMissException("Track is not from Yandex Music")
        }
        val rawId = track.id.removePrefix(TRACK_ID_PREFIX)
        val url = client.resolveStreamUrl(rawId, token)
            ?: throw LevyraProviderMissException("Failed to resolve Yandex stream")
        return track.copy(streamUrl = url)
    }

    private class CachedStream(val url: String, val expiresAtMs: Long)
    private class CachedLanding(val token: String, val landing: YandexLanding, val fetchedAtMs: Long)

    companion object {
        const val PROVIDER_ID = "yandex_music"
        private const val TRACK_ID_PREFIX = "yandex:"
        private const val ALBUM_ID_PREFIX = "yandex:album:"
        private const val ARTIST_ID_PREFIX = "yandex:artist:"
        private const val PLAYLIST_ID_PREFIX = "yandex:playlist:"
        private const val STREAM_TTL_MS = 2 * 60 * 60 * 1000L
        private const val STREAM_CACHE_TTL_MS = 100 * 60 * 1000L
        private const val LANDING_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val STREAM_CACHE_LIMIT = 256
        private const val HOME_ARTIST_ENRICH_LIMIT = 8
        private const val RELEASE_RADAR_ARTIST_LIMIT = 8
        private const val MY_WAVE_STATION = "user:onyourwave"
        private val YANDEX_ACCENT_START = 0xFFFFCC00.toInt()
        private val YANDEX_ACCENT_END = 0xFFFF5500.toInt()
        private val COVER_SIZE_SUFFIX_REGEX = Regex("/(?:%%|\\d+x\\d+)$")
        private val DAILY_DISCOVERY_PLAYLIST_TYPES = setOf(
            "playlistoftheday",
            "neverheard",
            "missedlikes",
            "origin",
            "dejavu",
            "recenttracks"
        )

        internal fun upgradeYandexCoverUrl(url: String, targetSize: String): String {
            val clean = url.trim()
            if (clean.isBlank()) return ""
            return if (COVER_SIZE_SUFFIX_REGEX.containsMatchIn(clean)) {
                clean.replace(COVER_SIZE_SUFFIX_REGEX, "/$targetSize")
            } else {
                clean.replace("%%", targetSize)
            }
        }

        internal fun yandexGenreToMoodTags(genre: String): Set<String> {
            val normalized = genre.trim().lowercase(Locale.ROOT)
            if (normalized.isBlank()) return emptySet()
            return when (normalized) {
                "pop", "foreignpop", "eurodance" -> setOf("pop", "hit", "hits")
                "ruspop", "rusestrada" -> setOf("pop", "hit", "hits", "local")
                "rock", "allrock", "classicrock", "classic-rock", "hardrock", "hard-rock", "punk", "postrock", "progrock" ->
                    setOf("rock", "energy")
                "rusrock" -> setOf("rock", "energy", "local")
                "rusrap" -> setOf("rap", "hiphop", "bass", "local")
                "rap", "hiphop", "hip-hop", "foreignrap", "trap", "drill" ->
                    setOf("rap", "hiphop", "bass", "trap")
                "electronics", "electronic", "edm", "trance", "dubstep", "dnb", "drum-n-bass" ->
                    setOf("electronic", "focus", "energy", "party")
                "dance", "disco", "club" -> setOf("dance", "party", "energy", "club")
                "house", "deephouse", "techno" -> setOf("electronic", "house", "dance", "club", "focus")
                "indie" -> setOf("indie", "chill", "mood")
                "local-indie" -> setOf("indie", "chill", "mood", "local")
                "alternative", "grunge", "emo" -> setOf("alternative", "rock", "mood")
                "metal", "classicmetal", "numetal", "epicmetal", "extrememetal" ->
                    setOf("metal", "energy", "workout", "gym")
                "jazz", "smoothjazz", "blues" -> setOf("jazz", "chill", "relax", "focus")
                "classical", "classicalmasterpieces", "modern", "neoclassical" ->
                    setOf("classical", "instrumental", "focus", "calm")
                "rnb", "soul" -> setOf("rnb", "soul", "chill", "mood")
                "funk" -> setOf("funk", "rnb", "party", "dance")
                "lofi", "lo-fi" -> setOf("lofi", "chill", "study", "focus", "calm")
                "ambient", "newage", "meditation" -> setOf("ambient", "chill", "calm", "sleep", "focus")
                "chill", "chillout", "easy", "lounge" -> setOf("chill", "relax", "calm")
                "soundtrack", "films", "tvseries", "videogame", "anime" ->
                    setOf("soundtrack", "instrumental", "focus")
                "folk", "folkrock", "ethnic", "bard" -> setOf("folk", "chill", "calm")
                "rusfolk", "rusbards", "shanson" -> setOf("folk", "chill", "local")
                "latin", "latinfolk", "reggaeton", "reggae" -> setOf("latin", "party", "dance")
                else -> setOf(normalized)
            }
        }

        private fun energyForGenre(genre: String): Int = when (genre.trim().lowercase(Locale.ROOT)) {
            "metal", "classicmetal", "numetal", "extrememetal", "dnb", "drum-n-bass", "dubstep", "edm", "punk" -> 90
            "dance", "club", "disco", "house", "techno", "electronics", "electronic", "latin", "reggaeton" -> 86
            "rock", "rusrock", "allrock", "hardrock", "hard-rock", "rap", "rusrap", "hiphop", "trap", "drill" -> 76
            "pop", "ruspop", "foreignpop", "alternative", "funk" -> 68
            "indie", "local-indie", "rnb", "soul", "soundtrack", "folk", "rusfolk" -> 52
            "jazz", "smoothjazz", "blues", "classical", "lofi", "lo-fi", "chill", "chillout", "ambient", "meditation" -> 38
            else -> 55
        }

        private fun releaseTypeForYandexAlbum(album: YandexAlbum): ReleaseType {
            if (album.type.isBlank()) return ReleaseType.Album
            val parsed = releaseTypeFromProviderLabel(album.type)
            return if (parsed == ReleaseType.Unknown) ReleaseType.Album else parsed
        }

        internal fun resolveRotorStationId(moodOrGenre: String): String {
            val key = moodOrGenre.trim().lowercase(Locale.ROOT)
            if (key.isBlank()) return MY_WAVE_STATION
            if (key.contains(":")) return key
            return when {
                key in setOf("chill", "relax", "calm", "lofi", "lo-fi", "ambient", "sleep", "lounge") -> "mood:chill"
                key in setOf("energetic", "energy", "gym", "workout", "training", "running", "party", "dance", "drive", "club") ->
                    "mood:energetic"
                key in setOf("sad", "melancholy", "heartbreak", "blues") -> "mood:sad"
                key in setOf("happy", "fun", "feelgood", "summer", "hits", "hit") -> "mood:happy"
                key in setOf("pop", "ruspop", "pop-global") -> "genre:pop"
                key in setOf("rock", "rusrock", "rock-alt", "alternative", "indie", "metal", "punk") -> "genre:rock"
                key in setOf("rap", "rusrap", "hiphop", "hip-hop", "rap-drill", "drill", "trap") -> "genre:rap"
                key in setOf("electronics", "electronic", "elettronica", "electro", "edm", "house", "techno", "focus", "study") ->
                    "genre:electronics"
                key in setOf("rnb", "rnb-soul", "soul", "funk") -> "genre:rnb"
                key == "jazz" -> "genre:jazz"
                key == "classical" -> "genre:classical"
                key.contains("chill") || key.contains("lofi") || key.contains("calm") -> "mood:chill"
                key.contains("gym") || key.contains("workout") || key.contains("energy") || key.contains("party") -> "mood:energetic"
                key.contains("sad") -> "mood:sad"
                key.contains("happy") -> "mood:happy"
                key.contains("rap") || key.contains("hip") || key.contains("drill") -> "genre:rap"
                key.contains("rock") || key.contains("metal") -> "genre:rock"
                key.contains("electro") || key.contains("house") || key.contains("techno") || key.contains("focus") ->
                    "genre:electronics"
                key.contains("pop") -> "genre:pop"
                else -> MY_WAVE_STATION
            }
        }
    }
}
