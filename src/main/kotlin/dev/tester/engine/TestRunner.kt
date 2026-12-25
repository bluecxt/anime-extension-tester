package dev.tester.engine

import dev.tester.mapper.SafeModelMapper
import dev.tester.mock.TachiyomiMock
import dev.tester.net.ProxyMode
import dev.tester.net.ProxySettings
import dev.tester.model.AnimeSnapshotDto
import dev.tester.model.ContractAssertion
import dev.tester.model.EpisodeSnapshotDto
import dev.tester.model.ExpectedSnapshot
import dev.tester.model.HosterSnapshotDto
import dev.tester.model.TargetMethod
import dev.tester.model.TestCaseSpec
import dev.tester.model.TestSuiteSpec
import dev.tester.model.VideoSnapshotDto
import dev.tester.net.TestNetworkHelper
import dev.tester.ui.ConsoleReporter
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class TestRunner(
    private val client: OkHttpClient,
    private val updateSnapshots: Boolean = false,
    private val filterPattern: Regex? = null,
    private val concurrency: Int = 4,
    private val verbose: Boolean = false,
    /**
     * extensions-lib 17 strict profile: `memoOnly`, `noStub`, `relatedConsistency` and
     * `thumbnailsValid` are enforced on every relevant test, and a `Stub!` raised by a v17
     * method is a failure instead of an empty result.
     */
    private val strict: Boolean = false,
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    suspend fun runSuiteFile(file: File): SuiteResult = withContext(Dispatchers.IO) {
        val content = file.readText()
        val suite = json.decodeFromString<TestSuiteSpec>(content)
        val suiteStartTime = System.currentTimeMillis()

        ConsoleReporter.printSuiteHeader(suite.name, suite.extension)

        val filteredTests = suite.tests.filter { test ->
            filterPattern == null || filterPattern.containsMatchIn("${suite.name} ${test.name}")
        }

        if (filteredTests.isEmpty()) {
            println("  (No tests matched filter)")
            return@withContext SuiteResult(0, 0, 0, 0, 0L)
        }

        ProxySettings.mode = ProxyMode.parse(suite.proxyMode)
        ProxySettings.endpoint = suite.flaresolverrUrl?.takeIf { it.isNotBlank() } ?: ProxySettings.DEFAULT_ENDPOINT
        if (ProxySettings.mode != ProxyMode.OFF) {
            println("  Relay: ${ProxySettings.mode.name.lowercase()} via ${ProxySettings.endpoint}")
        }
        TachiyomiMock.setSuiteContext(suite.headers, suite.cookies)
        try {
            val semaphore = Semaphore(concurrency)
            var passedCount = 0
            var failedCount = 0
            var updatedCount = 0

            val updatedTests = mutableListOf<TestCaseSpec>()

            coroutineScope {
                val deferreds = filteredTests.map { testCase ->
                    async {
                        semaphore.withPermit {
                            runSingleTest(suite, testCase, file.parentFile)
                        }
                    }
                }

                val results = deferreds.awaitAll()
                for ((index, result) in results.withIndex()) {
                    val originalTest = filteredTests[index]
                    if (result.isSuccess) {
                        if (result.wasUpdated) {
                            updatedCount++
                            updatedTests.add(originalTest.copy(expected = result.actualSnapshot))
                        } else {
                            passedCount++
                            updatedTests.add(originalTest)
                        }
                    } else {
                        failedCount++
                        updatedTests.add(originalTest)
                    }
                }
            }

            // If updateSnapshots is enabled and changes occurred, write back atomically
            if (updateSnapshots && updatedCount > 0) {
                val updatedSuite = suite.copy(tests = updatedTests)
                val updatedJson = json.encodeToString(updatedSuite)
                val tempFile = File.createTempFile("snapshot_", ".json", file.parentFile)
                tempFile.writeText(updatedJson)
                Files.move(tempFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }

            val duration = System.currentTimeMillis() - suiteStartTime
            SuiteResult(filteredTests.size, passedCount, failedCount, updatedCount, duration)
        } finally {
            TachiyomiMock.clearSuiteContext()
        }
    }

    private suspend fun runSingleTest(
        suite: TestSuiteSpec,
        testCase: TestCaseSpec,
        suiteDir: File,
    ): SingleTestResult {
        val start = System.currentTimeMillis()
        val source = ExtensionInstantiator.instantiate(suite, client)

        return try {
            // Preferences must stay bound for the whole test: a source reads them when it runs,
            // not only when it is instantiated (a `preferred_baseUrl` would be ignored otherwise).
            val actualSnapshot = TachiyomiMock.withPreferencesSuspend(suite.preferences) {
                executeTarget(source, testCase, suiteDir)
            }
            val duration = System.currentTimeMillis() - start

            // 1. Evaluate Contract Assertions if any
            val effectiveContract = resolveContract(testCase)
            if (effectiveContract != null) {
                validateContract(effectiveContract, actualSnapshot, source)
            }

            // 2. Evaluate Snapshot comparison
            if (updateSnapshots) {
                ConsoleReporter.printTestUpdated(testCase.name, duration)
                SingleTestResult(isSuccess = true, wasUpdated = true, actualSnapshot = actualSnapshot)
            } else if (testCase.expected != null) {
                val expectedNorm = json.encodeToString(testCase.expected)
                val actualNorm = json.encodeToString(actualSnapshot)
                if (expectedNorm != actualNorm) {
                    ConsoleReporter.printTestFailure(
                        testCase.name,
                        duration,
                        "Snapshot mismatch",
                        expectedJson = expectedNorm,
                        actualJson = actualNorm,
                    )
                    SingleTestResult(isSuccess = false, wasUpdated = false, actualSnapshot = actualSnapshot)
                } else {
                    ConsoleReporter.printTestSuccess(testCase.name, duration)
                    SingleTestResult(isSuccess = true, wasUpdated = false, actualSnapshot = actualSnapshot)
                }
            } else {
                // No expected snapshot, pure contract test
                ConsoleReporter.printTestSuccess(testCase.name, duration)
                SingleTestResult(isSuccess = true, wasUpdated = false, actualSnapshot = actualSnapshot)
            }
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            val realCause = if (e is java.lang.reflect.InvocationTargetException) e.targetException ?: e else e
            val message = "${realCause.javaClass.simpleName}: ${realCause.message ?: "No message"}"
            ConsoleReporter.printTestFailure(testCase.name, duration, message)
            if (verbose) {
                realCause.printStackTrace()
            }
            SingleTestResult(isSuccess = false, wasUpdated = false, actualSnapshot = null)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun executeTarget(
        source: AnimeHttpSource,
        testCase: TestCaseSpec,
        suiteDir: File,
    ): ExpectedSnapshot = withContext(Dispatchers.IO) {
        TachiyomiMock.withTestContext(testCase.headers, testCase.cookies) {
            val input = testCase.input

            when (testCase.target) {
            TargetMethod.GET_POPULAR -> {
                val page = source.getPopularAnime(input.page)
                ExpectedSnapshot(
                    animes = page.animes.map { SafeModelMapper.toDto(it) },
                    hasNextPage = page.hasNextPage,
                )
            }

            TargetMethod.GET_LATEST -> {
                val page = source.getLatestUpdates(input.page)
                ExpectedSnapshot(
                    animes = page.animes.map { SafeModelMapper.toDto(it) },
                    hasNextPage = page.hasNextPage,
                )
            }

            TargetMethod.GET_SEARCH -> {
                val filterList = buildFilterList(source, input.filters)
                val page = source.getSearchAnime(input.page, input.query, filterList)
                ExpectedSnapshot(
                    animes = page.animes.map { SafeModelMapper.toDto(it) },
                    hasNextPage = page.hasNextPage,
                )
            }

            TargetMethod.FETCH_RELATED -> {
                // extensions-lib 16 still exposes fetchRelatedAnimeList: called by reflection so a
                // v17-only classpath never resolves it at compile time.
                val domainAnime = SafeModelMapper.toDomain(input.anime ?: error("Target ${testCase.target} requires input.anime"))
                val related = invokeSuspendingMethod(source, "fetchRelatedAnimeList", domainAnime) as? List<SAnime> ?: emptyList()
                ExpectedSnapshot(animes = related.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.GET_RELATED -> {
                val domainAnime = SafeModelMapper.toDomain(input.anime ?: error("Target ${testCase.target} requires input.anime"))
                val relations = withV17Tolerance(testCase) { source.getRelatedAnimeList(domainAnime) }
                ExpectedSnapshot(
                    relations = relations?.map { SafeModelMapper.toDto(it) },
                    supportsRelatedAnime = source.supportsRelatedAnimeOrNull(),
                )
            }

            TargetMethod.GET_VIDEO_THUMBNAILS -> {
                val videoDto = input.video ?: error("Target ${testCase.target} requires input.video")
                val domainVideo = SafeModelMapper.toDomain(videoDto)
                val thumbnails = withV17Tolerance(testCase) { source.getVideoThumbnails(domainVideo) }
                ExpectedSnapshot(thumbnails = thumbnails?.let { SafeModelMapper.toDto(it) })
            }

            TargetMethod.GET_ANIME_EPISODE_UPDATE -> {
                val animeDto = input.anime ?: error("Target ${testCase.target} requires input.anime")
                val episodeDtos = input.episodes.orEmpty()
                val updates = EPISODE_UPDATE_FLAG_COMBINATIONS.mapNotNull { (fetchDetails, fetchEpisodes) ->
                    // Fresh domain objects per combination: sources mutate the SAnime they are given.
                    val domainAnime = SafeModelMapper.toDomain(animeDto)
                    val currentEpisodes = episodeDtos.map { SafeModelMapper.toDomain(it) }
                    withV17Tolerance(testCase) {
                        source.getAnimeEpisodeUpdate(domainAnime, currentEpisodes, fetchDetails, fetchEpisodes)
                    }?.let { SafeModelMapper.toDto(it, fetchDetails, fetchEpisodes) }
                }
                ExpectedSnapshot(episodeUpdates = updates)
            }

            TargetMethod.GET_DETAILS -> {
                val domainAnime = SafeModelMapper.toDomain(input.anime ?: error("Target ${testCase.target} requires input.anime"))
                val details = source.getAnimeDetails(domainAnime)
                ExpectedSnapshot(anime = SafeModelMapper.toDto(details))
            }

            TargetMethod.GET_SEASON_LIST -> {
                val domainAnime = SafeModelMapper.toDomain(input.anime ?: error("Target ${testCase.target} requires input.anime"))
                val seasons = source.getSeasonList(domainAnime)
                ExpectedSnapshot(animes = seasons.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.GET_EPISODE_LIST -> {
                val domainAnime = SafeModelMapper.toDomain(input.anime ?: error("Target ${testCase.target} requires input.anime"))
                val episodes = source.getEpisodeList(domainAnime)
                ExpectedSnapshot(episodes = episodes.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.GET_HOSTER_LIST -> {
                val domainEpisode = SafeModelMapper.toDomain(input.episode ?: error("Target ${testCase.target} requires input.episode"))
                val hosters = source.getHosterList(domainEpisode)
                ExpectedSnapshot(hosters = hosters.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.GET_VIDEO_LIST -> {
                val videos = if (input.hoster != null) {
                    val domainHoster = SafeModelMapper.toDomain(input.hoster)
                    source.getVideoList(domainHoster)
                } else {
                    val domainEpisode = SafeModelMapper.toDomain(input.episode ?: error("Target ${testCase.target} requires input.episode or input.hoster"))
                    source.getVideoList(domainEpisode)
                }
                ExpectedSnapshot(videos = videos.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.POPULAR_REQUEST -> {
                val request = invokeProtected(source, "popularAnimeRequest", input.page) as Request
                ExpectedSnapshot(request = SafeModelMapper.toDto(request))
            }

            TargetMethod.LATEST_REQUEST -> {
                val request = invokeProtected(source, "latestUpdatesRequest", input.page) as Request
                ExpectedSnapshot(request = SafeModelMapper.toDto(request))
            }

            TargetMethod.SEARCH_REQUEST -> {
                val request = invokeProtected(source, "searchAnimeRequest", input.page, input.query, AnimeFilterList()) as Request
                ExpectedSnapshot(request = SafeModelMapper.toDto(request))
            }

            TargetMethod.POPULAR_PARSE -> {
                val originRequest = runCatching { invokeProtected(source, "popularAnimeRequest", input.page) as Request }
                    .getOrElse { Request.Builder().url(source.baseUrl).build() }
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val page = invokeProtected(source, "popularAnimeParse", response) as AnimesPage
                ExpectedSnapshot(
                    animes = page.animes.map { SafeModelMapper.toDto(it) },
                    hasNextPage = page.hasNextPage,
                )
            }

            TargetMethod.LATEST_PARSE -> {
                val originRequest = runCatching { invokeProtected(source, "latestUpdatesRequest", input.page) as Request }
                    .getOrElse { Request.Builder().url(source.baseUrl).build() }
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val page = invokeProtected(source, "latestUpdatesParse", response) as AnimesPage
                ExpectedSnapshot(
                    animes = page.animes.map { SafeModelMapper.toDto(it) },
                    hasNextPage = page.hasNextPage,
                )
            }

            TargetMethod.SEARCH_PARSE -> {
                val originRequest = runCatching { invokeProtected(source, "searchAnimeRequest", input.page, input.query, AnimeFilterList()) as Request }
                    .getOrElse { Request.Builder().url(source.baseUrl).build() }
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val page = invokeProtected(source, "searchAnimeParse", response) as AnimesPage
                ExpectedSnapshot(
                    animes = page.animes.map { SafeModelMapper.toDto(it) },
                    hasNextPage = page.hasNextPage,
                )
            }

            TargetMethod.DETAILS_PARSE -> {
                val originRequest = Request.Builder().url(input.anime?.url?.takeIf { it.startsWith("http") } ?: source.baseUrl).build()
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val anime = invokeProtected(source, "animeDetailsParse", response) as SAnime
                ExpectedSnapshot(anime = SafeModelMapper.toDto(anime))
            }

            TargetMethod.SEASON_LIST_PARSE -> {
                val originRequest = Request.Builder().url(input.anime?.url?.takeIf { it.startsWith("http") } ?: source.baseUrl).build()
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val seasons = invokeProtected(source, "seasonListParse", response) as List<SAnime>
                ExpectedSnapshot(animes = seasons.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.EPISODE_PARSE -> {
                val originRequest = Request.Builder().url(input.anime?.url?.takeIf { it.startsWith("http") } ?: source.baseUrl).build()
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val episodes = invokeProtected(source, "episodeListParse", response) as List<SEpisode>
                ExpectedSnapshot(episodes = episodes.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.HOSTER_PARSE -> {
                val originRequest = Request.Builder().url(input.episode?.url?.takeIf { it.startsWith("http") } ?: source.baseUrl).build()
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val hosters = invokeProtected(source, "hosterListParse", response) as List<Hoster>
                ExpectedSnapshot(hosters = hosters.map { SafeModelMapper.toDto(it) })
            }

            TargetMethod.VIDEO_PARSE -> {
                val originRequest = Request.Builder().url(input.episode?.url?.takeIf { it.startsWith("http") } ?: source.baseUrl).build()
                val response = buildMockResponse(testCase, originRequest, suiteDir)
                val hoster = input.hoster?.let { SafeModelMapper.toDomain(it) }
                    ?: input.episode?.let { Hoster(hosterName = it.name, hosterUrl = it.url) }
                    ?: Hoster(hosterName = "Default")
                val videos = try {
                    invokeProtected(source, "videoListParse", response, hoster) as List<Video>
                } catch (_: Exception) {
                    invokeProtected(source, "videoListParse", response) as List<Video>
                }
                ExpectedSnapshot(videos = videos.map { SafeModelMapper.toDto(it) })
            }
        }
    }
    }

    /**
     * extensions-lib 17 methods raise `Exception("Stub!")` when a source does not implement them.
     * Without `--strict` (or without the `noStub` contract) that is tolerated as "no result";
     * with it, the failure surfaces.
     */
    private suspend inline fun <T> withV17Tolerance(testCase: TestCaseSpec, block: () -> T): T? {
        val rejectStub = strict || testCase.contract?.noStub == true
        return try {
            block()
        } catch (e: Exception) {
            if (!rejectStub && isStubLike(e)) {
                ConsoleReporter.printTestTolerated(testCase.name, "${e.javaClass.simpleName}: ${e.message}")
                null
            } else {
                throw e
            }
        }
    }

    private fun isStubLike(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            when (current) {
                is UnsupportedOperationException, is AbstractMethodError, is NoSuchMethodError -> return true
            }
            if (current.message.orEmpty().contains("Stub!", ignoreCase = true)) return true
            val cause = current.cause
            current = if (cause === current) null else cause
        }
        return false
    }

    /** Effective `supportsRelatedAnime` of the instantiated source, read without breaking on old libs. */
    private fun AnimeHttpSource.supportsRelatedAnimeOrNull(): Boolean? = try {
        var type: Class<*>? = this::class.java
        var getter: java.lang.reflect.Method? = null
        while (type != null && getter == null) {
            getter = type.declaredMethods.firstOrNull { it.name == "getSupportsRelatedAnime" && it.parameterCount == 0 }
            type = type.superclass
        }
        getter?.let {
            it.isAccessible = true
            it.invoke(this) as? Boolean
        }
    } catch (_: Throwable) {
        null
    }

    /** Applies the `--strict` defaults on top of the contract declared by the test. */
    private fun resolveContract(testCase: TestCaseSpec): ContractAssertion? {
        if (!strict) return testCase.contract
        val base = testCase.contract ?: ContractAssertion()
        return base.copy(
            memoOnly = base.memoOnly ?: if (testCase.target.producesHostersOrVideos) true else null,
            noStub = base.noStub ?: if (testCase.target.isV17) true else null,
            relatedConsistency = base.relatedConsistency ?: if (testCase.target == TargetMethod.GET_RELATED) true else null,
            thumbnailsValid = base.thumbnailsValid ?: if (testCase.target == TargetMethod.GET_VIDEO_THUMBNAILS) true else null,
            episodeUpdateConsistency = base.episodeUpdateConsistency ?: if (testCase.target == TargetMethod.GET_ANIME_EPISODE_UPDATE) true else null,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeProtected(target: Any, name: String, vararg args: Any?): Any? {
        val method = generateSequence(target::class.java) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name == name && it.parameterCount == args.size }
            ?: error("Method '$name' with ${args.size} parameter(s) not found on ${target::class.java.name}")
        method.isAccessible = true
        return try {
            method.invoke(target, *args)
        } catch (ite: java.lang.reflect.InvocationTargetException) {
            throw ite.targetException ?: ite
        }
    }

    private fun buildMockResponse(testCase: TestCaseSpec, originRequest: Request, suiteDir: File): Response {
        val mockSpec = testCase.mockResponse ?: error("Parse target ${testCase.target} requires mockResponse specification")
        val fixtureFile = mockSpec.bodyFile?.let { File(suiteDir, it) }
        return TestNetworkHelper.buildMockOkHttpResponse(
            originRequest = originRequest,
            fixtureFile = fixtureFile,
            bodyString = mockSpec.bodyString,
            statusCode = mockSpec.status,
            contentType = mockSpec.contentType,
        )
    }

    private fun validateContract(contract: ContractAssertion, snapshot: ExpectedSnapshot, source: AnimeHttpSource) {
        val itemsList: List<Any> = snapshot.anime?.let { listOf(it) }
            ?: snapshot.animes
            ?: snapshot.episodes
            ?: snapshot.hosters
            ?: snapshot.videos
            ?: snapshot.relations
            ?: snapshot.episodeUpdates
            ?: snapshot.thumbnails?.tileInfo
            ?: emptyList()

        contract.minCount?.let { min ->
            if (itemsList.size < min) {
                error("Contract violation: expected min $min items, got ${itemsList.size}")
            }
        }

        contract.maxCount?.let { max ->
            if (itemsList.size > max) {
                error("Contract violation: expected max $max items, got ${itemsList.size}")
            }
        }

        if (contract.allThumbnailsNonNull == true) {
            val nullThumbnails = (snapshot.anime?.let { listOf(it) } ?: snapshot.animes)?.filter { it.thumbnailUrl.isNullOrBlank() }
                ?: snapshot.episodes?.filter { it.thumbnailUrl.isNullOrBlank() }
                ?: emptyList()
            if (nullThumbnails.isNotEmpty()) {
                error("Contract violation: found ${nullThumbnails.size} items with null or blank thumbnails")
            }
        }

        if (contract.disallowedThumbnails.isNotEmpty()) {
            val disallowedSet = contract.disallowedThumbnails.toSet()
            val matches = (snapshot.anime?.let { listOf(it) } ?: snapshot.animes)?.filter { it.thumbnailUrl in disallowedSet }
                ?: snapshot.episodes?.filter { it.thumbnailUrl in disallowedSet }
                ?: emptyList()
            if (matches.isNotEmpty()) {
                error("Contract violation: found items matching disallowed thumbnails: ${contract.disallowedThumbnails}")
            }
        }

        if (contract.containsTitles.isNotEmpty()) {
            val titles = (snapshot.anime?.let { listOf(it.title) } ?: snapshot.animes?.map { it.title })
                ?: snapshot.episodes?.map { it.name }
                ?: emptyList()
            for (expectedTitle in contract.containsTitles) {
                if (titles.none { it.contains(expectedTitle, ignoreCase = true) }) {
                    error("Contract violation: expected title '$expectedTitle' not found in $titles")
                }
            }
        }

        contract.urlPattern?.let { pattern ->
            val regex = Regex(pattern)
            val urls = (snapshot.anime?.let { listOf(it.url) } ?: snapshot.animes?.map { it.url })
                ?: snapshot.episodes?.map { it.url }
                ?: snapshot.videos?.map { it.url }
                ?: emptyList()
            for (url in urls) {
                if (!regex.containsMatchIn(url)) {
                    error("Contract violation: url '$url' does not match pattern '$pattern'")
                }
            }
        }

        if (contract.fieldContains.isNotEmpty() || contract.fieldNotContains.isNotEmpty()) {
            fun valuesOf(field: String): List<String> = itemsList.mapNotNull { item ->
                when (field.lowercase()) {
                    "quality" -> (item as? VideoSnapshotDto)?.quality
                    "title" -> (item as? AnimeSnapshotDto)?.title
                    "name" -> (item as? EpisodeSnapshotDto)?.name
                    "hostername", "hoster_name" -> (item as? HosterSnapshotDto)?.hosterName
                    "url" -> when (item) {
                        is VideoSnapshotDto -> item.url
                        is AnimeSnapshotDto -> item.url
                        is EpisodeSnapshotDto -> item.url
                        is HosterSnapshotDto -> item.hosterUrl
                        else -> null
                    }
                    else -> null
                }
            }
            for ((field, needles) in contract.fieldContains) {
                val values = valuesOf(field)
                for (needle in needles) {
                    if (values.none { it.contains(needle, ignoreCase = true) }) {
                        error("Contract violation: no item has '$field' containing '$needle' (found: ${values.take(6)})")
                    }
                }
            }
            for ((field, needles) in contract.fieldNotContains) {
                val values = valuesOf(field)
                for (needle in needles) {
                    val offending = values.filter { it.contains(needle, ignoreCase = true) }
                    if (offending.isNotEmpty()) {
                        error("Contract violation: $field must not contain '$needle' (offending: ${offending.take(3)})")
                    }
                }
            }
        }

        if (contract.requireNonBlankFields.isNotEmpty()) {
            for (item in itemsList) {
                for (field in contract.requireNonBlankFields) {
                    val value = when (field.lowercase()) {
                        "title", "name", "hostername", "hoster_name" -> when (item) {
                            is AnimeSnapshotDto -> item.title
                            is EpisodeSnapshotDto -> item.name
                            is HosterSnapshotDto -> item.hosterName
                            else -> null
                        }
                        "internaldata", "internal_data" -> when (item) {
                            is HosterSnapshotDto -> item.internalData
                            is VideoSnapshotDto -> item.internalData
                            else -> null
                        }
                        "memo" -> when (item) {
                            is HosterSnapshotDto -> item.memo?.toString()
                            is VideoSnapshotDto -> item.memo?.toString()
                            else -> null
                        }
                        "url" -> when (item) {
                            is AnimeSnapshotDto -> item.url
                            is EpisodeSnapshotDto -> item.url
                            is HosterSnapshotDto -> item.hosterUrl
                            is VideoSnapshotDto -> item.url
                            else -> null
                        }
                        "quality" -> when (item) {
                            is VideoSnapshotDto -> item.quality
                            else -> null
                        }
                        "description" -> when (item) {
                            is AnimeSnapshotDto -> item.description
                            is EpisodeSnapshotDto -> item.summary
                            else -> null
                        }
                        "thumbnail_url", "thumbnailurl" -> when (item) {
                            is AnimeSnapshotDto -> item.thumbnailUrl
                            is EpisodeSnapshotDto -> item.thumbnailUrl
                            else -> null
                        }
                        "author" -> when (item) {
                            is AnimeSnapshotDto -> item.author
                            else -> null
                        }
                        "artist" -> when (item) {
                            is AnimeSnapshotDto -> item.artist
                            else -> null
                        }
                        "genre" -> when (item) {
                            is AnimeSnapshotDto -> item.genre
                            else -> null
                        }
                        else -> null
                    }
                    if (value.isNullOrBlank()) {
                        error("Contract violation: field '$field' is null or blank on item $item")
                    }
                }
            }
        }

        if (contract.memoOnly == true) {
            val offenders = buildList {
                snapshot.hosters?.filter { !it.internalData.isNullOrBlank() }?.forEach {
                    add("hoster '${it.hosterName}' -> internalData='${it.internalData}'")
                }
                snapshot.videos?.filter { !it.internalData.isNullOrBlank() }?.forEach {
                    add("video '${it.quality}' -> internalData='${it.internalData}'")
                }
            }
            if (offenders.isNotEmpty()) {
                error("Contract violation (memoOnly): extensions-lib 16 internalData is still used: $offenders")
            }
        }

        if (contract.relatedConsistency == true) {
            val supports = snapshot.supportsRelatedAnime ?: source.supportsRelatedAnimeOrNull() ?: false
            val relations = snapshot.relations.orEmpty()
            if (!supports && relations.isNotEmpty()) {
                error("Contract violation (relatedConsistency): supportsRelatedAnime=false but ${relations.size} relation group(s) returned")
            }
            if (relations.any { it.name.isBlank() }) {
                error("Contract violation (relatedConsistency): a relation group has a blank name")
            }
            if (relations.any { it.animes.isEmpty() }) {
                error("Contract violation (relatedConsistency): a relation group is empty")
            }
        }

        if (contract.episodeUpdateConsistency == true) {
            val updates = snapshot.episodeUpdates
                ?: error("Contract violation (episodeUpdateConsistency): no episode update returned")
            if (updates.size != EPISODE_UPDATE_FLAG_COMBINATIONS.size) {
                error("Contract violation (episodeUpdateConsistency): expected ${EPISODE_UPDATE_FLAG_COMBINATIONS.size} flag combinations, got ${updates.size}")
            }
            fun combo(details: Boolean, episodes: Boolean) = updates.firstOrNull {
                it.fetchDetails == details && it.fetchEpisodes == episodes
            } ?: error("Contract violation (episodeUpdateConsistency): missing combination details=$details episodes=$episodes")

            val full = combo(true, true)
            val detailsOnly = combo(true, false)
            val episodesOnly = combo(false, true)
            val untouched = combo(false, false)

            if (detailsOnly.episodes.size != untouched.episodes.size) {
                error("Contract violation (episodeUpdateConsistency): fetchEpisodes=false returned ${detailsOnly.episodes.size} episodes instead of the ${untouched.episodes.size} provided")
            }
            if (episodesOnly.episodes.size != full.episodes.size) {
                error("Contract violation (episodeUpdateConsistency): fetchDetails=false changed the episode count (${episodesOnly.episodes.size} vs ${full.episodes.size})")
            }
            if (episodesOnly.anime != untouched.anime) {
                error("Contract violation (episodeUpdateConsistency): fetchDetails=false modified the anime")
            }
            if (detailsOnly.anime != full.anime) {
                error("Contract violation (episodeUpdateConsistency): fetchEpisodes changed the anime details")
            }
        }

        if (contract.thumbnailsValid == true) {
            val thumbnails = snapshot.thumbnails
                ?: error("Contract violation (thumbnailsValid): no ThumbnailInfo returned")
            val urls = thumbnails.imageTileUrls
            if (urls.isEmpty()) error("Contract violation (thumbnailsValid): no image tile URL")
            urls.forEach { url ->
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    error("Contract violation (thumbnailsValid): malformed tile URL '$url'")
                }
            }
            if (thumbnails.tileInfo.isEmpty()) error("Contract violation (thumbnailsValid): no tile")
            var previousTime = -1L
            thumbnails.tileInfo.forEach { tile ->
                if (tile.imageIndex !in urls.indices) {
                    error("Contract violation (thumbnailsValid): tile imageIndex ${tile.imageIndex} out of ${urls.size} image(s)")
                }
                if (tile.x < 0 || tile.y < 0) error("Contract violation (thumbnailsValid): negative tile origin ${tile.x},${tile.y}")
                if (tile.width <= 0 || tile.height <= 0) error("Contract violation (thumbnailsValid): empty tile ${tile.width}x${tile.height}")
                if (tile.timeMs < 0) error("Contract violation (thumbnailsValid): negative timestamp ${tile.timeMs}")
                if (tile.timeMs < previousTime) error("Contract violation (thumbnailsValid): non monotonic timestamps (${tile.timeMs} after $previousTime)")
                previousTime = tile.timeMs
            }
            val spriteUrl = urls.first()
            try {
                client.newCall(Request.Builder().url(spriteUrl).build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("Contract violation (thumbnailsValid): sprite $spriteUrl answered ${response.code}")
                    }
                }
            } catch (e: IOException) {
                error("Contract violation (thumbnailsValid): sprite $spriteUrl unreachable (${e.message})")
            }
        }
    }

    private suspend fun invokeSuspendingMethod(target: Any, name: String, vararg args: Any?): Any? =
        suspendCancellableCoroutine { cont ->
            val method = target::class.java.methods.firstOrNull { it.name == name && it.parameterCount == args.size + 1 }
                ?: error("Suspending method '$name' with ${args.size} argument(s) not found on ${target::class.java.name}")
            method.isAccessible = true
            try {
                val res = method.invoke(target, *args, cont)
                if (res != kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED) {
                    cont.resume(res)
                }
            } catch (e: Exception) {
                val cause = if (e is java.lang.reflect.InvocationTargetException) e.targetException ?: e else e
                cont.resumeWithException(cause)
            }
        }

    private fun buildFilterList(source: AnimeHttpSource, filterMap: Map<String, JsonElement>): AnimeFilterList {
        val filterList = runCatching { source.getFilterList() }.getOrNull() ?: AnimeFilterList()
        if (filterMap.isEmpty()) return filterList

        for (filter in filterList) {
            applyFilterValue(filter, filterMap)
        }
        return filterList
    }

    private fun applyFilterValue(filter: Any, filterMap: Map<String, JsonElement>) {
        val name = when (filter) {
            is AnimeFilter<*> -> filter.name
            else -> return
        }

        val jsonValue = filterMap[name] ?: return

        when (filter) {
            is AnimeFilter.Select<*> -> {
                jsonValue.toString().toIntOrNull()?.let { index ->
                    filter.state = index
                } ?: run {
                    val str = jsonValue.toString().trim('"')
                    val idx = filter.values.indexOfFirst { it.toString().equals(str, ignoreCase = true) }
                    if (idx != -1) filter.state = idx
                }
            }
            is AnimeFilter.CheckBox -> {
                val boolVal = jsonValue.toString().toBooleanStrictOrNull() ?: (jsonValue.toString() == "1")
                filter.state = boolVal
            }
            is AnimeFilter.TriState -> {
                val stateInt = jsonValue.toString().toIntOrNull() ?: 0
                filter.state = stateInt
            }
            is AnimeFilter.Text -> {
                filter.state = jsonValue.toString().trim('"')
            }
            is AnimeFilter.Group<*> -> {
                if (jsonValue is JsonObject) {
                    filter.state.forEach { child ->
                        applyFilterValue(child as Any, jsonValue)
                    }
                }
            }
            else -> {
                runCatching {
                    val field = filter::class.java.declaredFields.firstOrNull { it.name == "state" }
                    field?.let {
                        it.isAccessible = true
                        jsonValue.toString().toIntOrNull()?.let { intVal -> it.set(filter, intVal) }
                            ?: jsonValue.toString().toBooleanStrictOrNull()?.let { bVal -> it.set(filter, bVal) }
                            ?: it.set(filter, jsonValue.toString().trim('"'))
                    }
                }
            }
        }
    }
}

data class SuiteResult(
    val total: Int,
    val passed: Int,
    val failed: Int,
    val updated: Int,
    val durationMs: Long,
)

data class SingleTestResult(
    val isSuccess: Boolean,
    val wasUpdated: Boolean,
    val actualSnapshot: ExpectedSnapshot?,
)

/** The four flag combinations exercised by the `GET_ANIME_EPISODE_UPDATE` target. */
private val EPISODE_UPDATE_FLAG_COMBINATIONS = listOf(
    true to true,
    true to false,
    false to true,
    false to false,
)
