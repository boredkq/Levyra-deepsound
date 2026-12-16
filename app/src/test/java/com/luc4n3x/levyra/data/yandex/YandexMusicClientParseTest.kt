package com.luc4n3x.levyra.data.yandex

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing of the Yandex library JSON shapes confirmed by the device-code recon (M3). These cover
 * the pure parse helpers so the network methods that call them stay trivial and untested-by-network.
 */
class YandexMusicClientParseTest {

    @Test
    fun likedTrackIds_readsLibraryTrackIds_inOrder() {
        val body = """
            {"result":{"library":{"uid":1,"revision":7,"tracks":[
              {"id":"111","albumId":"a1"},
              {"id":"222","albumId":"a2"},
              {"albumId":"a3"}
            ]}}}
        """.trimIndent()
        assertEquals(listOf("111", "222"), parseLikedTrackIds(body))
    }

    @Test
    fun likedTrackIds_missingLibrary_isEmpty() {
        assertTrue(parseLikedTrackIds("""{"result":{}}""").isEmpty())
    }

    @Test
    fun trackArray_mapsFullTrackObjects() {
        val body = """
            {"result":[
              {"id":"42","title":"Song","durationMs":180000,
               "artists":[{"name":"A"},{"name":"B"}],
               "albums":[{"title":"Alb","coverUri":"ya.net/%%"}]}
            ]}
        """.trimIndent()
        val tracks = parseTrackArray(body)
        assertEquals(1, tracks.size)
        val t = tracks.single()
        assertEquals("42", t.id)
        assertEquals("Song", t.title)
        assertEquals("A, B", t.artist)
        assertEquals("Alb", t.album)
        assertEquals(180000L, t.durationMs)
        assertEquals("https://ya.net/400x400", t.coverUrl)
    }

    @Test
    fun trackItem_withoutId_isSkipped() {
        val arr = parseTrackArray("""{"result":[{"title":"No id"}]}""")
        assertTrue(arr.isEmpty())
    }

    @Test
    fun trackItem_fallsBackForMissingFields() {
        val t = parseTrackItem(JSONObject("""{"id":"1","title":"X"}"""))!!
        assertEquals("Неизвестный исполнитель", t.artist)
        assertEquals("Без альбома", t.album)
        assertEquals("", t.coverUrl)
    }

    @Test
    fun playlists_readKindAsString_andCover() {
        val body = """
            {"result":[
              {"kind":1003,"title":"Мои","trackCount":12,"cover":{"uri":"c.net/%%"}},
              {"kind":5,"title":"","trackCount":0}
            ]}
        """.trimIndent()
        val pls = parsePlaylists(body)
        assertEquals(2, pls.size)
        assertEquals("1003", pls[0].kind)
        assertEquals("Мои", pls[0].title)
        assertEquals(12, pls[0].trackCount)
        assertEquals("https://c.net/400x400", pls[0].coverUrl)
        assertEquals("Плейлист", pls[1].title)
        assertEquals("", pls[1].coverUrl)
    }

    @Test
    fun playlistTracks_embeddedTracks_needNoHydration() {
        val body = """
            {"result":{"tracks":[
              {"id":"9","track":{"id":"9","title":"Emb","artists":[{"name":"A"}],"albums":[{"title":"Al"}]}}
            ]}}
        """.trimIndent()
        val parsed = parsePlaylistTracks(body)
        assertEquals(listOf("Emb"), parsed.tracks.map { it.title })
        assertTrue(parsed.missingIds.isEmpty())
    }

    @Test
    fun playlistTracks_idOnlyEntries_reportedAsMissing_inOrder() {
        val body = """
            {"result":{"tracks":[
              {"id":"9","track":{"id":"9","title":"Emb"}},
              {"id":"10"},
              {"trackId":"11"}
            ]}}
        """.trimIndent()
        val parsed = parsePlaylistTracks(body)
        assertEquals(listOf("Emb"), parsed.tracks.map { it.title })
        assertEquals(listOf("10", "11"), parsed.missingIds)
        assertEquals(3, parsed.ordered.size)
    }

