package dev.tester.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class AnimeSnapshotDto(
    val url: String,
    val title: String,
    val artist: String? = null,
    val author: String? = null,
    val description: String? = null,
    val genre: String? = null,
    val status: Int = 0,
    val thumbnailUrl: String? = null,
    // Fields specific to AniZen v16 / v17 (null for v14)
    val backgroundUrl: String? = null,
    val fetchType: String? = null,
    val seasonNumber: Double? = null,
    val initialized: Boolean? = null,
    // extensions-lib 17: free-form metadata, persisted by the app
    val memo: JsonObject? = null,
)

@Serializable
data class EpisodeSnapshotDto(
    val url: String,
    val name: String,
    val dateUpload: Long = 0L,
    val episodeNumber: Float = -1f,
    val scanlator: String? = null,
    // Fields specific to AniZen v16 / v17
    val thumbnailUrl: String? = null,
    val summary: String? = null,
    val introStart: Long? = null,
    val introEnd: Long? = null,
    val memo: JsonObject? = null,
)

@Serializable
data class HosterSnapshotDto(
    val hosterName: String,
    /**
     * Legacy extensions-lib 16 payload. Kept in the snapshot only so the strict
     * `memoOnly` contract can prove that a source stopped using it.
     */
    val internalData: String? = null,
    val hosterUrl: String? = null,
    /** extensions-lib 17 replacement for [internalData]. */
    val memo: JsonObject? = null,
    val videoList: List<VideoSnapshotDto>? = null,
)

@Serializable
data class VideoSnapshotDto(
    val url: String,
    val quality: String,
    val videoUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val subtitleTracks: List<TrackDto> = emptyList(),
    val audioTracks: List<TrackDto> = emptyList(),
    /** Legacy extensions-lib 16 payload, see [HosterSnapshotDto.internalData]. */
    val internalData: String? = null,
    /** extensions-lib 17 replacement for [internalData]. */
    val memo: JsonObject? = null,
)

@Serializable
data class TrackDto(
    val url: String,
    val lang: String,
)

@Serializable
data class RequestSnapshotDto(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
)

/** extensions-lib 17: one relation group (`AnimeRelation`). */
@Serializable
data class AnimeRelationSnapshotDto(
    val name: String,
    val animes: List<AnimeSnapshotDto> = emptyList(),
)

/** extensions-lib 17: seek preview tiles, mirrors `ThumbnailInfo`. */
@Serializable
data class ThumbnailInfoSnapshotDto(
    val imageTileUrls: List<String> = emptyList(),
    val tileInfo: List<TileSnapshotDto> = emptyList(),
)

/** extensions-lib 17: one sprite crop, mirrors `TileInfo`. */
@Serializable
data class TileSnapshotDto(
    val imageIndex: Int,
    val timeMs: Long,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/** extensions-lib 17: result of `getAnimeEpisodeUpdate` for one flag combination. */
@Serializable
data class EpisodeUpdateSnapshotDto(
    val fetchDetails: Boolean,
    val fetchEpisodes: Boolean,
    val anime: AnimeSnapshotDto,
    val episodes: List<EpisodeSnapshotDto> = emptyList(),
)
