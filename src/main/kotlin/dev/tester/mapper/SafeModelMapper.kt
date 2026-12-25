package dev.tester.mapper

import dev.tester.model.AnimeRelationSnapshotDto
import dev.tester.model.AnimeSnapshotDto
import dev.tester.model.EpisodeSnapshotDto
import dev.tester.model.EpisodeUpdateSnapshotDto
import dev.tester.model.HosterSnapshotDto
import dev.tester.model.RequestSnapshotDto
import dev.tester.model.ThumbnailInfoSnapshotDto
import dev.tester.model.TileSnapshotDto
import dev.tester.model.TrackDto
import dev.tester.model.VideoSnapshotDto
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.serialization.json.JsonObject
import okhttp3.Request

object SafeModelMapper {

    private inline fun <T> safeGet(block: () -> T): T? = try {
        block()
    } catch (_: LinkageError) {
        null
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: Exception) {
        null
    }

    private fun Any.getReflectiveProp(name: String): Any? = safeGet {
        val getterName = "get" + name.replaceFirstChar { it.uppercase() }
        this::class.java.methods.firstOrNull { it.name == getterName && it.parameterCount == 0 }?.invoke(this)
    }

    private fun Any.setReflectiveProp(name: String, value: Any?) {
        safeGet {
            val setterName = "set" + name.replaceFirstChar { it.uppercase() }
            val method = this::class.java.methods.firstOrNull { it.name == setterName && it.parameterCount == 1 }
            method?.invoke(this, value)
        }
    }

