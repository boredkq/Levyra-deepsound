package com.luc4n3x.levyra.viewmodel

import com.luc4n3x.levyra.data.apple.get
import android.app.Application
import com.luc4n3x.levyra.data.ChartsRepository
import com.luc4n3x.levyra.data.LevyraPreferences
import com.luc4n3x.levyra.data.YoutubeMusicRepository
import com.luc4n3x.levyra.data.preserveEditorialArtwork
import com.luc4n3x.levyra.data.runCatchingPreservingCancellation
import com.luc4n3x.levyra.domain.LevyraPersonalOrbit
import com.luc4n3x.levyra.domain.OnboardingArtists
import com.luc4n3x.levyra.domain.Track
import com.luc4n3x.levyra.feature.providers.LevyraProviderRouter
import com.luc4n3x.levyra.feature.source.SourceId
import com.luc4n3x.levyra.feature.source.sourceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

private const val DISCOVERY_PLAYLIST_SIGNAL_LIMIT = 300
private const val DISCOVERY_SOURCE_LIMIT = 16
private const val DISCOVERY_REGIONAL_LIMIT = 30
private const val DISCOVERY_RELEASE_RADAR_LIMIT = 5
private const val DISCOVERY_ARTIST_LIMIT = 8
private const val DISCOVERY_SCENE_LANGUAGE = "en"
private const val DISCOVERY_SCENE_PLAYLISTS = 2
private const val DISCOVERY_SCOUT_PAGES = 5
private const val DISCOVERY_SCOUT_PAGE = 40
private const val DISCOVERY_SCOUT_ARTISTS = 10
private const val DISCOVERY_RESOLVE_TIMEOUT_MS = 12_000L
private const val DISCOVERY_MATCH_SEARCH_LIMIT = 8
private const val DISCOVERY_MATCH_DURATION_TOLERANCE_MS = 20_000L
private const val DISCOVERY_MATCH_MIN_SCORE = 160
private const val ONBOARDING_DISCOVERY_SEED_ARTISTS = 4
private const val CHART_DISCOVERY_SEEDS = 8

