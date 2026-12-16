package com.luc4n3x.levyra.viewmodel

import com.luc4n3x.levyra.data.SmartOrbitStore
import com.luc4n3x.levyra.domain.LevyraPersonalOrbit
import com.luc4n3x.levyra.domain.ListeningSignalRanker
import com.luc4n3x.levyra.domain.SmartOrbitCandidate
import com.luc4n3x.levyra.domain.SmartOrbitEngine
import com.luc4n3x.levyra.domain.SmartOrbitPool
import com.luc4n3x.levyra.domain.Track
import com.luc4n3x.levyra.feature.source.SourceId
import com.luc4n3x.levyra.feature.source.sourceId
import com.luc4n3x.levyra.player.queue.AutoQueueTombstones
import com.luc4n3x.levyra.player.queue.PersistentQueueEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PersonalOrbitController(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<LevyraUiState>,
    private val queueEngine: PersistentQueueEngine,
    private val smartOrbitStore: SmartOrbitStore,
    private val freshDiscoveryCandidates: suspend (List<Track>, Int) -> List<Track>
) {
    @Volatile
    var listeningSignals: com.luc4n3x.levyra.domain.ListeningSignalProfile? = null
    @Volatile var smartOrbitPool: SmartOrbitPool = SmartOrbitPool.Empty
        private set
    @Volatile var smartOrbitDiscoveries: List<Track> = emptyList()
        private set
    private val smartOrbitMutex = Mutex()
    private var smartOrbitRefreshJob: Job? = null
    private val smartOrbitRefreshMutex = Mutex()
    private var smartOrbitApplied = false
    @Volatile private var smartOrbitAppliedSource: SourceId? = null

    private fun Track.matchesSource(source: SourceId): Boolean =
        source == SourceId.HYBRID || sourceId() == source

    suspend fun reloadPool() {
        smartOrbitMutex.withLock { smartOrbitPool = smartOrbitStore.load() }
    }

    suspend fun recordRelated(track: Track, related: List<Track>) {
        smartOrbitMutex.withLock { smartOrbitPool = smartOrbitStore.recordRelated(track, related) }
    }

    fun recordExternalDiscovery(seed: Track, related: List<Track>) {
        val seedSource = seed.sourceId()
        val matchingRelated = related.filter { it.matchesSource(seedSource) }
        if (matchingRelated.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            recordRelated(seed, matchingRelated)
            val activeSource = uiState.value.interfaceSettings.activeSource
            if (activeSource == SourceId.HYBRID || activeSource == seedSource) {
                refreshSmartOrbit()
            }
        }
    }

    fun refreshSmartOrbit() {
        smartOrbitRefreshJob?.cancel()
        smartOrbitRefreshJob = scope.launch(Dispatchers.Default) {
            smartOrbitRefreshMutex.withLock {
                val activeSource = uiState.value.interfaceSettings.activeSource
                val freshBlocked = smartOrbitFreshDiscoveryBlock(activeSource)
                val discoveries = computeSmartOrbitDiscoveries(freshBlocked, activeSource)
                val sourceChanged = smartOrbitAppliedSource != activeSource
                val retireRestored = !smartOrbitApplied && !smartOrbitPool.isEmpty
                smartOrbitApplied = true
                smartOrbitAppliedSource = activeSource
                if (discoveries == smartOrbitDiscoveries && !retireRestored && !sourceChanged) return@withLock
                smartOrbitDiscoveries = discoveries
                uiState.update { current ->
                    if (current.interfaceSettings.activeSource != activeSource) return@update current
                    current.copy(
                        personalOrbitTracks = rankSmartOrbit(
                            buildSmartOrbit(current),
                            current.recommendationFeedback
                        )
                    )
                }
            }
        }
    }

    fun refreshOrbitForActiveSource(discoveryTracks: List<Track> = emptyList()) {
        smartOrbitRefreshJob?.cancel()
        smartOrbitRefreshJob = scope.launch(Dispatchers.Default) {
            smartOrbitRefreshMutex.withLock {
                val snapshot = uiState.value
                val activeSource = snapshot.interfaceSettings.activeSource
                val matchingIncoming = discoveryTracks.filter { it.matchesSource(activeSource) }
                if (matchingIncoming.isNotEmpty()) {
                    val anchorSeeds = (snapshot.favorites + snapshot.recentListens)
                        .filter { it.matchesSource(activeSource) && it.title.isNotBlank() }
                        .distinctBy(SmartOrbitEngine::trackKey)
                        .take(2)
                        .ifEmpty { listOfNotNull(matchingIncoming.firstOrNull()) }
                    smartOrbitMutex.withLock {
                        var updatedPool = smartOrbitPool
                        for (seed in anchorSeeds) {
                            updatedPool = smartOrbitStore.recordRelated(seed, matchingIncoming)
                        }
                        smartOrbitPool = updatedPool
                    }
                }
                val freshBlocked = smartOrbitFreshDiscoveryBlock(activeSource)
                val discoveries = computeSmartOrbitDiscoveries(freshBlocked, activeSource)
                smartOrbitDiscoveries = discoveries
                smartOrbitApplied = true
                smartOrbitAppliedSource = activeSource
                uiState.update { current ->
                    if (current.interfaceSettings.activeSource != activeSource) return@update current
                    val orbit = buildSmartOrbit(current, extraDiscoveries = matchingIncoming)
                    current.copy(
                        personalOrbitTracks = rankSmartOrbit(orbit, current.recommendationFeedback)
                    )
                }
            }
        }
    }

    private suspend fun smartOrbitFreshDiscoveryBlock(activeSource: SourceId): ((Track) -> Boolean)? {
        val pool = smartOrbitPool
        if (!uiState.value.automationSettings.freshDiscovery.enabled || pool.isEmpty) return null
        val tracks = pool.candidates
            .map(SmartOrbitCandidate::track)
            .filter { it.matchesSource(activeSource) }
        if (tracks.isEmpty()) return null
        val kept = freshDiscoveryCandidates(tracks, 0)
        if (kept.size == tracks.size) return null
        val keptKeys = kept.mapTo(HashSet(kept.size * 2), SmartOrbitEngine::trackKey)
        val excludedKeys = tracks.asSequence().map(SmartOrbitEngine::trackKey).filterNot(keptKeys::contains).toHashSet()
        return { track -> SmartOrbitEngine.trackKey(track) in excludedKeys }
    }

    private fun computeSmartOrbitDiscoveries(
        freshBlocked: ((Track) -> Boolean)?,
        activeSource: SourceId = uiState.value.interfaceSettings.activeSource
    ): List<Track> {
        val pool = smartOrbitPool
        if (pool.isEmpty) return emptyList()
        val sourceCandidates = pool.candidates.filter { it.track.matchesSource(activeSource) }
        if (sourceCandidates.isEmpty()) return emptyList()
        val sourcePool = SmartOrbitPool(sourceCandidates)
        val snapshot = uiState.value
        val rejected = queueEngine.rejectedAutomaticKeys()
        val profile = listeningSignals?.copy(feedback = snapshot.recommendationFeedback)
        val heardArtistsByTitle = HashMap<String, MutableSet<String>>()
        (snapshot.recentSearches + snapshot.recentListens + snapshot.favorites).forEach { track ->
            val title = LevyraPersonalOrbit.musicTitleKey(track)
            if (title.isNotBlank()) heardArtistsByTitle.getOrPut(title) { HashSet() } += LevyraPersonalOrbit.artistKeys(track)
        }
        return SmartOrbitEngine.discoveries(
            pool = sourcePool,
            profile = profile,
            isBlocked = { track ->
                snapshot.artistExclusions.excludesTrack(track) ||
                    isRejectedAutomatic(track, rejected) ||
                    isHeardRecording(track, heardArtistsByTitle) ||
                    freshBlocked?.invoke(track) == true
            }
        )
    }

    private fun isHeardRecording(track: Track, heardArtistsByTitle: Map<String, Set<String>>): Boolean {
        if (heardArtistsByTitle.isEmpty()) return false
        val artists = heardArtistsByTitle[LevyraPersonalOrbit.musicTitleKey(track)] ?: return false
        val candidateArtists = LevyraPersonalOrbit.artistKeys(track)
        return artists.isEmpty() || candidateArtists.isEmpty() || candidateArtists.any(artists::contains)
    }

    private fun isRejectedAutomatic(track: Track, rejected: Set<String>): Boolean =
        rejected.isNotEmpty() && AutoQueueTombstones.rejectionKeys(track).any(rejected::contains)

    fun smartOrbitExclusion(): (Track) -> Boolean = smartOrbitExclusionFor(smartOrbitDiscoveries)

    private fun smartOrbitExclusionFor(discoveries: List<Track>): (Track) -> Boolean {
        val pool = smartOrbitPool
        val rejected = queueEngine.rejectedAutomaticKeys()
        if (pool.isEmpty && rejected.isEmpty()) return { false }
        return { track ->
            isRejectedAutomatic(track, rejected) ||
                (pool.contains(track) && discoveries.none { LevyraPersonalOrbit.sameRecording(it, track) })
        }
    }

    private fun buildSmartOrbit(
        current: LevyraUiState,
        extraDiscoveries: List<Track> = emptyList()
    ): List<Track> {
        val activeSource = current.interfaceSettings.activeSource
        val matchesActive: (Track) -> Boolean = { it.matchesSource(activeSource) }
        val filteredSections = current.homeSections.mapNotNull { section ->
            val matchingTracks = section.tracks.filter(matchesActive)
            if (matchingTracks.isEmpty()) null else section.copy(tracks = matchingTracks)
        }
        val filteredExtra = extraDiscoveries.filter(matchesActive)
        val effectiveDiscoveries = (smartOrbitDiscoveries.filter(matchesActive) + filteredExtra)
            .distinctBy(LevyraPersonalOrbit::identityKey)
        return LevyraPersonalOrbit.build(
            currentTrack = current.currentTrack?.takeIf(matchesActive),
            recentSearches = current.recentSearches.filter(matchesActive),
            favorites = current.favorites.filter(matchesActive),
            tracks = (current.tracks.filter(matchesActive) + filteredExtra),
            homeSections = filteredSections,
            charts = current.charts.filter(matchesActive),
            cachedOrbit = current.personalOrbitTracks.filter(matchesActive),
            limit = LevyraPersonalOrbit.DISPLAY_LIMIT,
            languageCode = current.languageCode,
            discoveries = effectiveDiscoveries,
            excluded = smartOrbitExclusionFor(effectiveDiscoveries)
        )
    }

    fun rankSmartOrbit(
        tracks: List<Track>,
        feedback: com.luc4n3x.levyra.domain.RecommendationFeedback
    ): List<Track> {
        val signals = listeningSignals ?: return tracks
        return ListeningSignalRanker.rank(
            candidates = tracks,
            profile = signals.copy(feedback = feedback),
            limit = tracks.size,
            dropSuppressed = false,
            bonusScores = smartOrbitPool.bonusScores
        )
    }
}
