package com.luc4n3x.levyra.data.yandex

data class YandexAccount(
    val uid: String = "",
    val login: String = "",
    val displayName: String = "",
    val avatarUrl: String = "",
    val hasPlus: Boolean = false
) {
    val isConnected: Boolean
        get() = uid.isNotBlank() || login.isNotBlank() || displayName.isNotBlank()
}

data class YandexTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val coverUrl: String,
    val available: Boolean = true,
    val artistIds: List<String> = emptyList(),
    val albumId: String = "",
    val genre: String = "",
    val year: Int? = null,
    val explicit: Boolean = false
)

data class YandexAlbum(
    val id: String,
    val title: String,
    val artist: String,
    val artistId: String = "",
    val coverUrl: String? = null,
    val year: Int? = null,
    val genre: String = "",
    val trackCount: Int = 0,
    val releaseDate: String = "",
    val type: String = ""
)

data class YandexAlbumDetail(
    val album: YandexAlbum,
    val tracks: List<YandexTrack>
)

data class YandexArtist(
    val id: String,
    val name: String,
    val coverUrl: String? = null,
    val genres: List<String> = emptyList()
)

data class YandexArtistBrief(
    val artist: YandexArtist,
    val popularTracks: List<YandexTrack>,
    val albums: List<YandexAlbum>,
    val similarArtists: List<YandexArtist>
)

data class YandexDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val expiresIn: Int = 300,
    val interval: Int = 5
)

/**
 * A user or search playlist. [kind] is Yandex's per-user playlist id (a number, kept as a string
 * to match the rest of our id handling); it is combined with the owner uid to fetch tracks on demand.
 */
data class YandexPlaylist(
    val kind: String,
    val title: String,
    val trackCount: Int,
    val coverUrl: String,
    val generatedType: String = "",
    val description: String = "",
    val ownerUid: String = "",
    val ownerName: String = ""
)

data class YandexSearchAll(
    val tracks: List<YandexTrack>,
    val albums: List<YandexAlbum>,
    val artists: List<YandexArtist>,
    val playlists: List<YandexPlaylist>
)

/**
 * A reference to a playlist on the Yandex landing feed. [uid] is the owner id (the signed-in user
 * for personal playlists, an editor for public ones) and is combined with [kind] to fetch tracks.
 */
data class YandexPlaylistRef(
    val uid: String,
    val kind: String,
    val title: String,
    val generatedType: String = "",
    val description: String = "",
    val coverUrl: String = ""
)

/**
 * The parsed Yandex home feed (`/landing3`). [chart] holds ready tracks; [personalPlaylists] and
 * [newPlaylists] are references whose tracks are fetched on demand; [newReleases] holds featured
 * album releases.
 */
data class YandexLanding(
    val chart: List<YandexTrack> = emptyList(),
    val personalPlaylists: List<YandexPlaylistRef> = emptyList(),
    val newPlaylists: List<YandexPlaylistRef> = emptyList(),
    val newReleases: List<YandexAlbum> = emptyList()
)
