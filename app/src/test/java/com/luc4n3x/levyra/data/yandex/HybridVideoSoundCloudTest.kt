package com.luc4n3x.levyra.data.yandex

import com.luc4n3x.levyra.data.YoutubeMusicPlaylistDetail
import com.luc4n3x.levyra.domain.AlbumDetail
import com.luc4n3x.levyra.domain.AlbumHit
import com.luc4n3x.levyra.domain.SearchResults
import com.luc4n3x.levyra.domain.Track
import com.luc4n3x.levyra.feature.providers.LevyraCatalogProvider
import com.luc4n3x.levyra.feature.providers.LevyraPlaybackProvider
import com.luc4n3x.levyra.feature.providers.LevyraProviderMissException
import com.luc4n3x.levyra.feature.providers.LevyraProviderRouter
import com.luc4n3x.levyra.feature.source.SourceId
import com.luc4n3x.levyra.feature.source.includes
import com.luc4n3x.levyra.ui.player.PlayerSourceBrandKind
import com.luc4n3x.levyra.ui.player.SoundCloudBrandLightText
import com.luc4n3x.levyra.ui.player.SoundCloudBrandOrange
import com.luc4n3x.levyra.ui.player.YandexMusicBrandLightText
import com.luc4n3x.levyra.ui.player.YandexMusicBrandRed
import com.luc4n3x.levyra.ui.player.YandexMusicBrandYellow
import com.luc4n3x.levyra.ui.player.canShowVideoModeSwitch
import com.luc4n3x.levyra.ui.player.resolvePlayerSourceBrand
import com.luc4n3x.levyra.viewmodel.isOfficialVideoSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridVideoSoundCloudTest {

    private fun sampleTrack(
        id: String,
        title: String = "Track $id",
        artist: String = "Artist",
        source: String = "youtube",
        videoUrl: String = "",
        videoStreamUrl: String = "",
        streamUrl: String = "",
        videoType: String = "",
        counterpartVideoId: String = "",
        artistBrowseIds: List<String> = emptyList()
    ): Track = Track(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        durationMs = 200_000L,
        streamUrl = streamUrl,
        videoUrl = videoUrl,
        videoStreamUrl = videoStreamUrl,
        thumbnailUrl = "https://avatars.yandex.net/get-music-content/1/abc/200x200",
        largeThumbnailUrl = "https://avatars.yandex.net/get-music-content/1/abc/800x800",
        moodTags = emptySet(),
        energy = 50,
        vocal = 50,
        replayScore = 0,
        cacheScore = 0,
        accentStart = 0,
        accentEnd = 0,
        source = source,
        videoType = videoType,
        counterpartVideoId = counterpartVideoId,
        artistBrowseIds = artistBrowseIds
    )

    @Test
    fun sourceId_hybridIncludesAllConcreteOrigins() {
        assertEquals(SourceId.HYBRID, SourceId.from("hybrid"))
        assertEquals(SourceId.HYBRID, SourceId.from("HYBRID"))
        assertTrue(SourceId.HYBRID.includes(SourceId.YOUTUBE))
        assertTrue(SourceId.HYBRID.includes(SourceId.YANDEX))
        assertTrue(SourceId.HYBRID.includes(SourceId.SOUNDCLOUD))
        assertFalse(SourceId.YANDEX.includes(SourceId.YOUTUBE))
    }

    @Test
    fun providerRouter_hybridSearchEverything_queriesAllThreeAndInterleavesSongs() = runBlocking {
        val ytProvider = object : LevyraCatalogProvider {
            override val id = "youtube_music"
            override val priority = 10
            override val sourceId = SourceId.YOUTUBE
            override suspend fun searchEverything(query: String, languageCode: String) = SearchResults(
                topTrack = sampleTrack("dQw4w9WgXcQ", "YT 1", source = "youtube"),
                songs = listOf(
                    sampleTrack("dQw4w9WgXcQ", "YT 1", source = "youtube"),
                    sampleTrack("9bZkp7q19f0", "YT 2", source = "youtube")
                )
            )
            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? = null
            override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? = null
        }

        val yandexProvider = object : LevyraCatalogProvider {
            override val id = "yandex_music"
            override val priority = 20
            override val sourceId = SourceId.YANDEX
            override suspend fun searchEverything(query: String, languageCode: String) = SearchResults(
                topTrack = sampleTrack("yandex:101", "YM 1", source = "yandex_music"),
                songs = listOf(
                    sampleTrack("yandex:101", "YM 1", source = "yandex_music"),
                    sampleTrack("yandex:102", "YM 2", source = "yandex_music")
                )
            )
            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? = null
            override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? = null
        }

        val scProvider = object : LevyraCatalogProvider {
            override val id = "soundcloud"
            override val priority = 15
            override val sourceId = SourceId.SOUNDCLOUD
            override suspend fun searchEverything(query: String, languageCode: String) = SearchResults(
                topTrack = sampleTrack("soundcloud:501", "SC 1", source = "soundcloud"),
                songs = listOf(
                    sampleTrack("soundcloud:501", "SC 1", source = "soundcloud")
                )
            )
            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? = null
            override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? = null
        }

        val router = LevyraProviderRouter(
            catalogProviders = listOf(ytProvider, scProvider, yandexProvider),
            playbackProviders = emptyList(),
            activeSource = { SourceId.HYBRID }
        )

        val results = router.searchEverything("test", "ru")
        assertEquals(5, results.songs.size)
        val firstThreeSources = results.songs.take(3).map { it.source }.toSet()
        assertEquals(setOf("youtube", "soundcloud", "yandex_music"), firstThreeSources)
    }

    @Test
    fun providerRouter_hybridAlbumDetail_prioritizesYandexForYandexIdsAndYoutubeOtherwise() = runBlocking {
        val calls = mutableListOf<String>()
        val ytProvider = object : LevyraCatalogProvider {
            override val id = "youtube_music"
            override val priority = 10
            override val sourceId = SourceId.YOUTUBE
            override suspend fun searchEverything(query: String, languageCode: String) = SearchResults()
            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? {
                calls += "yt"
                return if (album.browseId.startsWith("MPRE")) {
                    AlbumDetail(album = album, description = "", tracks = listOf(sampleTrack("dQw4w9WgXcQ")))
                } else null
            }
            override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? = null
        }

        val yandexProvider = object : LevyraCatalogProvider {
            override val id = "yandex_music"
            override val priority = 20
            override val sourceId = SourceId.YANDEX
            override suspend fun searchEverything(query: String, languageCode: String) = SearchResults()
            override suspend fun albumDetail(album: AlbumHit, languageCode: String): AlbumDetail? {
                calls += "ym"
                return if (album.browseId.startsWith("yandex:album:")) {
                    AlbumDetail(album = album, description = "", tracks = listOf(sampleTrack("yandex:77", source = "yandex_music")))
                } else null
            }
            override suspend fun playlist(playlistId: String, languageCode: String, limit: Int): YoutubeMusicPlaylistDetail? = null
        }

        val router = LevyraProviderRouter(
            catalogProviders = listOf(ytProvider, yandexProvider),
            playbackProviders = emptyList(),
            activeSource = { SourceId.HYBRID }
        )

        val yandexAlbum = AlbumHit(
            title = "YM Album",
            artist = "A",
            year = "2026",
            thumbnailUrl = "",
            query = "YM Album",
            browseId = "yandex:album:999"
        )
        val ymDetail = router.albumDetail(yandexAlbum, "ru")
        assertNotNull(ymDetail)
        assertEquals(listOf("ym"), calls)

        calls.clear()
        val ytAlbum = AlbumHit(
            title = "YT Album",
            artist = "B",
            year = "2026",
            thumbnailUrl = "",
            query = "YT Album",
            browseId = "MPREb_123"
        )
        val ytDetail = router.albumDetail(ytAlbum, "ru")
        assertNotNull(ytDetail)
        assertEquals(listOf("yt"), calls)
    }

    @Test
    fun providerRouter_yandexTrackVideoMode_routesToYoutubeVideoAndBackToYandexAudio() = runBlocking {
        val yandexPlayback = object : LevyraPlaybackProvider {
            override val id = "yandex_music"
            override val priority = 20
            override fun owns(track: Track): Boolean = track.id.startsWith("yandex:") || track.source == "yandex_music"
            override suspend fun resolve(track: Track, videoMode: Boolean): Track =
                track.copy(streamUrl = "https://storage.mds.yandex.net/get-mp3/track.mp3")
            override suspend fun resolveForOffline(track: Track): Track = resolve(track, false)
        }

        val nativeYoutubePlayback = object : LevyraPlaybackProvider {
            override val id = "youtube_native"
            override val priority = 10
            override fun owns(track: Track): Boolean = !track.id.startsWith("yandex:") && track.source != "yandex_music"
            override suspend fun resolve(track: Track, videoMode: Boolean): Track {
                if (!videoMode) throw LevyraProviderMissException("video only in test")
                return track.copy(
                    streamUrl = "https://rr1.googlevideo.com/audio.m4a",
                    videoStreamUrl = "https://rr1.googlevideo.com/video.mp4"
                )
            }
            override suspend fun resolveForOffline(track: Track): Track = resolve(track, false)
        }

        val router = LevyraProviderRouter(
            catalogProviders = emptyList(),
            playbackProviders = listOf(nativeYoutubePlayback, yandexPlayback),
            activeSource = { SourceId.HYBRID }
        )

        val yandexWithMatchedVideo = sampleTrack(
            id = "yandex:555",
            source = "yandex_music",
            videoUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            counterpartVideoId = "dQw4w9WgXcQ",
            videoType = "MUSIC_VIDEO_TYPE_OMV"
        )

        val videoResolved = router.resolve(yandexWithMatchedVideo, videoMode = true)
        assertEquals("yandex:555", videoResolved.id)
        assertEquals("yandex_music", videoResolved.source)
        assertEquals("https://rr1.googlevideo.com/video.mp4", videoResolved.videoStreamUrl)

        val cleanYandexAudio = sampleTrack(id = "yandex:555", source = "yandex_music")
        val audioResolved = router.resolve(cleanYandexAudio, videoMode = false)
        assertEquals("yandex:555", audioResolved.id)
        assertEquals("https://storage.mds.yandex.net/get-mp3/track.mp3", audioResolved.streamUrl)
        assertEquals("", audioResolved.videoStreamUrl)
    }

    @Test
    fun videoMatching_yandexArtistBrowseId_doesNotBlockOfficialYoutubeVideoBadge() {
        val yandexSeed = sampleTrack(
            id = "yandex:1",
            title = "Комета",
            artist = "JONY",
            source = "yandex_music",
            artistBrowseIds = listOf("yandex:artist:6245811")
        )
        val youtubeOmv = sampleTrack(
            id = "dQw4w9WgXcQ",
            title = "Комета",
            artist = "JONY",
            source = "youtube",
            videoType = "MUSIC_VIDEO_TYPE_OMV",
            artistBrowseIds = listOf("UC1234567890abcdef")
        )
        assertTrue(isOfficialVideoSource(yandexSeed, youtubeOmv, upload = null))
    }

    @Test
    fun canShowVideoModeSwitch_enabledForYandexAndSoundCloudTracks() {
        val yandexTrack = sampleTrack(id = "yandex:42", source = "yandex_music")
        val scTrack = sampleTrack(id = "soundcloud:99", source = "soundcloud")
        assertTrue(canShowVideoModeSwitch(yandexTrack))
        assertTrue(canShowVideoModeSwitch(scTrack))
    }

    @Test
    fun resolvePlayerSourceBrand_mapsYandexAndSoundCloudToBrandTitlesAndColors() {
        val yandexTrack = sampleTrack(id = "yandex:42", source = "yandex_music")
        val yandexRu = resolvePlayerSourceBrand(yandexTrack, languageCode = "ru", isLightSurface = false)
        assertEquals(PlayerSourceBrandKind.YandexMusic, yandexRu.kind)
        assertTrue(yandexRu.isBranded)
        assertEquals("Яндекс Музыка", yandexRu.displayName)
        assertEquals(YandexMusicBrandYellow, yandexRu.primaryColor)
        assertEquals(YandexMusicBrandRed, yandexRu.secondaryColor)

        val yandexEnLight = resolvePlayerSourceBrand(yandexTrack, languageCode = "en", isLightSurface = true)
        assertEquals("Yandex Music", yandexEnLight.displayName)
        assertEquals(YandexMusicBrandLightText, yandexEnLight.primaryColor)

        val scTrack = sampleTrack(id = "soundcloud:99", source = "soundcloud")
        val scDark = resolvePlayerSourceBrand(scTrack, languageCode = "ru", isLightSurface = false)
        assertEquals(PlayerSourceBrandKind.SoundCloud, scDark.kind)
        assertTrue(scDark.isBranded)
        assertEquals("SoundCloud", scDark.displayName)
        assertEquals(SoundCloudBrandOrange, scDark.primaryColor)

        val scLight = resolvePlayerSourceBrand(scTrack, languageCode = "ru", isLightSurface = true)
        assertEquals(SoundCloudBrandLightText, scLight.primaryColor)

        val ytTrack = sampleTrack(id = "dQw4w9WgXcQ", source = "youtube")
        val ytBrand = resolvePlayerSourceBrand(ytTrack, languageCode = "ru", isLightSurface = false)
        assertEquals(PlayerSourceBrandKind.Other, ytBrand.kind)
        assertFalse(ytBrand.isBranded)
        assertEquals("YouTube Music", ytBrand.displayName)
    }
}