    /** Sets a field that has no setter (a `val` of the model), whatever the lib version. */
    private fun Any.setReflectiveField(name: String, value: Any?) {
        safeGet {
            val field = generateSequence<Class<*>>(this::class.java as Class<*>) { it.superclass }
                .mapNotNull { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
                .firstOrNull() ?: return@safeGet
            field.isAccessible = true
            field.set(this, value)
        }
    }

    /** Sets an enum-valued property (e.g. `fetch_type`) from its name, whatever the lib version. */
    private fun Any.setReflectiveEnumProp(name: String, constantName: String) {
        safeGet {
            val setterName = "set" + name.replaceFirstChar { it.uppercase() }
            val method = this::class.java.methods.firstOrNull { it.name == setterName && it.parameterCount == 1 } ?: return@safeGet
            val enumValue = method.parameterTypes[0].enumConstants?.firstOrNull { (it as? Enum<*>)?.name == constantName }
            method.invoke(this, enumValue)
        }
    }

    /** `internalData` of extensions-lib 16, read reflectively so a v17-only link never breaks. */
    private fun Any.legacyInternalData(): String? = (getReflectiveProp("internalData") as? String)?.takeIf { it.isNotEmpty() }

    private fun Any.memoObject(): JsonObject? = (getReflectiveProp("memo") as? JsonObject)?.takeIf { it.isNotEmpty() }

    fun toDto(anime: SAnime): AnimeSnapshotDto = AnimeSnapshotDto(
        url = anime.url,
        title = anime.title,
        artist = anime.artist,
        author = anime.author,
        description = anime.description,
        genre = anime.genre,
        status = anime.status,
        thumbnailUrl = anime.thumbnail_url,
        backgroundUrl = anime.getReflectiveProp("background_url") as? String,
        fetchType = (anime.getReflectiveProp("fetch_type") as? Enum<*>)?.name
            ?: anime.getReflectiveProp("fetch_type")?.toString(),
        seasonNumber = (anime.getReflectiveProp("season_number") as? Number)?.toDouble(),
        initialized = anime.getReflectiveProp("initialized") as? Boolean,
        memo = anime.memoObject(),
    )

    fun toDomain(dto: AnimeSnapshotDto): SAnime = SAnime.create().apply {
        url = dto.url
        title = dto.title
        artist = dto.artist
        author = dto.author
        description = dto.description
        genre = dto.genre
        status = dto.status
        thumbnail_url = dto.thumbnailUrl
        if (dto.backgroundUrl != null) setReflectiveProp("background_url", dto.backgroundUrl)
        if (dto.seasonNumber != null) setReflectiveProp("season_number", dto.seasonNumber)
        if (dto.initialized != null) setReflectiveProp("initialized", dto.initialized)
        if (dto.fetchType != null) setReflectiveEnumProp("fetch_type", dto.fetchType)
        if (dto.memo != null) setReflectiveProp("memo", dto.memo)
    }

    fun toDto(episode: SEpisode): EpisodeSnapshotDto = EpisodeSnapshotDto(
        url = episode.url,
        name = episode.name,
        dateUpload = episode.date_upload,
        episodeNumber = episode.episode_number,
        scanlator = episode.scanlator,
        thumbnailUrl = episode.getReflectiveProp("thumbnail_url") as? String
            ?: episode.getReflectiveProp("preview_url") as? String,
        summary = episode.getReflectiveProp("summary") as? String,
        introStart = (episode.getReflectiveProp("intro_start") as? Number)?.toLong(),
        introEnd = (episode.getReflectiveProp("intro_end") as? Number)?.toLong(),
        memo = episode.memoObject(),
    )

    fun toDomain(dto: EpisodeSnapshotDto): SEpisode = SEpisode.create().apply {
        url = dto.url
        name = dto.name
        date_upload = dto.dateUpload
        episode_number = dto.episodeNumber
        scanlator = dto.scanlator
        if (dto.thumbnailUrl != null) setReflectiveProp("thumbnail_url", dto.thumbnailUrl)
        if (dto.summary != null) setReflectiveProp("summary", dto.summary)
        if (dto.introStart != null) setReflectiveProp("intro_start", dto.introStart)
        if (dto.introEnd != null) setReflectiveProp("intro_end", dto.introEnd)
        if (dto.memo != null) setReflectiveProp("memo", dto.memo)
    }

    fun toDto(hoster: Hoster): HosterSnapshotDto = HosterSnapshotDto(
        hosterName = hoster.hosterName,
        internalData = hoster.legacyInternalData(),
        hosterUrl = safeGet { hoster.hosterUrl },
        memo = hoster.memoObject(),
    )

    fun toDomain(dto: HosterSnapshotDto): Hoster {
        val hoster = Hoster(
            hosterUrl = dto.hosterUrl.orEmpty(),
            hosterName = dto.hosterName,
            memo = dto.memo ?: JsonObject(emptyMap()),
        )
        // A source still built against extensions-lib 16 reads the legacy field: fill it too, so the
        // same suite can drive both generations (and the CI on `dev` keeps working).
        if (!dto.internalData.isNullOrEmpty()) hoster.setReflectiveField("internalData", dto.internalData)
        return hoster
    }

    fun toDto(video: Video): VideoSnapshotDto = VideoSnapshotDto(
        url = safeGet { video.videoUrl } ?: safeGet { video.getReflectiveProp("url") as? String }.orEmpty(),
        quality = safeGet { video.videoTitle } ?: safeGet { video.getReflectiveProp("quality") as? String }.orEmpty(),
        videoUrl = safeGet { video.videoUrl },
        headers = safeGet { video.headers?.toMultimap()?.mapValues { it.value.joinToString(", ") } } ?: emptyMap(),
        subtitleTracks = safeGet {
            video.subtitleTracks.map { TrackDto(it.url, it.lang) }
        } ?: emptyList(),
        audioTracks = safeGet {
            video.audioTracks.map { TrackDto(it.url, it.lang) }
        } ?: emptyList(),
        internalData = video.legacyInternalData(),
        memo = video.memoObject(),
    )

    fun toDomain(dto: VideoSnapshotDto): Video = Video(
        videoUrl = dto.videoUrl ?: dto.url,
        videoTitle = dto.quality,
        memo = dto.memo ?: JsonObject(emptyMap()),
    )

    fun toDto(request: Request): RequestSnapshotDto = RequestSnapshotDto(
        url = request.url.toString(),
        method = request.method,
        headers = request.headers.toMultimap().mapValues { it.value.joinToString(", ") },
    )

    fun toDto(relation: AnimeRelation): AnimeRelationSnapshotDto = AnimeRelationSnapshotDto(
        name = relation.name,
        animes = relation.animes.map { toDto(it) },
    )

    fun toDto(update: SAnimeEpisodeUpdate, fetchDetails: Boolean, fetchEpisodes: Boolean): EpisodeUpdateSnapshotDto = EpisodeUpdateSnapshotDto(
        fetchDetails = fetchDetails,
        fetchEpisodes = fetchEpisodes,
        anime = toDto(update.anime),
        episodes = update.episodes.map { toDto(it) },
    )

    fun toDto(thumbnails: ThumbnailInfo): ThumbnailInfoSnapshotDto = ThumbnailInfoSnapshotDto(
        imageTileUrls = thumbnails.imageTileUrls,
        tileInfo = thumbnails.tileInfo.map {
            TileSnapshotDto(
                imageIndex = it.imageIndex,
                timeMs = it.timeMs,
                x = it.x,
                y = it.y,
                width = it.width,
                height = it.height,
            )
        },
    )
}
