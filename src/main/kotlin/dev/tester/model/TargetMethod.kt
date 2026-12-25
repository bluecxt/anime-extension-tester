package dev.tester.model

import kotlinx.serialization.Serializable

@Serializable
enum class TargetMethod {
    // High-level suspending methods (Network live or with replay interceptor)
    GET_POPULAR,
    GET_LATEST,
    GET_SEARCH,
    GET_DETAILS,
    GET_SEASON_LIST,
    GET_EPISODE_LIST,
    GET_HOSTER_LIST,
    GET_VIDEO_LIST,

    /**
     * Legacy (extensions-lib 16): `fetchRelatedAnimeList` by reflection.
     *
     * A source still on lib 16 only has that name, a source on lib 17 only has
     * `getRelatedAnimeList` (`GET_RELATED`). Keeping both lets one harness drive the `dev` branch
     * and the v17 branch.
     */
    FETCH_RELATED,

    // extensions-lib 17 high-level API
    /** `getAnimeEpisodeUpdate`, run for the four fetchDetails/fetchEpisodes flag combinations. */
    GET_ANIME_EPISODE_UPDATE,
    /** `getRelatedAnimeList`, returns `List<AnimeRelation>`. */
    GET_RELATED,
    /** `getVideoThumbnails`, returns `ThumbnailInfo`. */
    GET_VIDEO_THUMBNAILS,

    // Low-level Request builders
    POPULAR_REQUEST,
    LATEST_REQUEST,
    SEARCH_REQUEST,

    // Low-level Parse methods (Can run offline with mock_response file)
    POPULAR_PARSE,
    LATEST_PARSE,
    SEARCH_PARSE,
    DETAILS_PARSE,
    SEASON_LIST_PARSE,
    EPISODE_PARSE,
    HOSTER_PARSE,
    VIDEO_PARSE,
    ;

    /** Targets that only exist in extensions-lib 17. */
    val isV17: Boolean
        get() = this == GET_ANIME_EPISODE_UPDATE || this == GET_RELATED || this == GET_VIDEO_THUMBNAILS

    /** Targets that produce hosters or videos, i.e. where a `memo` payload can travel. */
    val producesHostersOrVideos: Boolean
        get() = this == GET_HOSTER_LIST || this == GET_VIDEO_LIST || this == HOSTER_PARSE || this == VIDEO_PARSE
}
