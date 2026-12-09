package dev.tester.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class TestSuiteSpec(
    val name: String,
    val extension: String = "", // FQN of AnimeHttpSource or AnimeSourceFactory, optional if auto-detected from build.gradle
    val lang: String? = "fr",
    val sourceId: Long? = null,
    val preferences: Map<String, JsonElement> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val cookies: Map<String, String> = emptyMap(),
    // "off" (défaut) | "half" (relais sur défi) | "full" (toutes les pages via FlareSolverr)
    val proxyMode: String? = null,
    val flaresolverrUrl: String? = null,
    val tests: List<TestCaseSpec> = emptyList(),
)

@Serializable
data class TestCaseSpec(
    val name: String,
    val target: TargetMethod,
    val input: TestInput = TestInput(),
    val mockResponse: MockResponseSpec? = null,
    val headers: Map<String, String> = emptyMap(),
    val cookies: Map<String, String> = emptyMap(),
    val contract: ContractAssertion? = null,
    val expected: ExpectedSnapshot? = null,
)

@Serializable
data class TestInput(
    val page: Int = 1,
    val query: String = "",
    val filters: Map<String, JsonElement> = emptyMap(),
    val anime: AnimeSnapshotDto? = null,
    val episode: EpisodeSnapshotDto? = null,
    val hoster: HosterSnapshotDto? = null,
    val video: VideoSnapshotDto? = null,
    /** Existing episodes, required by `GET_ANIME_EPISODE_UPDATE`. */
    val episodes: List<EpisodeSnapshotDto>? = null,
    /** Existing seasons, required by `GET_ANIME_SEASON_UPDATE` when supported. */
    val seasons: List<AnimeSnapshotDto>? = null,
)

@Serializable
data class MockResponseSpec(
    val status: Int = 200,
    val bodyFile: String? = null,
    val bodyString: String? = null,
    val contentType: String = "text/html; charset=utf-8",
)

@Serializable
data class ContractAssertion(
    val minCount: Int? = null,
    val maxCount: Int? = null,
    val allThumbnailsNonNull: Boolean? = null,
    val disallowedThumbnails: List<String> = emptyList(),
    val requireNonBlankFields: List<String> = emptyList(),
    val containsTitles: List<String> = emptyList(),
    // Au moins un item doit avoir le champ donné contenant la sous-chaîne (ex: quality -> Filemoon)
    val fieldContains: Map<String, List<String>> = emptyMap(),
    // Aucun item ne doit avoir le champ donné contenant la sous-chaîne (ex: quality -> failed)
    val fieldNotContains: Map<String, List<String>> = emptyMap(),
    val urlPattern: String? = null,
    /**
     * extensions-lib 17: no hoster/video may still carry an `internalData` payload.
     * `memo` is the only accepted transport; a non-empty `internalData` fails the test.
     */
    val memoOnly: Boolean? = null,
    /**
     * extensions-lib 17: a `Stub!` / `UnsupportedOperationException` raised by a v17 method
     * fails the test instead of being tolerated as an empty result.
     */
    val noStub: Boolean? = null,
    /** extensions-lib 17: `supportsRelatedAnime == false` must yield no relation at all. */
    val relatedConsistency: Boolean? = null,
    /** extensions-lib 17: tiles must be inside their sprite, with sane timings and a reachable image. */
    val thumbnailsValid: Boolean? = null,
    /**
     * extensions-lib 17: the four `GET_ANIME_EPISODE_UPDATE` flag combinations must agree —
     * it is the details that decide whether episodes are returned, never the episode flag alone,
     * and a disabled flag must return its input untouched.
     */
    val episodeUpdateConsistency: Boolean? = null,
)

@Serializable
data class ExpectedSnapshot(
    val request: RequestSnapshotDto? = null,
    val animes: List<AnimeSnapshotDto>? = null,
    val hasNextPage: Boolean? = null,
    val anime: AnimeSnapshotDto? = null,
    val episodes: List<EpisodeSnapshotDto>? = null,
    val hosters: List<HosterSnapshotDto>? = null,
    val videos: List<VideoSnapshotDto>? = null,
    // extensions-lib 17
    val episodeUpdates: List<EpisodeUpdateSnapshotDto>? = null,
    val relations: List<AnimeRelationSnapshotDto>? = null,
    val supportsRelatedAnime: Boolean? = null,
    val thumbnails: ThumbnailInfoSnapshotDto? = null,
)
