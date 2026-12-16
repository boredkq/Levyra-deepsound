package com.luc4n3x.levyra.data.yandex

import com.luc4n3x.levyra.data.ArtworkTier
import com.luc4n3x.levyra.data.ArtworkUrlResolver
import com.luc4n3x.levyra.data.HomeEditorialEngine
import com.luc4n3x.levyra.data.YoutubeMusicPlaylistDetail
import com.luc4n3x.levyra.data.buildPersonalizedHomeAlbumShelf
import com.luc4n3x.levyra.data.fullResolutionArtworkUrl
import com.luc4n3x.levyra.domain.AlbumDetail
import com.luc4n3x.levyra.domain.AlbumHit
import com.luc4n3x.levyra.domain.HomeCollectionKind
import com.luc4n3x.levyra.domain.HomeSection
import com.luc4n3x.levyra.domain.LevyraPersonalOrbit
import com.luc4n3x.levyra.domain.SearchResults
import com.luc4n3x.levyra.domain.Track
import com.luc4n3x.levyra.feature.providers.LevyraCatalogProvider
import com.luc4n3x.levyra.feature.providers.LevyraProviderHealthTracker
import com.luc4n3x.levyra.feature.providers.LevyraProviderRouter
import com.luc4n3x.levyra.feature.source.SourceId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YandexEcosystemIntegrationTest {

    @Test
    fun personalOrbit_hasSquareAlbumArtwork_returnsTrueForYandexAvatars() {
        val yandexTrack = yandexTrack(
            id = "yandex:101",
            title = "Kosandra",
            artist = "Miyagi & Andy Panda",
            thumbnailUrl = "https://avatars.yandex.net/get-music-content/1234/abcd/200x200",
            largeThumbnailUrl = "https://avatars.yandex.net/get-music-content/1234/abcd/800x800"
        )
        val thumbOnlyYandexTrack = yandexTrack.copy(largeThumbnailUrl = "")
        val youtubeVideoFrameTrack = youtubeTrack(
            id = "dQw4w9WgXcQ",
            title = "Video Cut",
            artist = "Some Artist",
            thumbnailUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            largeThumbnailUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        )

        assertTrue(LevyraPersonalOrbit.hasSquareAlbumArtwork(yandexTrack))
        assertTrue(LevyraPersonalOrbit.hasSquareAlbumArtwork(thumbOnlyYandexTrack))
        assertFalse(LevyraPersonalOrbit.hasSquareAlbumArtwork(youtubeVideoFrameTrack))
    }

    @Test
    fun personalOrbit_build_keepsYandexTracksAndDoesNotOverwriteWithYoutubeDuplicate() {
        val yandexPrimary = yandexTrack(
            id = "yandex:1001",
            title = "Kosandra",
            artist = "Miyagi & Andy Panda",
            album = "YAMAKASI",
            durationMs = 221_000L,
            albumBrowseId = "yandex:album:77",
            artistBrowseIds = listOf("yandex:artist:45"),
            metadataConfidence = 50
        )
        val yandexSecond = yandexTrack(
            id = "yandex:1002",
            title = "Minor",
            artist = "Miyagi & Andy Panda",
            album = "YAMAKASI",
            durationMs = 175_000L,
            albumBrowseId = "yandex:album:77",
            artistBrowseIds = listOf("yandex:artist:45")
        )
        // Higher metadata score on YouTube side to verify Yandex origin still wins.
        val youtubeDuplicate = youtubeTrack(
            id = "dQw4w9WgXcQ",
            title = "Kosandra",
            artist = "Miyagi & Andy Panda",
            album = "YAMAKASI",
            durationMs = 221_000L,
            isrc = "RUABC2000001",
            counterpartVideoId = "dQw4w9WgXcQ",
            albumBrowseId = "MPREb_yt_dup",
            artistBrowseIds = listOf("UC_yt_dup"),
            metadataConfidence = 100
        )

        // Ordering A: YouTube duplicate arrives first in recentSearches, Yandex arrives in favorites.
        val orbitWithYoutubeFirst = LevyraPersonalOrbit.build(
            currentTrack = null,
            recentSearches = listOf(youtubeDuplicate),
            favorites = listOf(yandexPrimary, yandexSecond),
            tracks = emptyList(),
            homeSections = emptyList(),
            charts = emptyList(),
            languageCode = "ru"
        )

        val kosandraFromA = orbitWithYoutubeFirst.firstOrNull { it.title == "Kosandra" }
        assertNotNull(kosandraFromA)
        assertEquals("yandex:1001", kosandraFromA!!.id)
        assertEquals(YandexMusicAudioProvider.PROVIDER_ID, kosandraFromA.source)
        assertEquals("yandex:album:77", kosandraFromA.albumBrowseId)
        assertEquals(listOf("yandex:artist:45"), kosandraFromA.artistBrowseIds)
        assertTrue(orbitWithYoutubeFirst.any { it.id == "yandex:1002" })
        assertTrue(orbitWithYoutubeFirst.none { it.id == "dQw4w9WgXcQ" })

        // Ordering B: Yandex arrives first in favorites, YouTube duplicate arrives in charts/tracks.
        val orbitWithYandexFirst = LevyraPersonalOrbit.build(
            currentTrack = null,
            recentSearches = emptyList(),
            favorites = listOf(yandexPrimary, yandexSecond),
            tracks = listOf(youtubeDuplicate),
            homeSections = emptyList(),
            charts = listOf(youtubeDuplicate),
            languageCode = "ru"
        )

        val kosandraFromB = orbitWithYandexFirst.firstOrNull { it.title == "Kosandra" }
        assertNotNull(kosandraFromB)
        assertEquals("yandex:1001", kosandraFromB!!.id)
        assertEquals(YandexMusicAudioProvider.PROVIDER_ID, kosandraFromB.source)
        assertEquals("yandex:album:77", kosandraFromB.albumBrowseId)
        assertEquals(listOf("yandex:artist:45"), kosandraFromB.artistBrowseIds)
        assertTrue(orbitWithYandexFirst.none { it.id == "dQw4w9WgXcQ" })
    }

    @Test
    fun homeAlbumShelf_producesYandexAlbumHits_andIgnoresBezAlboma() {
        val validYandexTrack = yandexTrack(
            id = "yandex:2001",
            title = "Minor",
            artist = "Miyagi & Andy Panda",
            album = "YAMAKASI",
            year = "2020",
            albumBrowseId = "yandex:album:123",
            artistBrowseIds = listOf("yandex:artist:45")
        )
        val noAlbumYandexTrack = yandexTrack(
            id = "yandex:2002",
            title = "Loose Cut",
            artist = "Miyagi",
            album = "Без альбома",
            albumBrowseId = "yandex:album:999",
            artistBrowseIds = listOf("yandex:artist:45")
        )

        val shelf = buildPersonalizedHomeAlbumShelf(
            primaryAlbums = emptyList(),
            personalTracks = listOf(validYandexTrack, noAlbumYandexTrack),
            recentTracks = emptyList(),
            favoriteTracks = emptyList(),
            quickPickTracks = emptyList(),
            localizedReleaseTracks = emptyList(),
            localizedSections = emptyList(),
            chartTracks = emptyList(),
            fallbackTracks = emptyList()
        )

        assertEquals(1, shelf.size)
        val hit = shelf.single()
        assertEquals("YAMAKASI", hit.title)
        assertEquals("Miyagi & Andy Panda", hit.artist)
        assertEquals("yandex:album:123", hit.browseId)
        assertEquals("yandex:artist:45", hit.artistBrowseId)
        assertEquals("2020", hit.year)
        assertTrue(shelf.none { it.title.equals("Без альбома", ignoreCase = true) })
        assertTrue(shelf.none { it.browseId == "yandex:album:999" })
    }

    @Test
    fun homeEditorialEngine_buildCollections_filtersOutYoutubeTracks_andBuildsYandexGenreCollections() {
        val yandexTracks = listOf(
            yandexTrack(
                id = "yandex:3001",
                title = "Neon Pulse",
                artist = "Saluki",
                album = "Wild East",
                moodTags = YandexMusicAudioProvider.yandexGenreToMoodTags("rusrap"),
                energy = 80
            ),
            yandexTrack(
                id = "yandex:3002",
                title = "Night Step",
                artist = "Miyagi",
                album = "YAMAKASI",
                moodTags = YandexMusicAudioProvider.yandexGenreToMoodTags("rusrap"),
                energy = 78
            ),
            yandexTrack(
                id = "yandex:3003",
                title = "Electric Dawn",
                artist = "Cream Soda",
                album = "Internet Friends",
                moodTags = YandexMusicAudioProvider.yandexGenreToMoodTags("electronics"),
                energy = 88
            ),
            yandexTrack(
                id = "yandex:3004",
                title = "Velvet Sky",
                artist = "Zivert",
                album = "Vinyl",
                moodTags = YandexMusicAudioProvider.yandexGenreToMoodTags("ruspop"),
                energy = 72
            ),
            yandexTrack(
                id = "yandex:3005",
                title = "Quiet Harbor",
                artist = "Sirotkin",
                album = "Solaris",
                moodTags = YandexMusicAudioProvider.yandexGenreToMoodTags("indie"),
                energy = 50
            ),
            yandexTrack(
                id = "yandex:3006",
                title = "Soft Rain",
                artist = "Mujuice",
                album = "Melancholium",
                moodTags = YandexMusicAudioProvider.yandexGenreToMoodTags("chill"),
                energy = 40
            )
        )
        val youtubeTracks = (1..6).map { index ->
            youtubeTrack(
                id = "yttrack000$index",
                title = "YouTube Song $index",
                artist = "YT Artist $index",
                album = "YT Album $index",
                moodTags = setOf("pop", "rap", "chill", "focus")
            )
        }

        val collections = HomeEditorialEngine.buildCollections(
            homeSections = listOf(
                HomeSection("Чарт", yandexTracks + youtubeTracks),
                HomeSection("YouTube Only", youtubeTracks)
            ),
            newReleaseTracks = youtubeTracks.take(2),
            personalTracks = yandexTracks.take(4) + youtubeTracks.take(2),
            resonanceTracks = emptyList(),
            quickPickTracks = youtubeTracks,
            chartTracks = yandexTracks + youtubeTracks,
            favorites = yandexTracks.takeLast(3) + youtubeTracks.take(2),
            libraryTracks = emptyList(),
            includeFresh = false,
            nowMillis = 1_753_276_800_000L,
            isYandexSource = true
        )

        assertTrue(collections.isNotEmpty())
        collections.forEach { collection ->
            assertTrue("Collection ${collection.id} must have tracks", collection.tracks.isNotEmpty())
            assertTrue(
                "Collection ${collection.id} leaked non-Yandex tracks: ${collection.tracks.map { it.id }}",
                collection.tracks.all { it.id.startsWith("yandex:") || it.source == YandexMusicAudioProvider.PROVIDER_ID }
            )
        }
        val expectedGenreKinds = setOf(
            HomeCollectionKind.Rap,
            HomeCollectionKind.Pop,
            HomeCollectionKind.Chill,
            HomeCollectionKind.Focus,
            HomeCollectionKind.Local,
            HomeCollectionKind.Workout
        )
        assertTrue(
            "Expected at least one genre/mood-driven collection from Yandex tracks",
            collections.any { it.kind in expectedGenreKinds }
        )
    }

    @Test
    fun artworkUrlResolver_resizesYandexAvatarsAcrossAllTiers() {
        val sizedUrl = "https://avatars.yandex.net/get-music-content/12345/abcdef/400x400"
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/200x200",
            ArtworkUrlResolver.resolve(sizedUrl, ArtworkTier.Thumbnail)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/400x400",
            ArtworkUrlResolver.resolve(sizedUrl, ArtworkTier.Card)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/800x800",
            ArtworkUrlResolver.resolve(sizedUrl, ArtworkTier.Detail)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/1000x1000",
            ArtworkUrlResolver.resolve(sizedUrl, ArtworkTier.Full)
        )

        val templatedUrl = "https://avatars.yandex.net/get-music-content/12345/abcdef/%%"
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/200x200",
            ArtworkUrlResolver.resolve(templatedUrl, ArtworkTier.Thumbnail)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/400x400",
            ArtworkUrlResolver.resolve(templatedUrl, ArtworkTier.Card)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/800x800",
            ArtworkUrlResolver.resolve(templatedUrl, ArtworkTier.Detail)
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/1000x1000",
            ArtworkUrlResolver.resolve(templatedUrl, ArtworkTier.Full)
        )

        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcdef/1000x1000",
            fullResolutionArtworkUrl("https://avatars.yandex.net/get-music-content/12345/abcdef/200x200")
        )
    }

    @Test
    fun providerRouter_nullAlbumDetailAndPlaylist_doNotTripCircuitBreaker() = runBlocking {
        val healthTracker = LevyraProviderHealthTracker(failureThreshold = 3, cooldownMs = 60_000L)
        val yandexSearchCalls = AtomicInteger(0)
        val fallbackSearchCalls = AtomicInteger(0)
        val expectedTrack = yandexTrack(
            id = "yandex:5001",
            title = "Found On Yandex",
            artist = "Miyagi"
        )

        val yandexCatalog = object : LevyraCatalogProvider {
            override val id: String = YandexMusicAudioProvider.PROVIDER_ID
            override val priority: Int = 20
            override val sourceId: SourceId = SourceId.YANDEX

            override suspend fun searchEverything(query: String, languageCode: String): SearchResults {
                yandexSearchCalls.incrementAndGet()
                return SearchResults(topTrack = expectedTrack, songs = listOf(expectedTrack))
            }

            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? = null

            override suspend fun playlist(
                playlistId: String,
                languageCode: String,
                limit: Int
            ): YoutubeMusicPlaylistDetail? = null
        }

        val fallbackCatalog = object : LevyraCatalogProvider {
            override val id: String = "memory_catalog"
            override val priority: Int = 90
            override val sourceId: SourceId? = null

            override suspend fun searchEverything(query: String, languageCode: String): SearchResults {
                fallbackSearchCalls.incrementAndGet()
                val fallbackTrack = youtubeTrack(id = "fallback001", title = "Fallback", artist = "Cache")
                return SearchResults(topTrack = fallbackTrack, songs = listOf(fallbackTrack))
            }

            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? = null

            override suspend fun playlist(
                playlistId: String,
                languageCode: String,
                limit: Int
            ): YoutubeMusicPlaylistDetail? = null
        }

        val router = LevyraProviderRouter(
            catalogProviders = listOf(yandexCatalog, fallbackCatalog),
            playbackProviders = emptyList(),
            healthTracker = healthTracker,
            activeSource = { SourceId.YANDEX }
        )
        val probeAlbum = AlbumHit(
            title = "Missing Album",
            artist = "Unknown",
            year = "2025",
            thumbnailUrl = "https://avatars.yandex.net/get-music-content/1/1/400x400",
            query = "Missing Album",
            browseId = "yandex:album:404"
        )

        repeat(5) {
            assertNull(router.albumDetail(probeAlbum, "ru"))
            assertNull(router.playlist("yandex:playlist:404", "ru", 50))
        }

        assertTrue(healthTracker.available(YandexMusicAudioProvider.PROVIDER_ID))
        val preSearchHealth = router.health().firstOrNull { it.providerId == YandexMusicAudioProvider.PROVIDER_ID }
        if (preSearchHealth != null) {
            assertEquals(0, preSearchHealth.consecutiveFailures)
            assertEquals(0L, preSearchHealth.totalFailures)
            assertEquals(0L, preSearchHealth.circuitOpenUntilMs)
        }

        val searchResult = router.searchEverything("Miyagi", "ru")

        assertEquals(1, yandexSearchCalls.get())
        assertEquals(0, fallbackSearchCalls.get())
        assertEquals("yandex:5001", searchResult.songs.single().id)
        assertTrue(healthTracker.available(YandexMusicAudioProvider.PROVIDER_ID))
        val postSearchHealth = router.health().first { it.providerId == YandexMusicAudioProvider.PROVIDER_ID }
        assertEquals(1L, postSearchHealth.totalSuccesses)
        assertEquals(0L, postSearchHealth.totalFailures)
        assertEquals(0, postSearchHealth.consecutiveFailures)
        assertEquals(0L, postSearchHealth.circuitOpenUntilMs)
    }

    private fun yandexTrack(
        id: String,
        title: String,
        artist: String,
        album: String = "Test Album",
        durationMs: Long = 200_000L,
        thumbnailUrl: String = "https://avatars.yandex.net/get-music-content/1/${id.replace(':', '_')}/200x200",
        largeThumbnailUrl: String = "https://avatars.yandex.net/get-music-content/1/${id.replace(':', '_')}/800x800",
        moodTags: Set<String> = emptySet(),
        energy: Int = 65,
        year: String = "2024",
        albumBrowseId: String = "",
        artistBrowseIds: List<String> = emptyList(),
        metadataConfidence: Int = 70
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        streamUrl = "",
        videoUrl = "",
        thumbnailUrl = thumbnailUrl,
        largeThumbnailUrl = largeThumbnailUrl,
        source = YandexMusicAudioProvider.PROVIDER_ID,
        moodTags = moodTags,
        energy = energy,
        vocal = 50,
        replayScore = 20,
        cacheScore = 10,
        accentStart = 0xFFFFCC00.toInt(),
        accentEnd = 0xFFFF5500.toInt(),
        releaseDate = year,
        year = year,
        albumBrowseId = albumBrowseId,
        artistBrowseIds = artistBrowseIds,
        metadataConfidence = metadataConfidence
    )

    private fun youtubeTrack(
        id: String,
        title: String,
        artist: String,
        album: String = "YT Album",
        durationMs: Long = 200_000L,
        thumbnailUrl: String = "https://lh3.googleusercontent.com/$id=w544-h544",
        largeThumbnailUrl: String = "https://lh3.googleusercontent.com/$id=w1200-h1200",
        moodTags: Set<String> = emptySet(),
        isrc: String = "",
        counterpartVideoId: String = "",
        albumBrowseId: String = "",
        artistBrowseIds: List<String> = emptyList(),
        metadataConfidence: Int = 80
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        streamUrl = "",
        videoUrl = "https://www.youtube.com/watch?v=$id",
        thumbnailUrl = thumbnailUrl,
        largeThumbnailUrl = largeThumbnailUrl,
        source = "YouTube Music",
        moodTags = moodTags,
        energy = 60,
        vocal = 50,
        replayScore = 40,
        cacheScore = 40,
        accentStart = 0xFF3366FF.toInt(),
        accentEnd = 0xFF6633FF.toInt(),
        isrc = isrc,
        albumBrowseId = albumBrowseId,
        artistBrowseIds = artistBrowseIds,
        counterpartVideoId = counterpartVideoId,
        metadataConfidence = metadataConfidence
    )
}