    @Test
    fun landing_parsesChartTracks_andPlaylistRefs_ignoringAlbumReleases() {
        val body = """
            {"result":{"blocks":[
              {"type":"personal-playlists","entities":[
                {"data":{"data":{"uid":692529388,"kind":119108029,"title":"Дежавю"}}}
              ]},
              {"type":"new-releases","entities":[
                {"data":{"id":123,"title":"Album","type":"album"}}
              ]},
              {"type":"new-playlists","entities":[
                {"data":{"uid":103372440,"kind":2616,"title":"Новинки"}}
              ]},
              {"type":"chart","entities":[
                {"data":{"track":{"id":"153919218","title":"Песня","artists":[{"name":"A"}],"albums":[{"title":"Al"}]},"chart":{"position":1}}}
              ]}
            ]}}
        """.trimIndent()
        val landing = parseLanding(body)
        assertEquals(listOf("153919218"), landing.chart.map { it.id })
        assertEquals("Песня", landing.chart.single().title)
        assertEquals(listOf("692529388"), landing.personalPlaylists.map { it.uid })
        assertEquals(listOf("119108029"), landing.personalPlaylists.map { it.kind })
        assertEquals("Дежавю", landing.personalPlaylists.single().title)
        assertEquals(listOf("2616"), landing.newPlaylists.map { it.kind })
        assertEquals("Новинки", landing.newPlaylists.single().title)
    }

    @Test
    fun landing_missingBlocks_isEmpty() {
        val landing = parseLanding("""{"result":{}}""")
        assertTrue(landing.chart.isEmpty())
        assertTrue(landing.personalPlaylists.isEmpty())
        assertTrue(landing.newPlaylists.isEmpty())
    }

    @Test
    fun rotorSequence_mapsTracks_inOrder() {
        val body = """
            {"result":{"id":"user:onyourwave","radioSessionId":"s1","batchId":"b1","sequence":[
              {"type":"track","track":{"id":"110550760","title":"Memory Reboot","artists":[{"name":"VOj"}],"albums":[{"title":"Memory Reboot"}],"durationMs":209410}},
              {"type":"track","track":{"id":"222","title":"Second","artists":[{"name":"X"}]}}
            ]}}
        """.trimIndent()
        val tracks = parseRotorSequence(body)
        assertEquals(listOf("110550760", "222"), tracks.map { it.id })
        assertEquals("Memory Reboot", tracks.first().title)
        assertEquals("VOj", tracks.first().artist)
    }

    @Test
    fun rotorSequence_missingSequence_isEmpty() {
        assertTrue(parseRotorSequence("""{"result":{}}""").isEmpty())
    }

    @Test
    fun trackItem_parsesArtistIdsAlbumIdGenreYearAndContentWarningExplicit() {
        val json = JSONObject(
            """
            {
              "id": "100",
              "title": "Midnight Signal",
              "durationMs": 215000,
              "contentWarning": "explicit",
              "artists": [
                {"id": 11, "name": "Alpha"},
                {"id": "22", "name": "Beta"}
              ],
              "albums": [
                {
                  "id": 333,
                  "title": "Night Drive",
                  "genre": "electronics",
                  "year": 2024,
                  "coverUri": "avatars.yandex.net/get-music-content/1/2/%%"
                }
              ]
            }
            """.trimIndent()
        )

        val track = parseTrackItem(json)

        assertNotNull(track)
        track!!
        assertEquals("100", track.id)
        assertEquals("Alpha, Beta", track.artist)
        assertEquals(listOf("11", "22"), track.artistIds)
        assertEquals("Night Drive", track.album)
        assertEquals("333", track.albumId)
        assertEquals("electronics", track.genre)
        assertEquals(2024, track.year)
        assertTrue(track.explicit)
        assertEquals("https://avatars.yandex.net/get-music-content/1/2/400x400", track.coverUrl)
    }

    @Test
    fun trackItem_parsesBooleanExplicitFlagAndTrackLevelMetadata() {
        val explicitTrack = parseTrackItem(
            JSONObject("""{"id":"101","title":"Raw Cut","genre":"rusrap","year":2023,"explicit":true}""")
        )
        val cleanTrack = parseTrackItem(
            JSONObject("""{"id":"102","title":"Clean Cut","explicit":false}""")
        )

        assertNotNull(explicitTrack)
        assertEquals("rusrap", explicitTrack!!.genre)
        assertEquals(2023, explicitTrack.year)
        assertTrue(explicitTrack.explicit)

        assertNotNull(cleanTrack)
        assertFalse(cleanTrack!!.explicit)
        assertNull(cleanTrack.year)
        assertTrue(cleanTrack.artistIds.isEmpty())
        assertEquals("", cleanTrack.albumId)
    }