internal class DiscoveryFeedController(
    private val application: Application,
    private val uiState: StateFlow<LevyraUiState>,
    private val preferences: LevyraPreferences,
    private val repository: YoutubeMusicRepository,
    private val chartsRepository: ChartsRepository,
    private val providerRouter: LevyraProviderRouter,
    private val fetchCustomDailyDiscovery: suspend (seeds: List<Track>, limit: Int) -> List<Track>? = { _, _ -> null },
    private val fetchCustomRadio: suspend (seed: Track, limit: Int) -> List<Track>? = { _, _ -> null },
    private val fetchCustomChartTracks: suspend () -> List<Track>? = { null },
    private val searchActiveSource: suspend (query: String, limit: Int) -> List<Track>? = { _, _ -> null }
) {
    internal suspend fun loadCustomDailyTracks(seeds: List<Track>, limit: Int): List<Track>? {
        val activeSource = uiState.value.interfaceSettings.activeSource
        if (activeSource != SourceId.YANDEX && activeSource != SourceId.HYBRID) return null
        return runCatchingPreservingCancellation { fetchCustomDailyDiscovery(seeds, limit) }.getOrNull()
    }

    internal fun discoveryProfile(): com.luc4n3x.levyra.feature.discovery.DiscoveryTasteProfile {
        val snapshot = uiState.value
        val activeSource = snapshot.interfaceSettings.activeSource
        val matchesActive: (Track) -> Boolean = { activeSource == SourceId.HYBRID || it.sourceId() == activeSource }
        val market = com.luc4n3x.levyra.domain.LevyraContentLocales.forLanguage(snapshot.languageCode).chartCountry
        return com.luc4n3x.levyra.feature.discovery.DiscoveryTasteProfile.from(
            languageCode = snapshot.languageCode,
            market = market,
            recentListens = snapshot.recentListens.filter(matchesActive),
            favorites = snapshot.favorites.filter(matchesActive),
            playlistTracks = snapshot.playlists.asSequence()
                .flatMap { it.tracks.asSequence() }
                .filter(matchesActive)
                .take(DISCOVERY_PLAYLIST_SIGNAL_LIMIT)
                .toList(),
            followedArtists = snapshot.followedArtists.map { it.name },
            excludedArtists = snapshot.excludedArtists.map { it.name },
            similarArtists = snapshot.similarArtists.map { it.name } + OnboardingArtists.selectedNames(preferences.tastes())
        )
    }

    internal suspend fun onboardingDiscoverySeeds(): List<Track> = withContext(Dispatchers.IO) {
        val snapshot = uiState.value
        val language = snapshot.languageCode
        val isYandex = snapshot.interfaceSettings.activeSource == SourceId.YANDEX
        OnboardingArtists.selectedNames(preferences.tastes())
            .take(ONBOARDING_DISCOVERY_SEED_ARTISTS)
            .mapNotNull { artist ->
                runCatchingPreservingCancellation {
                    if (isYandex) {
                        searchActiveSource(artist, 1)?.firstOrNull()
                    } else {
                        repository.search(artist, 1, language).firstOrNull()
                    }
                }.getOrNull()
            }
    }

    internal suspend fun chartDiscoverySeeds(market: String): List<Track> = withContext(Dispatchers.IO) {
        val snapshot = uiState.value
        val activeSource = snapshot.interfaceSettings.activeSource
        if (activeSource == SourceId.YANDEX) {
            return@withContext runCatchingPreservingCancellation { fetchCustomChartTracks() }
                .getOrNull()
                .orEmpty()
                .take(CHART_DISCOVERY_SEEDS)
        }
        val language = snapshot.languageCode
        if (activeSource == SourceId.HYBRID) {
            return@withContext coroutineScope {
                val customDeferred = async {
                    runCatchingPreservingCancellation { fetchCustomChartTracks() }
                        .getOrNull()
                        .orEmpty()
                        .take(CHART_DISCOVERY_SEEDS)
                }
                val ytDeferred = async {
                    runCatchingPreservingCancellation { chartsRepository.topSongs(market, CHART_DISCOVERY_SEEDS) }.getOrNull().orEmpty()
                        .mapNotNull { track ->
                            if (com.luc4n3x.levyra.data.PlaybackSourceIdentity.sourceVideoId(track).isNotBlank()) {
                                track
                            } else {
                                runCatchingPreservingCancellation { repository.search("${track.artist} ${track.title}", 1, language).firstOrNull() }.getOrNull()
                            }
                        }
                }
                blendDiscoveryTracks(customDeferred.await(), ytDeferred.await(), CHART_DISCOVERY_SEEDS)
            }
        }
        runCatchingPreservingCancellation { chartsRepository.topSongs(market, CHART_DISCOVERY_SEEDS) }.getOrNull().orEmpty()
            .mapNotNull { track ->
                if (com.luc4n3x.levyra.data.PlaybackSourceIdentity.sourceVideoId(track).isNotBlank()) {
                    track
                } else {
                    runCatchingPreservingCancellation { repository.search("${track.artist} ${track.title}", 1, language).firstOrNull() }.getOrNull()
                }
            }
    }

    internal fun discoverySources(): com.luc4n3x.levyra.feature.discovery.DiscoverySources =
        com.luc4n3x.levyra.feature.discovery.DiscoverySources(
            similarToTrack = { seed ->
                val activeSource = uiState.value.interfaceSettings.activeSource
                when {
                    activeSource == SourceId.YANDEX ->
                        fetchCustomRadio(seed, DISCOVERY_SOURCE_LIMIT).orEmpty()
                    activeSource == SourceId.HYBRID && seed.sourceId() == SourceId.YOUTUBE ->
                        repository.radio(seed, uiState.value.languageCode, limit = DISCOVERY_SOURCE_LIMIT, diversify = true)
                    activeSource == SourceId.HYBRID ->
                        fetchCustomRadio(seed, DISCOVERY_SOURCE_LIMIT)
                            ?.takeIf { it.isNotEmpty() }
                            ?: repository.radio(seed, uiState.value.languageCode, limit = DISCOVERY_SOURCE_LIMIT, diversify = true)
                    else ->
                        fetchCustomRadio(seed, DISCOVERY_SOURCE_LIMIT)
                            ?: repository.radio(seed, uiState.value.languageCode, limit = DISCOVERY_SOURCE_LIMIT, diversify = true)
                }
            },
            newMusic = { market, language ->
                val activeSource = uiState.value.interfaceSettings.activeSource
                when (activeSource) {
                    SourceId.YANDEX -> {
                        val seeds = yandexDailySeeds()
                        fetchCustomDailyDiscovery(seeds, DISCOVERY_SOURCE_LIMIT)
                            ?.takeIf { it.isNotEmpty() }
                            ?: fetchCustomChartTracks().orEmpty()
                    }
                    SourceId.HYBRID -> coroutineScope {
                        val seeds = yandexDailySeeds()
                        val customDeferred = async {
                            runCatchingPreservingCancellation {
                                fetchCustomDailyDiscovery(seeds, DISCOVERY_SOURCE_LIMIT)
                                    ?.takeIf { it.isNotEmpty() }
                                    ?: fetchCustomChartTracks()
                            }.getOrNull().orEmpty()
                        }
                        val ytDeferred = async {
                            runCatchingPreservingCancellation { discoveryNewMusic(market, language) }
                                .getOrDefault(emptyList())
                        }
                        val merged = blendDiscoveryTracks(
                            customDeferred.await(),
                            ytDeferred.await(),
                            DISCOVERY_SOURCE_LIMIT * 2
                        )
                        if (merged.isEmpty()) throw IllegalStateException("No new music available")
                        merged
                    }
                    else -> discoveryNewMusic(market, language)
                }
            },
            followedReleases = { discoveryFollowedReleases() },
            similarArtistTracks = { artist -> discoveryArtistTracks(artist) },
            regional = { market ->
                when (uiState.value.interfaceSettings.activeSource) {
                    SourceId.YANDEX -> fetchCustomChartTracks().orEmpty()
                    SourceId.HYBRID -> coroutineScope {
                        val customDeferred = async {
                            runCatchingPreservingCancellation { fetchCustomChartTracks() }.getOrNull().orEmpty()
                        }
                        val ytDeferred = async {
                            runCatchingPreservingCancellation { chartsRepository.topSongs(market, DISCOVERY_REGIONAL_LIMIT) }
                                .getOrDefault(emptyList())
                        }
                        blendDiscoveryTracks(customDeferred.await(), ytDeferred.await(), DISCOVERY_REGIONAL_LIMIT)
                    }
                    else -> fetchCustomChartTracks() ?: chartsRepository.topSongs(market, DISCOVERY_REGIONAL_LIMIT)
                }
            },
            editorial = { language ->
                if (uiState.value.interfaceSettings.activeSource == SourceId.YANDEX) {
                    com.luc4n3x.levyra.domain.LevyraContentLocales.forLanguage(language).homeQueries.take(2)
                        .flatMap { query -> searchActiveSource(query, DISCOVERY_SOURCE_LIMIT).orEmpty() }
                        .ifEmpty { fetchCustomChartTracks().orEmpty() }
                } else {
                    com.luc4n3x.levyra.domain.LevyraContentLocales.forLanguage(language).homeQueries.take(2)
                        .flatMap { query -> repository.search(query, DISCOVERY_SOURCE_LIMIT, language) }
                }
            },
            sceneCategories = { discoveryScenes() },
            sceneTracks = { params -> discoverySceneTracks(params) },
            cityTracks = { city, rotation -> discoveryCityTracks(city, rotation) },
            decadeTracks = { year, rotation -> discoveryDecadeTracks(year, rotation) },
            distantRegions = { market, language ->
                com.luc4n3x.levyra.feature.discovery.BubbleRegions.distant(
                    com.luc4n3x.levyra.domain.ChartsCatalog.regions.map { it.id to it.label },
                    market,
                    language
                )
            }
        )

    private val discoveryScout by lazy {
        com.luc4n3x.levyra.feature.discovery.MusicBrainzScout(
            com.luc4n3x.levyra.data.network.LevyraHttpClientFactory.externalIntegrations(),
            "Levyra/${com.luc4n3x.levyra.BuildConfig.VERSION_NAME} ( https://github.com/LUC4N3X/Levyra-deepsound )"
        )
    }
    private val discoverySceneMutex = kotlinx.coroutines.sync.Mutex()
    @Volatile private var discoverySceneCache: List<com.luc4n3x.levyra.domain.ExploreCategory> = emptyList()

    internal suspend fun discoveryScenes(): List<com.luc4n3x.levyra.domain.ExploreCategory> = discoverySceneMutex.withLock {
        discoverySceneCache.takeIf { it.isNotEmpty() }?.let { return@withLock it }
        val all = repository.moodCategories(DISCOVERY_SCENE_LANGUAGE)
        val genres = all.filter { it.section.contains("genre", ignoreCase = true) }
            .ifEmpty { all.filter { com.luc4n3x.levyra.domain.MoodCategoryKind.fromTitle(it.title) == null } }
            .filter { it.params.isNotBlank() && it.title.isNotBlank() }
            .distinctBy { it.params }
        if (genres.isNotEmpty()) discoverySceneCache = genres
        genres
    }

    private suspend fun discoverySceneTracks(params: String): List<Track> {
        val language = uiState.value.languageCode
        val playlists = repository.moodPlaylists(params, language, DISCOVERY_SCENE_PLAYLISTS * 3)
            .filter { it.playlistId.isNotBlank() }
            .shuffled(kotlin.random.Random(params.hashCode().toLong() + java.time.LocalDate.now().toEpochDay()))
            .take(DISCOVERY_SCENE_PLAYLISTS)
        return coroutineScope {
            playlists.map { playlist ->
                async { runCatchingPreservingCancellation { repository.playlist(playlist.playlistId, language, DISCOVERY_SOURCE_LIMIT * 2)?.tracks }.getOrNull().orEmpty() }
            }.flatMap { it.await() }
        }
    }

    private suspend fun discoveryCityTracks(city: String, rotation: Long): List<Track> {
        val offset = Math.floorMod(rotation, DISCOVERY_SCOUT_PAGES.toLong()).toInt() * DISCOVERY_SCOUT_PAGE
        val artists = discoveryScout.artistsFromArea(city, offset).ifEmpty { if (offset > 0) discoveryScout.artistsFromArea(city, 0) else emptyList() }
        return coroutineScope {
            artists.take(DISCOVERY_SCOUT_ARTISTS).map { artist ->
                async { runCatchingPreservingCancellation { discoveryArtistTracks(artist.name).take(2) }.getOrDefault(emptyList()) }
            }.flatMap { it.await() }
        }
    }

    private suspend fun discoveryDecadeTracks(startYear: Int, rotation: Long): List<Track> {
        val offset = Math.floorMod(rotation, DISCOVERY_SCOUT_PAGES.toLong()).toInt() * DISCOVERY_SCOUT_PAGE
        val releases = discoveryScout.releasesFromDecade(startYear, offset)
        val snapshot = uiState.value
        val language = snapshot.languageCode
        val isYandex = snapshot.interfaceSettings.activeSource == SourceId.YANDEX
        return coroutineScope {
            releases.take(DISCOVERY_SCOUT_ARTISTS).map { release ->
                async {
                    runCatchingPreservingCancellation {
                        val artistKey = com.luc4n3x.levyra.feature.discovery.discoveryPrimaryArtistKey(release.artist)
                        val albumKey = playbackTitleKey(release.title)
                        val candidates = if (isYandex) {
                            searchActiveSource("${release.artist} ${release.title}", DISCOVERY_ARTIST_LIMIT).orEmpty()
                        } else {
                            repository.search("${release.artist} ${release.title}", DISCOVERY_ARTIST_LIMIT, language)
                        }
                        candidates
                            .filter { candidate ->
                                artistKey.isNotBlank() &&
                                    com.luc4n3x.levyra.feature.discovery.discoveryArtistKeys(candidate.artist).contains(artistKey) &&
                                    (playbackTitleKey(candidate.album) == albumKey ||
                                        candidate.year.take(4).toIntOrNull()?.let { it in startYear..startYear + 9 } == true)
                            }
                            .take(2)
                    }.getOrDefault(emptyList())
                }
            }.flatMap { it.await() }
        }
    }

    private suspend fun discoveryNewMusic(market: String, language: String): List<Track> = coroutineScope {
        val apple = async {
            runCatchingPreservingCancellation {
                com.luc4n3x.levyra.data.apple.AppleMusicEditorialRepository.get(application)
                    .newMusic(market, language)?.page?.shelves.orEmpty()
                    .filter { it.kind == com.luc4n3x.levyra.data.apple.AppleCatalogShelfKind.Songs }
                    .flatMap { shelf -> shelf.items.mapNotNull(com.luc4n3x.levyra.data.apple.AppleCatalogTracks::fromItem) }
            }.getOrDefault(emptyList())
        }
        val fresh = async {
            runCatchingPreservingCancellation { chartsRepository.freshCurrentTracks(country = market, limit = DISCOVERY_SOURCE_LIMIT) }
                .getOrDefault(emptyList())
        }
        val tracks = fresh.await() + apple.await()
        if (tracks.isEmpty()) throw IllegalStateException("No new music available")
        tracks
    }

    private suspend fun discoveryFollowedReleases(): List<Track> {
        val snapshot = uiState.value
        val isYandex = snapshot.interfaceSettings.activeSource == SourceId.YANDEX
        val entries = snapshot.releaseRadar.sortedByDescending { it.isFresh }.take(DISCOVERY_RELEASE_RADAR_LIMIT)
        if (entries.isEmpty()) return emptyList()
        return coroutineScope {
            entries.map { entry ->
                async {
                    val artistKey = com.luc4n3x.levyra.feature.discovery.discoveryPrimaryArtistKey(entry.artistName)
                    runCatchingPreservingCancellation {
                        val query = releaseRadarSearchQuery(entry)
                        val results = if (isYandex) {
                            searchActiveSource(query, 4).orEmpty()
                        } else {
                            repository.search(query, 4, snapshot.languageCode)
                        }
                        results.firstOrNull { candidate ->
                            artistKey.isNotBlank() && com.luc4n3x.levyra.feature.discovery.discoveryArtistKeys(candidate.artist).contains(artistKey)
                        }
                    }.getOrNull()
                }
            }.mapNotNull { it.await() }
        }
    }

    private suspend fun discoveryArtistTracks(artist: String): List<Track> {
        val artistKey = com.luc4n3x.levyra.feature.discovery.discoveryPrimaryArtistKey(artist)
        if (artistKey.isBlank()) return emptyList()
        val tracks = if (uiState.value.interfaceSettings.activeSource == SourceId.YANDEX) {
            searchActiveSource(artist, DISCOVERY_ARTIST_LIMIT).orEmpty()
        } else {
            searchActiveSource(artist, DISCOVERY_ARTIST_LIMIT)
                ?: repository.search(artist, DISCOVERY_ARTIST_LIMIT, uiState.value.languageCode)
        }
        return tracks
            .filter { com.luc4n3x.levyra.feature.discovery.discoveryArtistKeys(it.artist).contains(artistKey) }
    }

    internal suspend fun resolveDiscoveryAudio(track: Track): Track? = withTimeoutOrNull(DISCOVERY_RESOLVE_TIMEOUT_MS) {
        try {
            val isDirectExternalOrigin =
                track.id.startsWith("yandex:") || track.source == "yandex_music" ||
                    track.id.startsWith("soundcloud:") || track.source == "soundcloud"
            val activeSource = uiState.value.interfaceSettings.activeSource
            val matched = when {
                isDirectExternalOrigin -> track
                activeSource != SourceId.YOUTUBE && activeSource != SourceId.HYBRID ->
                    matchActiveSourceCandidate(track) ?: youtubePlayableTrack(track) ?: matchDiscoveryCandidate(track)
                else -> youtubePlayableTrack(track) ?: matchDiscoveryCandidate(track)
            } ?: return@withTimeoutOrNull null
            val resolved = providerRouter.resolve(matched.copy(streamUrl = ""), false)
            if (resolved.id != matched.id || resolved.streamUrl.isBlank()) null
            else preserveEditorialArtwork(track, resolved)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            Timber.d(error, "Discovery preview resolution failed")
            null
        }
    }

    private suspend fun matchActiveSourceCandidate(track: Track): Track? {
        val query = "${track.title} ${track.artist}".trim()
        if (query.length < 2) return null
        val candidates = runCatchingPreservingCancellation { searchActiveSource(query, 5) }.getOrNull().orEmpty()
        if (candidates.isEmpty()) return null
        return candidates
            .asSequence()
            .filter { isPlaybackCandidateCompatible(track, it) }
            .filter { candidate ->
                track.durationMs <= 0L || candidate.durationMs <= 0L ||
                    kotlin.math.abs(candidate.durationMs - track.durationMs) <= DISCOVERY_MATCH_DURATION_TOLERANCE_MS
            }
            .map { it to playbackCandidateScore(track, it) }
            .filter { it.second >= DISCOVERY_MATCH_MIN_SCORE }
            .maxByOrNull { it.second }
            ?.first
            ?: candidates.firstOrNull { isPlaybackCandidateCompatible(track, it) }
    }

    private fun yandexDailySeeds(): List<Track> {
        val snapshot = uiState.value
        return discoveryProfile().seeds
            .filter { it.sourceId() == SourceId.YANDEX }
            .ifEmpty {
                (snapshot.favorites + snapshot.homeSections.flatMap { it.tracks })
                    .filter { it.sourceId() == SourceId.YANDEX && it.title.isNotBlank() }
                    .distinctBy(Track::id)
                    .take(CHART_DISCOVERY_SEEDS)
            }
    }

    private fun blendDiscoveryTracks(
        custom: List<Track>,
        primary: List<Track>,
        limit: Int
    ): List<Track> {
        if (custom.isEmpty()) return primary.take(limit)
        if (primary.isEmpty()) return custom.take(limit)
        val merged = ArrayList<Track>(limit)
        val seenKeys = HashSet<String>(limit * 2)
        fun tryAdd(track: Track) {
            if (merged.size >= limit) return
            val key = LevyraPersonalOrbit.identityKey(track).ifBlank { "id:${track.id}" }
            if (seenKeys.add(key)) merged.add(track)
        }
        var i = 0
        var j = 0
        while (merged.size < limit && (i < custom.size || j < primary.size)) {
            if (i < custom.size) tryAdd(custom[i++])
            if (j < primary.size) tryAdd(primary[j++])
        }
        return merged
    }

    private suspend fun matchDiscoveryCandidate(track: Track): Track? {
        val query = "${track.title} ${track.artist}".trim()
        if (query.length < 2) return null
        return repository.search(query, DISCOVERY_MATCH_SEARCH_LIMIT, uiState.value.languageCode)
            .asSequence()
            .filter { isPlaybackCandidateCompatible(track, it) && youtubePlayableTrack(it) != null }
            .filter { candidate ->
                track.durationMs <= 0L || candidate.durationMs <= 0L ||
                    kotlin.math.abs(candidate.durationMs - track.durationMs) <= DISCOVERY_MATCH_DURATION_TOLERANCE_MS
            }
            .map { it to playbackCandidateScore(track, it) }
            .filter { it.second >= DISCOVERY_MATCH_MIN_SCORE }
            .maxByOrNull { it.second }
            ?.first
            ?.let { LevyraPersonalOrbit.preferAlbumArtwork(youtubePlayableTrack(it) ?: it, track) }
    }
}