    @Test
    fun landing_parsesNewReleasesAndPersonalPlaylistMetadata() {
        val body = """
            {"result":{"blocks":[
              {"type":"personal-playlists","entities":[
                {"data":{
                  "type":"playlistOfTheDay",
                  "description":"Outer fallback",
                  "data":{
                    "uid":500,
                    "kind":1001,
                    "title":"Плейлист дня",
                    "generatedPlaylistType":"playlistOfTheDay",
                    "description":"Обновляется каждый день",
                    "cover":{"uri":"avatars.yandex.net/get-music-user-playlist/1/2/%%"}
                  }
                }},
                {"data":{
                  "type":"dejavu",
                  "description":"Новые открытия",
                  "data":{
                    "uid":500,
                    "kind":1002,
                    "title":"Дежавю",
                    "cover":{"itemsUri":["avatars.yandex.net/get-music-content/3/4/%%"]}
                  }
                }}
              ]},
              {"type":"new-releases","entities":[
                {"data":{
                  "id":7001,
                  "title":"Solaris",
                  "type":"album",
                  "year":2025,
                  "genre":"indie",
                  "trackCount":10,
                  "releaseDate":"2025-10-12T00:00:00+03:00",
                  "coverUri":"avatars.yandex.net/get-music-content/5/6/%%",
                  "artists":[{"id":88,"name":"Sirotkin"}]
                }},
                {"data":{
                  "id":7002,
                  "title":"Pulse",
                  "metaType":"single",
                  "year":2026,
                  "artists":[{"id":99,"name":"Saluki"}]
                }}
              ]}
            ]}}
        """.trimIndent()

        val landing = parseLanding(body)

        assertEquals(2, landing.personalPlaylists.size)
        val daily = landing.personalPlaylists[0]
        assertEquals("500", daily.uid)
        assertEquals("1001", daily.kind)
        assertEquals("Плейлист дня", daily.title)
        assertEquals("playlistOfTheDay", daily.generatedType)
        assertEquals("Обновляется каждый день", daily.description)
        assertEquals("https://avatars.yandex.net/get-music-user-playlist/1/2/400x400", daily.coverUrl)

        val dejavu = landing.personalPlaylists[1]
        assertEquals("dejavu", dejavu.generatedType)
        assertEquals("Новые открытия", dejavu.description)
        assertEquals("https://avatars.yandex.net/get-music-content/3/4/400x400", dejavu.coverUrl)

        assertEquals(2, landing.newReleases.size)
        val firstRelease = landing.newReleases[0]
        assertEquals("7001", firstRelease.id)
        assertEquals("Solaris", firstRelease.title)
        assertEquals("Sirotkin", firstRelease.artist)
        assertEquals("88", firstRelease.artistId)
        assertEquals(2025, firstRelease.year)
        assertEquals("indie", firstRelease.genre)
        assertEquals(10, firstRelease.trackCount)
        assertEquals("2025-10-12T00:00:00+03:00", firstRelease.releaseDate)
        assertEquals("album", firstRelease.type)
        assertEquals("https://avatars.yandex.net/get-music-content/5/6/400x400", firstRelease.coverUrl)

        val secondRelease = landing.newReleases[1]
        assertEquals("7002", secondRelease.id)
        assertEquals("single", secondRelease.type)
        assertEquals("Saluki", secondRelease.artist)
    }

    @Test
    fun similarTracks_parsesTracksInOrder_andHandlesEmptyOrMalformed() {
        val body = """
            {"result":{
              "track":{"id":"1"},
              "similarTracks":[
                {
                  "id":"10",
                  "title":"Similar One",
                  "durationMs":195000,
                  "artists":[{"id":5,"name":"Artist One"}],
                  "albums":[{"id":50,"title":"Album One","genre":"indie","year":2023}]
                },
                {"title":"Missing Id"},
                {
                  "id":"20",
                  "title":"Similar Two",
                  "durationMs":210000,
                  "explicit":true,
                  "artists":[{"id":6,"name":"Artist Two"}]
                }
              ]
            }}
        """.trimIndent()

        val similar = parseSimilarTracks(body)

        assertEquals(listOf("10", "20"), similar.map { it.id })
        assertEquals("Similar One", similar[0].title)
        assertEquals(listOf("5"), similar[0].artistIds)
        assertEquals("50", similar[0].albumId)
        assertEquals("indie", similar[0].genre)
        assertEquals(2023, similar[0].year)
        assertTrue(similar[1].explicit)

        assertTrue(parseSimilarTracks("""{"result":{}}""").isEmpty())
        assertTrue(parseSimilarTracks("not-json").isEmpty())
    }

    @Test
    fun albumWithTracks_flattensMultiDiscVolumesAndInheritsAlbumMetadata() {
        val body = """
            {"result":{
              "id":900,
              "title":"Double Horizon",
              "year":2022,
              "genre":"rock",
              "trackCount":3,
              "type":"album",
              "coverUri":"avatars.yandex.net/get-music-content/a/b/%%",
              "artists":[{"id":12,"name":"Kino"}],
              "volumes":[
                [
                  {
                    "id":"t1",
                    "title":"Disc One Opening",
                    "durationMs":200000,
                    "artists":[{"id":12,"name":"Kino"}],
                    "albums":[{"id":900,"title":"Double Horizon","coverUri":"avatars.yandex.net/get-music-content/t/1/%%"}]
                  },
                  {
                    "id":"t2",
                    "title":"Disc One Second",
                    "durationMs":185000,
                    "artists":[{"id":12,"name":"Kino"}]
                  }
                ],
                [
                  {
                    "id":"t3",
                    "title":"Disc Two Finale",
                    "durationMs":240000,
                    "artists":[{"id":12,"name":"Kino"}]
                  }
                ]
              ]
            }}
        """.trimIndent()

        val detail = parseAlbumWithTracks(body)

        assertNotNull(detail)
        detail!!
        assertEquals("900", detail.album.id)
        assertEquals("Double Horizon", detail.album.title)
        assertEquals("Kino", detail.album.artist)
        assertEquals("12", detail.album.artistId)
        assertEquals(2022, detail.album.year)
        assertEquals("rock", detail.album.genre)
        assertEquals("https://avatars.yandex.net/get-music-content/a/b/400x400", detail.album.coverUrl)

        assertEquals(listOf("t1", "t2", "t3"), detail.tracks.map { it.id })
        assertEquals("https://avatars.yandex.net/get-music-content/t/1/400x400", detail.tracks[0].coverUrl)
        // Tracks omitting embedded album metadata inherit the parent album's fields.
        assertEquals("Double Horizon", detail.tracks[1].album)
        assertEquals("900", detail.tracks[1].albumId)
        assertEquals("https://avatars.yandex.net/get-music-content/a/b/400x400", detail.tracks[1].coverUrl)
        assertEquals("rock", detail.tracks[1].genre)
        assertEquals(2022, detail.tracks[1].year)
        assertEquals("Double Horizon", detail.tracks[2].album)
        assertEquals("900", detail.tracks[2].albumId)

        assertNull(parseAlbumWithTracks("""{"result":{}}"""))
        assertNull(parseAlbumWithTracks("invalid"))
    }

    @Test
    fun artistBriefInfo_parsesArtistPopularTracksAlbumsAndSimilarArtists() {
        val body = """
            {"result":{
              "artist":{
                "id":45,
                "name":"Miyagi",
                "cover":{"uri":"avatars.yandex.net/get-music-content/art/45/%%"},
                "genres":["rusrap","hiphop"]
              },
              "popularTracks":[
                {"id":"p1","title":"Minor","durationMs":175000,"artists":[{"id":45,"name":"Miyagi"}]},
                {"id":"p2","title":"Kosandra","durationMs":221000,"artists":[{"id":45,"name":"Miyagi"}]}
              ],
              "albums":[
                {"id":301,"title":"YAMAKASI","year":2020,"artists":[{"id":45,"name":"Miyagi"}]},
                {"id":302,"title":"Buster Keaton","year":2019}
              ],
              "similarArtists":[
                {"id":46,"name":"Andy Panda","cover":{"uri":"avatars.yandex.net/get-music-content/art/46/%%"},"genres":["rusrap"]},
                {"id":47,"name":"TumaniYO"}
              ]
            }}
        """.trimIndent()

        val brief = parseArtistBriefInfo(body)

        assertNotNull(brief)
        brief!!
        assertEquals("45", brief.artist.id)
        assertEquals("Miyagi", brief.artist.name)
        assertEquals("https://avatars.yandex.net/get-music-content/art/45/400x400", brief.artist.coverUrl)
        assertEquals(listOf("rusrap", "hiphop"), brief.artist.genres)

        assertEquals(listOf("p1", "p2"), brief.popularTracks.map { it.id })
        assertEquals(listOf("301", "302"), brief.albums.map { it.id })
        // Album omitting its artists array backfills the brief artist's name and id.
        assertEquals("Miyagi", brief.albums[1].artist)
        assertEquals("45", brief.albums[1].artistId)

        assertEquals(listOf("46", "47"), brief.similarArtists.map { it.id })
        assertEquals("Andy Panda", brief.similarArtists[0].name)
        assertEquals("https://avatars.yandex.net/get-music-content/art/46/400x400", brief.similarArtists[0].coverUrl)

        assertNull(parseArtistBriefInfo("""{"result":{}}"""))
    }

    @Test
    fun likedArtistsAndLikedAlbums_parseWrappedAndDirectEntries() {
        val artistsBody = """
            {"result":[
              {"artist":{"id":10,"name":"Sirotkin","cover":{"uri":"avatars.yandex.net/a/10/%%"},"genres":["indie"]}},
              {"id":11,"name":"Zemfira","coverUri":"avatars.yandex.net/a/11/%%","genres":["rusrock"]}
            ]}
        """.trimIndent()
        val artists = parseLikedArtists(artistsBody)
        assertEquals(listOf("10", "11"), artists.map { it.id })
        assertEquals("Sirotkin", artists[0].name)
        assertEquals("https://avatars.yandex.net/a/10/400x400", artists[0].coverUrl)
        assertEquals(listOf("indie"), artists[0].genres)
        assertEquals("Zemfira", artists[1].name)
        assertEquals("https://avatars.yandex.net/a/11/400x400", artists[1].coverUrl)
        assertTrue(parseLikedArtists("""{"result":null}""").isEmpty())

        val albumsBody = """
            {"result":[
              {"album":{"id":201,"title":"YAMAKASI","year":2020,"coverUri":"avatars.yandex.net/al/201/%%","artists":[{"id":45,"name":"Miyagi"}]}},
              {"id":202,"title":"Hattori","year":2022,"artists":[{"id":45,"name":"Miyagi"}]}
            ]}
        """.trimIndent()
        val albums = parseLikedAlbums(albumsBody)
        assertEquals(listOf("201", "202"), albums.map { it.id })
        assertEquals("YAMAKASI", albums[0].title)
        assertEquals("Miyagi", albums[0].artist)
        assertEquals("45", albums[0].artistId)
        assertEquals(2020, albums[0].year)
        assertEquals("https://avatars.yandex.net/al/201/400x400", albums[0].coverUrl)
        assertEquals("Hattori", albums[1].title)
        assertTrue(parseLikedAlbums("""{"result":null}""").isEmpty())
    }

    @Test
    fun searchAll_parsesTracksAlbumsArtistsAndPlaylists() {
        val body = """
            {"result":{
              "tracks":{"results":[
                {"id":"t1","title":"Minor","durationMs":175000,"artists":[{"id":45,"name":"Miyagi"}],"albums":[{"id":301,"title":"YAMAKASI","genre":"rusrap","year":2020}]}
              ]},
              "albums":{"results":[
                {"id":301,"title":"YAMAKASI","year":2020,"genre":"rusrap","trackCount":9,"coverUri":"avatars.yandex.net/al/301/%%","artists":[{"id":45,"name":"Miyagi"}]}
              ]},
              "artists":{"results":[
                {"id":45,"name":"Miyagi","cover":{"uri":"avatars.yandex.net/art/45/%%"},"genres":["rusrap"]}
              ]},
              "playlists":{"results":[
                {
                  "kind":1005,
                  "title":"Русский хип-хоп",
                  "trackCount":42,
                  "description":"Главные треки",
                  "generatedPlaylistType":"editorial",
                  "owner":{"uid":103372440,"name":"Яндекс Музыка"},
                  "cover":{"uri":"avatars.yandex.net/pl/1005/%%"}
                }
              ]}
            }}
        """.trimIndent()

        val result = parseSearchAll(body)

        assertEquals(listOf("t1"), result.tracks.map { it.id })
        assertEquals("rusrap", result.tracks.single().genre)

        assertEquals(listOf("301"), result.albums.map { it.id })
        assertEquals("YAMAKASI", result.albums.single().title)
        assertEquals("45", result.albums.single().artistId)

        assertEquals(listOf("45"), result.artists.map { it.id })
        assertEquals("Miyagi", result.artists.single().name)

        assertEquals(1, result.playlists.size)
        val pl = result.playlists.single()
        assertEquals("1005", pl.kind)
        assertEquals("Русский хип-хоп", pl.title)
        assertEquals(42, pl.trackCount)
        assertEquals("Главные треки", pl.description)
        assertEquals("editorial", pl.generatedType)
        assertEquals("103372440", pl.ownerUid)
        assertEquals("Яндекс Музыка", pl.ownerName)
        assertEquals("https://avatars.yandex.net/pl/1005/400x400", pl.coverUrl)

        val empty = parseSearchAll("invalid")
        assertTrue(empty.tracks.isEmpty())
        assertTrue(empty.albums.isEmpty())
        assertTrue(empty.artists.isEmpty())
        assertTrue(empty.playlists.isEmpty())
    }
}
