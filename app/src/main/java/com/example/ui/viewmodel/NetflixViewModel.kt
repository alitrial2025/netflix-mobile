package com.example.ui.viewmodel

import com.example.data.SeriesEpisodeOrder
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import androidx.lifecycle.AndroidViewModel
import com.example.MainActivity
import com.example.R
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import androidx.compose.ui.graphics.Color
import com.example.data.CatalogData
import com.example.data.FirebaseSyncManager
import com.example.data.CloudWatchHistoryItem
import com.example.data.TvSessionData
import com.example.data.network.TmdbClient
import com.example.data.network.TmdbMediaResult
import com.example.data.network.mapGenreIds
import com.example.data.local.AppDatabase
import com.example.data.local.DownloadEntity
import com.example.data.local.ReminderEntity
import com.example.data.local.WatchProgressEntity
import com.example.data.model.CastDevice
import com.example.data.model.Episode
import com.example.data.model.GameItem
import com.example.discovery.recommendationTitle
import com.example.discovery.toDiscoveryMedia
import com.example.data.model.MediaItem
import com.example.data.model.SavedMoment
import com.example.data.SavedMomentsRepository
import com.example.data.model.MediaType
import com.example.data.model.NotificationIconType
import com.example.data.model.NotificationItem
import com.example.data.model.TrailerItem
import com.example.data.model.UserProfile
import com.example.data.model.ProfilePin
import com.example.data.repository.NetflixRepository
import com.example.data.NetMirrorResolver
import com.example.data.NetMirrorStream
import com.example.data.MobileSettingsStore
import com.example.data.MobileSetting
import com.example.data.CellularDataMode
import com.example.data.MobilePlaybackPolicy
import com.example.data.playbackNetwork
import com.example.data.observePlaybackNetwork
import com.example.data.NetworkDiagnostic
import com.example.data.TrailerResolver
import com.example.data.TrailerResolverCallback
import com.example.data.TrailerStream
import com.example.data.model.toEntity
import com.example.data.model.toUserProfile
import com.example.data.download.NetflixDownloadManager
import com.example.data.download.DownloadTaskInfo
import com.example.data.download.DownloadTaskStatus
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

enum class NavigationTab {
    HOME, CLIPS, NEW_HOT, SEARCH, MY_NETFLIX
}

enum class CategoryFilter {
    ALL, TV_SHOWS, MOVIES, GAMES, CATEGORIES
}

data class PlayerState(
    val media: MediaItem? = null,
    val episode: Episode? = null,
    val isPlaying: Boolean = true,
    val currentPositionSec: Int = 0,
    val durationSec: Int = 120,
    val playbackSpeed: Float = 1.0f,
    val audioTrack: String = "English [Original]",
    val subtitleTrack: String = "Off",
    val subtitleOffsetMs: Int = 0,
    val showControls: Boolean = true,
    val isLocked: Boolean = false,
    val showAudioSubtitleDialog: Boolean = false,
    val showEpisodeDrawer: Boolean = false,
    val showSkipIntro: Boolean = false,
    val introWindow: IntroWindow? = null,
    val isResolving: Boolean = false,
    val resolvedUrl: String? = null,
    val resolveHeaders: Map<String, String> = emptyMap(),
    val resolveError: String? = null,
    val sourceId: String? = null,
    val nextEpisode: Episode? = null,
    val nextEpisodeMedia: MediaItem? = null,
    val nextEpisodeLoading: Boolean = false,
    val nextEpisodeError: String? = null,
    val nextEpisodeChecked: Boolean = false,
    val hasEnded: Boolean = false,
    val audioLanguage: String = "Original",
    val subtitleLanguage: String = "Off",
    val captions: List<com.example.data.Caption> = emptyList()
)

class NetflixViewModel(application: Application) : AndroidViewModel(application) {

    private val repository: NetflixRepository = NetflixRepository(AppDatabase.getInstance(application).netflixDao())
    private val netMirrorResolver = NetMirrorResolver.getInstance(application)
    val syncManager: FirebaseSyncManager = FirebaseSyncManager(application)

    val lastSyncStatus: StateFlow<String> = syncManager.lastSyncStatus
    val pairedTvSessions: StateFlow<List<TvSessionData>> = syncManager.pairedTvSessions

    private val _isWarmupFinished = MutableStateFlow(false)
    val isWarmupFinished: StateFlow<Boolean> = _isWarmupFinished.asStateFlow()

    private val _hasCompletedSplash = MutableStateFlow(false)
    val hasCompletedSplash: StateFlow<Boolean> = _hasCompletedSplash.asStateFlow()

    fun completeSplash() {
        if (_isWarmupFinished.value) _hasCompletedSplash.value = true
    }

    private val _startupError = MutableStateFlow<String?>(null)
    val startupError: StateFlow<String?> = _startupError.asStateFlow()
    private var startupPreparationJob: Job? = null

    fun retryStartup() {
        if (startupPreparationJob?.isActive == true) return
        _startupError.value = null
        _isWarmupFinished.value = false
        startupPreparationJob = viewModelScope.launch {
            try {
                val prepared = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                    startupCacheJob?.join()
                    loadCachedCatalog()
                    val subscription = syncManager.prepareEntrySession()
                    // A local library without a recoverable entitlement can still open.
                    // Its Guest sentinel is not a server downgrade of the saved account.
                    if (!syncManager.isOfflineLibraryEntry() || syncManager.hasAdmittedEntrySession()) {
                        setUserSubscription(subscription)
                        saveStoredSubscription(subscription)
                    }
                    if (!syncManager.isOfflineLibraryEntry()) {
                        awaitCatalogWhileOnline(catalogRefreshJob,
                            observePlaybackNetwork(getApplication()).map { it.online })
                    } else {
                        // A refresh started before the outage may still be pending. It
                        // must not cover the local library with the catalog loading overlay.
                        _isLoadingCatalog.value = false
                    }
                    if (subscription.isActive && !syncManager.hasAdmittedEntrySession() &&
                        !syncManager.isOfflineLibraryEntry()) {
                        throw com.example.data.MembershipCheckException()
                    }
                    syncManager.listenToSubscription(::acceptSubscriptionUpdate)
                    true
                } ?: false
                if (!prepared) throw java.io.IOException("App preparation took too long. Check your connection and retry.")
                _isWarmupFinished.value = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                _startupError.value = failure.message ?: "Couldn't finish preparing your account. Reconnect and try again."
            }
        }
    }

    private fun acceptSubscriptionUpdate(subscription: com.example.data.model.UserSubscription) {
        if (syncManager.isOfflineLibraryEntry() && !syncManager.hasAdmittedEntrySession()) return
        setUserSubscription(subscription)
        saveStoredSubscription(subscription)
        if (subscription.isActive && !syncManager.hasAdmittedEntrySession() &&
            !syncManager.isOfflineLibraryEntry()) {
            _isWarmupFinished.value = false
        } else if (_hasCompletedSplash.value) {
            _startupError.value = null
            _isWarmupFinished.value = true
        }
    }

    private val _isLoadingCatalog = MutableStateFlow(true)
    val isLoadingCatalog: StateFlow<Boolean> = _isLoadingCatalog.asStateFlow()

    private val catalogCache = com.example.data.CatalogDiskCache(java.io.File(application.filesDir, "catalog-cache.json"))

    private val heroArtworkCache = com.example.data.CatalogDiskCache(java.io.File(application.filesDir, "hero-artwork-cache.json"))
    private val heroArtworkUpdates = MutableStateFlow<List<MediaItem>>(emptyList())
    private val homeCategoryRepository = com.example.data.HomeCategoryRepository(
        fetch = { type, parameters ->
            val response = if (type == MediaType.MOVIE) TmdbClient.service.discoverReleaseMovies(parameters + ("api_key" to TmdbClient.apiKey))
                else TmdbClient.service.discoverReleaseTv(parameters + ("api_key" to TmdbClient.apiKey))
            response.results.map { result -> mapResultToMedia(result, type).copy(maturityRating = "18+") }
        },
        readCache = { category -> withContext(Dispatchers.IO) {
            val file = java.io.File(getApplication<Application>().filesDir, "home-categories/${category.key}-v1.json")
            com.example.data.CatalogDiskCache(file).readOrNull()?.let { com.example.data.CachedHomeCategory(it, file.lastModified()) }
        } },
        writeCache = { category, items -> withContext(Dispatchers.IO) {
            val folder = java.io.File(getApplication<Application>().filesDir, "home-categories").apply { mkdirs() }
            com.example.data.CatalogDiskCache(java.io.File(folder, "${category.key}-v1.json")).write(items, allowEmpty = true)
        } }
    )
    private val catalogPersistenceLock = kotlinx.coroutines.sync.Mutex()
    private val heroArtwork = com.example.data.HeroArtworkRepository({ type, id ->
        if (type == MediaType.MOVIE) TmdbClient.service.getMovieImages(id, TmdbClient.apiKey)
        else TmdbClient.service.getTvShowImages(id, TmdbClient.apiKey)
    })

    private suspend fun persistCatalog() {
        catalogPersistenceLock.withLock {
            withContext(Dispatchers.IO) {
                catalogCache.write(_catalogMedia.value)
                heroArtworkCache.write(heroArtworkUpdates.value)
            }
        }
    }

    private fun setupOfflineFallbacks() {
        // A failed refresh must not erase metadata needed by offline downloads and history.
        CatalogData.allMedia = _catalogMedia.value
    }

    private var catalogRefreshJob: Job? = null

    fun refreshCatalog() = fetchTmdbCatalog()

    private fun hasCatalogNetwork(): Boolean {
        return playbackNetwork(getApplication()).online
    }

    private suspend fun loadCachedCatalog() {
        val cached = withContext(Dispatchers.IO) { catalogCache.read() }
        if (heroArtworkUpdates.value.isEmpty()) {
            heroArtworkUpdates.value = withContext(Dispatchers.IO) { heroArtworkCache.read().takeLast(64) }
        }
        if (_catalogMedia.value.isEmpty() && cached.isNotEmpty()) {
            _catalogMedia.value = cached
            CatalogData.allMedia = cached
        }
    }

    private fun fetchTmdbCatalog() {
        if (catalogRefreshJob?.isActive == true) return
        catalogRefreshJob = viewModelScope.launch(Dispatchers.Default) {
            _isLoadingCatalog.value = true
            try {
                loadCachedCatalog()
                if (!hasCatalogNetwork()) { setupOfflineFallbacks(); return@launch }
                val requestSlots = kotlinx.coroutines.sync.Semaphore(4)
                fun request(block: suspend () -> com.example.data.network.TmdbResponse) = async {
                    requestSlots.acquire()
                    try { requestCatalogSection(block) } finally { requestSlots.release() }
                }
                val apiKey = TmdbClient.apiKey
                if (apiKey.isEmpty() || apiKey == "PLACEHOLDER") {
                    setupOfflineFallbacks()
                    _isLoadingCatalog.value = false
                    return@launch
                }

                val trendingMoviesDeferred = request { TmdbClient.service.getTrendingMovies(apiKey) }
                val trendingTvDeferred = request { TmdbClient.service.getTrendingTv(apiKey) }
                val topRatedMoviesDeferred = request { TmdbClient.service.getTopRatedMovies(apiKey) }
                val topRatedTvDeferred = request { TmdbClient.service.getTopRatedTv(apiKey) }

                val popularMoviesDeferred = request { TmdbClient.service.getPopularMovies(apiKey) }
                val popularTvDeferred = request { TmdbClient.service.getPopularTv(apiKey) }

                // Category & Genre Discovery (Crime, Action, Sci-Fi, Thriller, Animation, Comedy, Drama, Horror, Romance, Documentary)
                val crimeMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "80,53") }
                val crimeTvDeferred = request { TmdbClient.service.discoverTv(apiKey, withGenres = "80,9648") }
                val actionMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "28,12") }
                val sciFiMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "878") }
                val animationMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "16,10751") }
                val comedyMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "35") }
                val dramaMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "18") }
                val horrorMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "27") }
                val romanceMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "10749") }
                val docMoviesDeferred = request { TmdbClient.service.discoverMovies(apiKey, withGenres = "99") }
                val actionTvDeferred = request { TmdbClient.service.discoverTv(apiKey, withGenres = "10759") }
                val sciFiTvDeferred = request { TmdbClient.service.discoverTv(apiKey, withGenres = "10765") }

                val trendingMoviesTask = trendingMoviesDeferred.await()
                val trendingTvTask = trendingTvDeferred.await()
                val topRatedMoviesTask = topRatedMoviesDeferred.await()
                val topRatedTvTask = topRatedTvDeferred.await()

                val popularMoviesTask = popularMoviesDeferred.await()
                val popularTvTask = popularTvDeferred.await()

                val crimeMovies = crimeMoviesDeferred.await()
                val crimeTv = crimeTvDeferred.await()
                val actionMovies = actionMoviesDeferred.await()
                val sciFiMovies = sciFiMoviesDeferred.await()
                val animationMovies = animationMoviesDeferred.await()
                val comedyMovies = comedyMoviesDeferred.await()
                val dramaMovies = dramaMoviesDeferred.await()
                val horrorMovies = horrorMoviesDeferred.await()
                val romanceMovies = romanceMoviesDeferred.await()
                val docMovies = docMoviesDeferred.await()
                val actionTv = actionTvDeferred.await()
                val sciFiTv = sciFiTvDeferred.await()

                val mappedItems = mutableListOf<MediaItem>()

                trendingMoviesTask?.results?.forEach { result ->
                    mappedItems.add(mapResultToMedia(result, MediaType.MOVIE, isTrending = true))
                }

                trendingTvTask?.results?.forEach { result ->
                    mappedItems.add(mapResultToMedia(result, MediaType.TV_SHOW, isTrending = true))
                }

                topRatedMoviesTask?.results?.take(10)?.forEachIndexed { index, result ->
                    mappedItems.add(mapResultToMedia(result, MediaType.MOVIE, topRank = index + 1))
                }

                topRatedTvTask?.results?.take(10)?.forEachIndexed { index, result ->
                    mappedItems.add(mapResultToMedia(result, MediaType.TV_SHOW, topRank = index + 1))
                }


                popularMoviesTask?.results?.forEach { result ->
                    mappedItems.add(mapResultToMedia(result, MediaType.MOVIE))
                }

                popularTvTask?.results?.forEach { result ->
                    mappedItems.add(mapResultToMedia(result, MediaType.TV_SHOW))
                }

                // Add genre discovered media
                crimeMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                crimeTv?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.TV_SHOW)) }
                actionMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                sciFiMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                animationMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                comedyMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                dramaMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                horrorMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                romanceMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                docMovies?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.MOVIE)) }
                actionTv?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.TV_SHOW)) }
                sciFiTv?.results?.forEach { mappedItems.add(mapResultToMedia(it, MediaType.TV_SHOW)) }

                // Pure TMDB real catalog
                val deduplicated = mappedItems.distinctBy { it.id }
                if (deduplicated.isEmpty()) throw java.io.IOException("Catalog is unavailable")
                withContext(Dispatchers.Main.immediate) {
                    val previous = _catalogMedia.value.associateBy { it.type to it.id }
                    val refreshed = deduplicated.map { item ->
                        val artwork = previous[item.type to item.id]
                        item.copy(logoUrl = artwork?.logoUrl, heroPosterUrl = artwork?.heroPosterUrl)
                    }
                    _catalogMedia.value = refreshed
                    CatalogData.allMedia = refreshed
                }
                persistCatalog()

                // History and notifications come from actual user actions, not catalog fixtures.

            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                // If TMDB loading fails for network reasons, do offline fallbacks gracefully
                setupOfflineFallbacks()
            } finally {
                _isLoadingCatalog.value = false
            }
        }
    }

    private fun mapResultToMedia(
        result: TmdbMediaResult,
        mediaType: MediaType,
        isTrending: Boolean = false,
        isComingSoon: Boolean = false,
        topRank: Int? = null
    ): MediaItem {
        val idStr = result.id.toString()
        val title = result.title ?: result.name ?: result.originalTitle ?: result.originalName ?: "Untitled Movie"
        val year = try {
            val dateStr = result.releaseDate ?: result.firstAirDate ?: ""
            if (dateStr.length >= 4) dateStr.substring(0, 4).toInt() else 2025
        } catch (e: Exception) {
            2025
        }

        val poster = result.posterPath?.let { "https://image.tmdb.org/t/p/w342$it" }
        val backdrop = result.backdropPath?.let { "https://image.tmdb.org/t/p/w780$it" }
        val genreList = mapGenreIds(result.genreIds)
        val matchPct = ((result.voteAverage ?: 7.5) * 10).toInt().coerceIn(60, 100)

        val durationOrSeasons = if (mediaType == MediaType.MOVIE) "2h 05m" else "1 Season"
        val maturityRating = if (genreList.contains("Kids") || genreList.contains("Animation") || genreList.contains("Family")) "PG" else "16+"

        return MediaItem(
            id = idStr,
            title = title,
            type = mediaType,
            description = result.overview ?: "No synopsis available.",
            tagline = "",
            matchPercentage = matchPct,
            maturityRating = maturityRating,
            releaseYear = year,
            durationOrSeasons = durationOrSeasons,
            isOriginal = false,
            top10Rank = topRank,
            genres = genreList,
            cast = emptyList(),
            director = "Unknown Director",
            isTrending = isTrending,
            isComingSoon = isComingSoon && com.example.discovery.ReleasePolicy.isUpcoming(result.releaseDate ?: result.firstAirDate),
            releaseDate = result.releaseDate ?: result.firstAirDate,
            originalLanguage = result.originalLanguage,
            genreIds = result.genreIds, voteAverage = result.voteAverage ?: 0.0,
            voteCount = result.voteCount, popularity = result.popularity,
            releaseDateBadge = if (isComingSoon) {
                val parts = (result.releaseDate ?: "").split("-")
                if (parts.size >= 3) {
                    val month = when (parts[1]) {
                        "01" -> "JAN"
                        "02" -> "FEB"
                        "03" -> "MAR"
                        "04" -> "APR"
                        "05" -> "MAY"
                        "06" -> "JUN"
                        "07" -> "JUL"
                        "08" -> "AUG"
                        "09" -> "SEP"
                        "10" -> "OCT"
                        "11" -> "NOV"
                        "12" -> "DEC"
                        else -> "SEP"
                    }
                    "$month ${parts[2]}"
                } else "SEP 15"
            } else null,
            posterUrl = poster,
            backdropUrl = backdrop,
            episodes = emptyList()
        )
    }

    // Dynamic Profile Local Persistence
    private fun getProfilePrefs(): SharedPreferences {
        return getApplication<Application>().getSharedPreferences("netflix_profiles_prefs", Context.MODE_PRIVATE)
    }

    private fun loadLocalProfiles(): List<UserProfile> {
        return try {
            if (getProfilePrefs().getString("local_account_uid", null) != syncManager.getUserId()) {
                return emptyList()
            }
            val jsonStr = getProfilePrefs().getString("profiles_json", null)
            if (!jsonStr.isNullOrBlank()) {
                val array = JSONArray(jsonStr)
                val list = mutableListOf<UserProfile>()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    list.add(
                        UserProfile(
                            id = obj.optString("id", "p_$i"),
                            name = obj.optString("name", "User"),
                            avatarUrl = obj.optString("avatarUrl", null).takeIf { !it.isNullOrEmpty() },
                            avatarType = try {
                                com.example.data.model.AvatarType.valueOf(obj.optString("avatarType", "CUSTOM"))
                            } catch (e: Exception) { com.example.data.model.AvatarType.CUSTOM },
                            isKids = obj.optBoolean("isKids", false),
                            maxAge = obj.optInt("maxAge", 18),
                            pin = obj.optString("pin", null).takeIf { !it.isNullOrEmpty() },
                            language = obj.optString("language", "English"),
                            audioLanguage = obj.optString("audioLanguage", "Original"),
                            subtitleLanguage = obj.optString("subtitleLanguage", "Off"),
                            autoplayNext = obj.optBoolean("autoplayNext", true),
                            autoplayPreviews = obj.optBoolean("autoplayPreviews", true),
                            gameHandle = obj.optString("gameHandle", null).takeIf { !it.isNullOrEmpty() },
                            favoriteGenres = obj.optJSONArray("favoriteGenres")?.let { array -> (0 until array.length()).map { array.getString(it) } }.orEmpty()
                        )
                    )
                }
                list
            } else emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun ensureLocalAccountOwnership() {
        val uid = syncManager.getUserId()
        val prefs = getProfilePrefs()
        val previousUid = prefs.getString("local_account_uid", null)
        if (previousUid == null) {
            // Preserve an older install's local rows only if Firebase has
            // restored a signed-in account. Otherwise their owner is unknown.
            if (uid.isNotBlank() && syncManager.isAuthenticated()) {
                prefs.edit().putString("local_account_uid", uid).apply()
            } else {
                repository.clearAccountData()
                prefs.edit().clear().putString("local_account_uid", "").apply()
            }
        } else if (previousUid != uid) {
            repository.clearAccountData()
            prefs.edit().clear().putString("local_account_uid", uid).apply()
            _showProfileWalkthrough.value = false
            _editingProfile.value = null
            _profiles.value = emptyList()
            _activeProfile.value = UserProfile(id = "p_temp", name = "User")
            _showProfilePicker.value = false
            _userSubscription.value = com.example.data.model.UserSubscription()
            _watchHistory.value = emptyList()
        }
    }

    private var accountResetJob: Job? = null
    private val _watchHistory = MutableStateFlow<List<CloudWatchHistoryItem>>(emptyList())
    val watchHistory: StateFlow<List<CloudWatchHistoryItem>> = _watchHistory.asStateFlow()

    private fun saveProfilesLocally(list: List<UserProfile>) {
        try {
            val array = JSONArray()
            list.forEach { profile ->
                val obj = JSONObject().apply {
                    put("id", profile.id)
                    put("name", profile.name)
                    put("avatarUrl", profile.avatarUrl ?: "")
                    put("avatarType", profile.avatarType.name)
                    put("isKids", profile.isKids)
                    put("maxAge", profile.maxAge)
                    put("pin", profile.pin ?: "")
                    put("language", profile.language)
                    put("audioLanguage", profile.audioLanguage)
                    put("subtitleLanguage", profile.subtitleLanguage)
                    put("favoriteGenres", JSONArray(profile.favoriteGenres))
                    put("autoplayNext", profile.autoplayNext)
                    put("autoplayPreviews", profile.autoplayPreviews)
                    put("gameHandle", profile.gameHandle ?: "")
                }
                array.put(obj)
            }
            getProfilePrefs().edit().putString("profiles_json", array.toString()).apply()
        } catch (e: Exception) {
            android.util.Log.e("NetflixViewModel", "Error saving profiles locally: ${e.message}")
        }
    }

    private fun createDefaultPrimaryProfile(email: String?): UserProfile {
        val displayName = if (!email.isNullOrBlank()) {
            email.substringBefore("@").replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        } else {
            "Main Profile"
        }
        return UserProfile(
            id = "p_primary",
            name = displayName,
            avatarType = com.example.data.model.AvatarType.CUSTOM,
            avatarUrl = com.example.data.model.AvatarUrls.urls[0]
        )
    }

    private val initialProfilesList: List<UserProfile> by lazy {
        val local = loadLocalProfiles()
        if (local.isNotEmpty()) local
        else if (syncManager.currentUserEmail.value != null) listOf(createDefaultPrimaryProfile(syncManager.currentUserEmail.value))
        else emptyList()
    }

    // Profile state
    private val _profiles = MutableStateFlow<List<UserProfile>>(initialProfilesList)
    val profiles: StateFlow<List<UserProfile>> = _profiles.asStateFlow()

    private val _activeProfile = MutableStateFlow<UserProfile>(initialProfilesList.firstOrNull() ?: UserProfile(id = "p_temp", name = "User"))
    val activeProfile: StateFlow<UserProfile> = _activeProfile.asStateFlow()

    private val _showProfilePicker = MutableStateFlow(syncManager.currentUserEmail.value != null && initialProfilesList.isNotEmpty())
    val showProfilePicker: StateFlow<Boolean> = _showProfilePicker.asStateFlow()

    private val _isSavingProfile = MutableStateFlow(false)
    val isSavingProfile: StateFlow<Boolean> = _isSavingProfile.asStateFlow()
    private val _profileSaveError = MutableStateFlow<String?>(null)
    val profileSaveError: StateFlow<String?> = _profileSaveError.asStateFlow()
    private var profileWriteJob: Job? = null
    private val _editingProfile = MutableStateFlow<UserProfile?>(null)
    val editingProfile: StateFlow<UserProfile?> = _editingProfile.asStateFlow()

    private val _showProfileWalkthrough = MutableStateFlow(false)
    val showProfileWalkthrough: StateFlow<Boolean> = _showProfileWalkthrough.asStateFlow()
    private val _showEditProfileScreen = MutableStateFlow(false)
    val showEditProfileScreen: StateFlow<Boolean> = _showEditProfileScreen.asStateFlow()

    private val _showAvatarPicker = MutableStateFlow(false)
    val showAvatarPicker: StateFlow<Boolean> = _showAvatarPicker.asStateFlow()

    private val _transitioningProfile = MutableStateFlow<UserProfile?>(null)
    val transitioningProfile: StateFlow<UserProfile?> = _transitioningProfile.asStateFlow()

    init {
        com.example.data.SubscriptionTime.initialize(application)
        com.example.data.model.UserSubscription.clock = { com.example.data.SubscriptionTime.now() }
    }

    private var subscriptionExpiryJob: Job? = null
    private val _userSubscription = MutableStateFlow<com.example.data.model.UserSubscription>(loadStoredSubscription())
    val userSubscription: StateFlow<com.example.data.model.UserSubscription> = _userSubscription.asStateFlow()

    private fun loadStoredSubscription(): com.example.data.model.UserSubscription {
        val isUserSignedIn = syncManager.currentUserEmail.value != null
        if (!isUserSignedIn) {
            return com.example.data.model.UserSubscription(
                status = "NONE",
                planId = "plan_guest",
                planName = "Guest",
                amount = 0,
                expiresAt = 0L
            )
        }
        val prefs = getProfilePrefs()
        if (prefs.getString("local_account_uid", null) != syncManager.getUserId()) {
            return com.example.data.model.UserSubscription()
        }
        val planId = prefs.getString("user_plan_id", "plan_guest") ?: "plan_guest"
        val planName = prefs.getString("user_plan_name", "Guest") ?: "Guest"
        val status = prefs.getString("user_plan_status", "NONE") ?: "NONE"
        return com.example.data.model.UserSubscription(
            status = status,
            planId = planId,
            planName = planName,
            amount = prefs.getInt("user_plan_amount", 0),
            currency = prefs.getString("user_plan_currency", "KES") ?: "KES",
            paymentReference = prefs.getString("user_plan_reference", "") ?: "",
            mpesaReceipt = prefs.getString("user_plan_receipt", "") ?: "",
            subscribedAt = prefs.getLong("user_plan_subscribed_at", 0L),
            expiresAt = prefs.getLong("user_plan_expires_at", 0L)
        )
    }

    private fun setUserSubscription(sub: com.example.data.model.UserSubscription) {
        subscriptionExpiryJob?.cancel()
        val effective = when {
            (sub.status.equals("ACTIVE", true) || sub.status.equals("GRACE_PERIOD", true)) && !sub.isActive -> sub.copy(status = "EXPIRED")
            sub.status.equals("ACTIVE", true) && sub.isInRenewalGrace -> sub.copy(status = "GRACE_PERIOD")
            else -> sub
        }
        _userSubscription.value = effective
        com.example.data.SubscriptionReminders.schedule(getApplication(), syncManager.getUserId(), effective.expiresAt, effective.isActive)
        if (!sub.isClipsAllowed && _selectedTab.value == NavigationTab.CLIPS) {
            _selectedTab.value = NavigationTab.HOME
        }
        if (!sub.isGamesAllowed && _categoryFilter.value == CategoryFilter.GAMES) {
            _categoryFilter.value = CategoryFilter.ALL
        }
        val playingMedia = _playerState.value.media
        if (playingMedia != null && _playerState.value.sourceId != "Trailer" &&
            (!effective.isActive || effective.isMediaLocked(playingMedia.id, playingMedia.title) ||
                !com.example.data.DeviceAccessGuard.isConfirmed(syncManager.getUserId(), effective.planId, effective.expiresAt, effective.status))) {
            closePlayer()
        }
        if (!effective.isActive) syncManager.releaseEntrySession()
        if (!effective.isDownloadsForYouAllowed) smartCuratorJob?.cancel()
        if (effective.isActive) {
            subscriptionExpiryJob = viewModelScope.launch {
                while (_userSubscription.value == effective && effective.isActive) {
                    if (effective.status.equals("ACTIVE", true) && effective.isInRenewalGrace) {
                        val grace = effective.copy(status = "GRACE_PERIOD")
                        saveStoredSubscription(grace)
                        setUserSubscription(grace)
                        return@launch
                    }
                    if (com.example.data.SubscriptionReminders.claimInApp(getApplication(), syncManager.getUserId(), effective.expiresAt, effective.renewalReminderDue))
                        showToast("Renew your NetflixPro membership today. Your renewal allowance ends tomorrow.")
                    val boundary = if (effective.status.equals("ACTIVE", true)) effective.expiresAt else effective.accessEndsAt
                    delay((boundary - com.example.data.SubscriptionTime.now()).coerceIn(1L, 60_000L))
                }
                if (_userSubscription.value == effective) {
                    val expired = effective.copy(status = "EXPIRED")
                    setUserSubscription(expired)
                    saveStoredSubscription(expired)
                }
            }
        }
    }

    fun updateSubscription(sub: com.example.data.model.UserSubscription) {
        val uid = syncManager.getUserId()
        if (!syncManager.isAuthenticated() || sub.mpesaReceipt.isBlank()) return
        viewModelScope.launch {
            try {
                val confirmed = syncManager.loadConfirmedSubscription(sub.mpesaReceipt, sub.paymentReference)
                if (syncManager.getUserId() != uid) return@launch
                if (confirmed != null) {
                    val admitted = syncManager.prepareEntrySession(confirmed)
                    setUserSubscription(admitted)
                    saveStoredSubscription(admitted)
                } else {
                    showToast("Membership could not be confirmed. Retry your payment code; do not pay again.")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                showToast("Payment was saved. Reconnect to refresh your membership; do not pay again.")
            }
        }
    }

    private fun saveStoredSubscription(sub: com.example.data.model.UserSubscription) {
        getProfilePrefs().edit()
            .putString("user_plan_id", sub.planId)
            .putString("user_plan_name", sub.planName)
            .putString("user_plan_status", sub.status)
            .putInt("user_plan_amount", sub.amount)
            .putString("user_plan_currency", sub.currency)
            .putString("user_plan_reference", sub.paymentReference)
            .putString("user_plan_receipt", sub.mpesaReceipt)
            .putLong("user_plan_subscribed_at", sub.subscribedAt)
            .putLong("user_plan_expires_at", sub.expiresAt)
            .apply()
    }

    private fun hasVerifiedMembership(): Boolean {
        val sub = _userSubscription.value
        return syncManager.isAuthenticated() && syncManager.hasAdmittedEntrySession() &&
            com.example.data.DeviceAccessGuard.isConfirmed(syncManager.getUserId(), sub.planId, sub.expiresAt, sub.status)
    }

    fun isMovieLocked(media: MediaItem): Boolean =
        !hasVerifiedMembership() || _userSubscription.value.isMediaLocked(media.id, media.title)

    private val _membershipPrompt = MutableStateFlow<MediaItem?>(null)
    val membershipPrompt: StateFlow<MediaItem?> = _membershipPrompt.asStateFlow()
    fun dismissMembershipPrompt() { _membershipPrompt.value = null }
    fun watchPromptTrailer() {
        val media = _membershipPrompt.value ?: return
        _membershipPrompt.value = null
        playTrailer(media, "Trailer: ${media.title}")
    }
    private val _showDownloadMembershipPrompt = MutableStateFlow(false)
    val showDownloadMembershipPrompt: StateFlow<Boolean> = _showDownloadMembershipPrompt.asStateFlow()
    fun requestDownloadMembership() { _showDownloadMembershipPrompt.value = true }
    fun dismissDownloadMembershipPrompt() { _showDownloadMembershipPrompt.value = false }
    fun subscribeFromDownloadPrompt() {
        dismissDownloadMembershipPrompt()
        if (syncManager.isAuthenticated()) openSubscriptionSheet(true) else {
            subscribeAfterAuthentication = true
            openAuthScreen(true)
        }
    }

    private var subscribeAfterAuthentication = false
    fun subscribeFromPrompt() {
        _membershipPrompt.value = null
        if (syncManager.isAuthenticated()) openSubscriptionSheet(true) else {
            subscribeAfterAuthentication = true
            openAuthScreen(true)
        }
    }
    private fun finishSubscriptionNavigation() {
        if (subscribeAfterAuthentication && syncManager.isAuthenticated()) {
            subscribeAfterAuthentication = false
            openSubscriptionSheet(true)
        }
    }
    private val _showSubscriptionSheet = MutableStateFlow(false)
    val showSubscriptionSheet: StateFlow<Boolean> = _showSubscriptionSheet.asStateFlow()

    fun openSubscriptionSheet(open: Boolean) {
        _showSubscriptionSheet.value = open
    }

    private val _showTrailerEndPrompt = MutableStateFlow(false)
    val showTrailerEndPrompt: StateFlow<Boolean> = _showTrailerEndPrompt.asStateFlow()

    fun dismissTrailerEndPrompt() {
        _showTrailerEndPrompt.value = false
    }

    /** Called by the player when trailer playback reaches the end */
    fun onTrailerPlaybackEnded() {
        closePlayer()
        if (!syncManager.isAuthenticated()) {
            _showTrailerEndPrompt.value = true
        } else {
            showToast("Upgrade your plan to stream the full movie.")
            _showSubscriptionSheet.value = true
        }
    }

    private val sharedReleaseReminders by lazy { com.example.discovery.SharedReleaseReminders(getApplication()) }
    private val liveDiscovery by lazy { com.example.discovery.createReleaseDiscovery(getApplication()) }
    private val communityDiscovery = com.example.discovery.CommunityDiscovery()
    private val qualifiedPlayback = com.example.discovery.QualifiedPlayback()
    private val releaseTitles = MutableStateFlow<List<MediaItem>>(emptyList())
    private val discoveryDay = MutableStateFlow(com.example.discovery.ReleasePolicy.day())
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val profileRatings = _activeProfile.flatMapLatest { repository.getAllRatings(it.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private data class TasteInputs(val profile: UserProfile, val history: List<com.example.data.CloudWatchHistoryItem>,
        val ratings: List<com.example.data.local.RatingEntity>)
    private val tasteInputs = combine(_activeProfile, _watchHistory, profileRatings) { profile, history, ratings -> TasteInputs(profile,history,ratings) }
    val upcomingReleases = combine(liveDiscovery.feed, _activeProfile) { feed, profile ->
        feed.upcoming.map { it.toDiscoveryMedia(true) }.filter { !profile.hasMaturityRestriction || it.isKidSafe(profile.contentMaxAge) }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recentReleases = combine(liveDiscovery.feed, _activeProfile, communityDiscovery.counts) { feed, profile, counts ->
        val items = feed.recent.map { it.toDiscoveryMedia(false) }.filter { !profile.hasMaturityRestriction || it.isKidSafe(profile.contentMaxAge) }
        items.sortedByDescending { counts[it.recommendationTitle().key] ?: 0L }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private fun startLiveDiscovery() {
        communityDiscovery.start(viewModelScope)
        viewModelScope.launch {
            _activeProfile.collectLatest { profile ->
                val owner=syncManager.getUserId()
                val local=repository.reminders.first()
                if(owner!=syncManager.getUserId() || _activeProfile.value.id!=profile.id) return@collectLatest
                val legacy=local.mapNotNull { saved -> _catalogMedia.value.firstOrNull { it.id==saved.mediaId }?.recommendationTitle()?.key }.toSet()
                sharedReleaseReminders.select(profile.id,legacy)
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            liveDiscovery.feed.collect { feed ->
                releaseTitles.value = (feed.recent.map { it.toDiscoveryMedia(false) } + feed.upcoming.map { it.toDiscoveryMedia(true) })
                    .distinctBy { "${it.type}:${it.id}" }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                discoveryDay.value = com.example.discovery.ReleasePolicy.day()
                liveDiscovery.refresh(online = hasCatalogNetwork())
                delay(60_000)
            }
        }
    }

    // Dynamic catalog StateFlow
    private val _catalogMedia = MutableStateFlow<List<MediaItem>>(emptyList())
    val catalogMedia: StateFlow<List<MediaItem>> = _catalogMedia.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)
    private val recommendationResult = combine(_catalogMedia, tasteInputs, communityDiscovery.counts, releaseTitles, discoveryDay) { catalog, inputs, crowd, releases, _ ->
        val profile = inputs.profile
        // Keep legacy catalogue ID lookups unambiguous; the dedicated release feeds use typed identity.
        val merged = (catalog.map { it.copy(isComingSoon = !com.example.discovery.ReleasePolicy.isPlayableDate(it.releaseDate)) } + releases)
            .distinctBy { it.id }.filter { !profile.hasMaturityRestriction || it.isKidSafe(profile.contentMaxAge) }
        val byKey = merged.associateBy { it.recommendationTitle().key }
        val history = inputs.history.map { event ->
            val kind = if(event.type == "TV_SHOW" || event.type == "Series") "tv" else "movie"
            com.example.discovery.TasteSignal("$kind:${event.mediaId}",event.genreIds.toSet(),event.lastWatchedTimestamp,
                event.positionSeconds,event.durationSeconds,kind == "movie")
        }
        val ratings = inputs.ratings.mapNotNull { rating -> merged.firstOrNull { it.id == rating.mediaId }?.let { it.recommendationTitle().key to rating.ratingType } }.toMap()
        val rank = com.example.discovery.RecommendationEngine.rank(merged.map { it.recommendationTitle() },profile.id,
            com.example.discovery.RecommendationEngine.preferredGenres(profile.favoriteGenres),history,ratings,crowd,limit=merged.size)
        val rankedKeys = rank.toHashSet()
        val picks = rank.mapNotNull { byKey[it] }
        RecommendationResult(picks + merged.filter { it.recommendationTitle().key !in rankedKeys }, picks.take(20))
    }.debounce(300).flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), RecommendationResult())
    private data class RecommendationResult(val catalog: List<MediaItem> = emptyList(), val picks: List<MediaItem> = emptyList())
    val displayCatalogMedia = combine(recommendationResult, heroArtworkUpdates) { result, artwork ->
        com.example.data.enrichHeroArtwork(result.catalog, artwork)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val personalizedMedia = combine(recommendationResult, heroArtworkUpdates) { result, artwork ->
        com.example.data.enrichHeroArtwork(result.picks, artwork)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Navigation and Categories
    private val _selectedTab = MutableStateFlow(NavigationTab.HOME)
    val selectedTab: StateFlow<NavigationTab> = _selectedTab.asStateFlow()

    private val _categoryFilter = MutableStateFlow(CategoryFilter.ALL)
    val categoryFilter: StateFlow<CategoryFilter> = _categoryFilter.asStateFlow()

    private val _selectedCategoryGenre = MutableStateFlow<String?>(null)
    val selectedCategoryGenre: StateFlow<String?> = _selectedCategoryGenre.asStateFlow()

    private val rawHomeCategoryState = MutableStateFlow(com.example.data.HomeCategoryState())
    val homeCategoryState = combine(rawHomeCategoryState, heroArtworkUpdates, _activeProfile) { state, artwork, profile ->
        state.copy(items = com.example.data.enrichHeroArtwork(state.items, artwork).filter {
            !profile.hasMaturityRestriction || it.isKidSafe(profile.contentMaxAge)
        })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.data.HomeCategoryState())

    suspend fun loadHomeCategory(label: String?, online: Boolean, force: Boolean = false) {
        val category = com.example.data.model.HomeCategory.fromLabel(label)
        if (category == null) { rawHomeCategoryState.value = com.example.data.HomeCategoryState(); return }
        val local = if (category.isService) emptyList() else displayCatalogMedia.value.filter { it.matchesGenre(category.label) }
        rawHomeCategoryState.value = com.example.data.HomeCategoryState(category, local, loading = online)
        val result = homeCategoryRepository.load(category, online, force)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val known = displayCatalogMedia.value.associateBy { it.type to it.id }
        val items = result.items.map { item ->
            known[item.type to item.id]?.let { item.copy(maturityRating = it.maturityRating, logoUrl = it.logoUrl,
                heroPosterUrl = it.heroPosterUrl) } ?: item
        }
        rawHomeCategoryState.value = result.copy(items = (items + local).distinctBy { it.type to it.id })
    }

    // Media Detail Selection
    private val _selectedMedia = MutableStateFlow<MediaItem?>(null)
    val selectedMedia: StateFlow<MediaItem?> = _selectedMedia.asStateFlow()

    // Continue Watching Options Selection
    private val _continueWatchingOptions = MutableStateFlow<Pair<MediaItem, WatchProgressEntity>?>(null)
    val continueWatchingOptions: StateFlow<Pair<MediaItem, WatchProgressEntity>?> = _continueWatchingOptions.asStateFlow()

    val viewing by lazy { com.example.viewing.ViewingCoordinator(getApplication(), "mobile", viewModelScope) }
    private var incomingViewingJob: Job? = null

    /** Remote targets pass the same metadata, profile and playback admission as a local Play. */
    fun openViewingTarget(incoming: com.example.viewing.IncomingViewing) {
        incomingViewingJob?.cancel()
        val uid = syncManager.getUserId(); val profile = _activeProfile.value.id
        incomingViewingJob = viewModelScope.launch {
            try {
                val target = incoming.target
                val media = trustedViewingMedia(target.kind, target.id)
                val episode = if (target.kind == "tv") {
                    val displaySeason = SeriesEpisodeOrder.displaySeason(target.id, target.season, target.episode)
                    loadSeasonEpisodes(media, displaySeason).firstOrNull { episodeCoordinates(it.id) == (target.season to target.episode) }
                        ?: throw java.io.IOException("This episode is unavailable")
                } else null
                if (uid != syncManager.getUserId() || profile != _activeProfile.value.id) return@launch
                playMedia(media, episode, initialPositionSeconds = (incoming.positionMs / 1000).toInt(), fromParty = incoming.party)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { showToast("This title couldn't open. Check your connection and try again from Watch together.") }
        }
    }

    fun openCollectionItem(item: com.example.collections.CollectionTitle) {
        incomingViewingJob?.cancel()
        val uid = syncManager.getUserId(); val profile = _activeProfile.value.id
        incomingViewingJob = viewModelScope.launch {
            try {
                val media = trustedViewingMedia(item.kind, item.id)
                if (uid == syncManager.getUserId() && profile == _activeProfile.value.id) openDetail(media)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { showToast("Couldn't load this title. Reconnect and try again.") }
        }
    }

    private suspend fun trustedViewingMedia(kind: String, id: String): MediaItem {
        val type = if (kind == "tv") MediaType.TV_SHOW else MediaType.MOVIE
        require(kind in setOf("tv", "movie") && id.matches(Regex("[1-9][0-9]{0,9}")))
        (_catalogMedia.value + watchlist.value + _searchResults.value).firstOrNull { it.id == id && it.type == type }?.let { return it }
        // Never trust an invite's title/rating to open a restricted profile's player.
        val result = kotlinx.coroutines.withTimeout(12_000L) {
            if (type == MediaType.MOVIE) {
                val d = TmdbClient.service.getMovieDetails(id.toInt(), TmdbClient.apiKey)
                require(d.id.toString() == id)
                MediaItem(id, d.title, type, d.overview.orEmpty(), d.tagline.orEmpty(), 0, "18+",
                    d.releaseDate?.take(4)?.toIntOrNull() ?: 0, "${d.runtime ?: 0} min", isOriginal = false,
                    genres = d.genres.map { it.name }, cast = d.credits?.cast.orEmpty().map { it.name }, director = "",
                    posterUrl = d.posterPath?.let { "https://image.tmdb.org/t/p/w342$it" },
                    backdropUrl = d.backdropPath?.let { "https://image.tmdb.org/t/p/w780$it" }, releaseDate = d.releaseDate)
            } else {
                val d = TmdbClient.service.getTvShowDetails(id.toInt(), TmdbClient.apiKey)
                require(d.id.toString() == id)
                MediaItem(id, d.name, type, d.overview.orEmpty(), d.tagline.orEmpty(), 0, "18+",
                    d.firstAirDate?.take(4)?.toIntOrNull() ?: 0, "${d.numberOfSeasons ?: 1} Seasons", isOriginal = false,
                    genres = d.genres.map { it.name }, cast = d.credits?.cast.orEmpty().map { it.name }, director = "",
                    posterUrl = d.posterPath?.let { "https://image.tmdb.org/t/p/w342$it" },
                    backdropUrl = d.backdropPath?.let { "https://image.tmdb.org/t/p/w780$it" },
                    totalSeasons = d.numberOfSeasons ?: 1, totalEpisodes = d.numberOfEpisodes ?: 0, releaseDate = d.firstAirDate)
            }
        }
        return result
    }

    fun sampleViewing(positionMs: Long, durationMs: Long, playing: Boolean, buffering: Boolean): com.example.viewing.PartyAdjustment {
        val state = _playerState.value
        val media = state.media
        if (media == null || state.sourceId == "Trailer" || state.isResolving || durationMs <= 0) return com.example.viewing.PartyAdjustment()
        val coordinates = episodeCoordinates(state.episode?.id)
        val target = com.example.viewing.ViewingTarget(if (media.type == MediaType.TV_SHOW) "tv" else "movie", media.id, media.title, coordinates.first, coordinates.second)
        val adjustment = viewing.sample(com.example.viewing.LocalViewingPlayback(target, positionMs.coerceAtLeast(0), durationMs, playing, buffering))
        if (viewing.isGuest && adjustment.playing != null) _playerState.update { it.copy(isPlaying = adjustment.playing) }
        return adjustment
    }

    // Player State
    private val _playerState = MutableStateFlow(PlayerState())
    private val ratingActionsMutex = Mutex()
    val playerState: StateFlow<PlayerState> = _playerState.asStateFlow()

    private val momentsRepository = SavedMomentsRepository.get(application)
    val savedMoments: StateFlow<List<SavedMoment>> = combine(
        syncManager.authenticatedUserId, _activeProfile
    ) { uid, profile -> uid to profile.id }
        .flatMapLatest { (uid, profileId) -> momentsRepository.observe(uid, profileId) }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var playerTickerJob: Job? = null

    // Search
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedSearchGenre = MutableStateFlow<String?>(null)
    val selectedSearchGenre: StateFlow<String?> = _selectedSearchGenre.asStateFlow()

    // Downloads management via NetflixDownloadManager
    val downloadManager: NetflixDownloadManager = NetflixDownloadManager.getInstance(application)

    val downloadTasks: StateFlow<Map<String, DownloadTaskInfo>> = combine(downloadManager.downloadTasks, _activeProfile) { tasks, profile ->
        tasks.filterValues { it.profileId == profile.id }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val downloadingProgress: StateFlow<Map<String, Float>> = combine(downloadManager.downloadingProgress, downloadTasks) { progress, tasks ->
        progress.filterKeys { it in tasks }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val pausedDownloadKeys: StateFlow<Set<String>> = combine(downloadManager.pausedDownloadKeys, downloadTasks) { paused, tasks ->
        paused.filter { it in tasks }.toSet()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    // Messages
    private val _toastEvent = MutableSharedFlow<String>()
    val toastEvent: SharedFlow<String> = _toastEvent.asSharedFlow()

    // Flow states from Room (Scoped per active profile)
    @OptIn(ExperimentalCoroutinesApi::class)
    val watchlist: StateFlow<List<MediaItem>> = _activeProfile
        .flatMapLatest { profile ->
            combine(repository.getWatchlistEntries(profile.id), _catalogMedia) { entries, catalog ->
                val byId = catalog.associateBy { it.id }
                entries.mapNotNull { byId[it.mediaId] ?: CatalogData.getById(it.mediaId) }
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val continueWatching: StateFlow<List<Pair<MediaItem, WatchProgressEntity>>> = _activeProfile
        .flatMapLatest { profile ->
            combine(repository.getAllProgress(profile.id), _catalogMedia, syncManager.continueWatchingMedia) { progress, catalog, cloudMedia ->
                val byId = catalog.associateBy { it.id }
                progress.groupBy { it.mediaId }.mapNotNull { (mediaId, entries) ->
                    val latest = entries.maxByOrNull { it.lastWatchedTimestamp } ?: return@mapNotNull null
                    if (latest.totalSeconds > 0 && latest.positionSeconds >= latest.totalSeconds * 0.95) {
                        return@mapNotNull null
                    }
                    val remoteMedia = cloudMedia[mediaId]
                    val media = byId[mediaId]?.takeIf { remoteMedia == null || it.type == remoteMedia.type } ?: remoteMedia ?: CatalogData.getById(mediaId)
                    if (media == null) null else Pair(media, latest)
                }.sortedByDescending { it.second.lastWatchedTimestamp }
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val allWatchProgress: StateFlow<List<WatchProgressEntity>> = _activeProfile
        .flatMapLatest { profile -> repository.getAllProgress(profile.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val downloads: StateFlow<List<DownloadEntity>> = _activeProfile
        .flatMapLatest { profile -> repository.getDownloads(profile.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val reminders: StateFlow<List<ReminderEntity>> = sharedReleaseReminders.keys.map { keys -> keys.map { ReminderEntity(mediaId=it) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val likedMedia: StateFlow<List<MediaItem>> = _activeProfile
        .flatMapLatest { profile -> repository.getLikedItems(profile.id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 2026 "Trailers You've Watched" Hub
    private val _watchedTrailers = MutableStateFlow<List<TrailerItem>>(emptyList())
    val watchedTrailers: StateFlow<List<TrailerItem>> = _watchedTrailers.asStateFlow()

    // 2026 Notifications Hub
    private val _notifications = MutableStateFlow<List<NotificationItem>>(emptyList())
    val notifications: StateFlow<List<NotificationItem>> = _notifications.asStateFlow()

    private val _showNotificationsSheet = MutableStateFlow(false)
    val showNotificationsSheet: StateFlow<Boolean> = _showNotificationsSheet.asStateFlow()

    // Settings Drawer / Sheet state
    private val _showSettingsDrawer = MutableStateFlow(false)
    val showSettingsDrawer: StateFlow<Boolean> = _showSettingsDrawer.asStateFlow()

    // Cast Dialog state
    private val _showCastDialog = MutableStateFlow(false)
    val showCastDialog: StateFlow<Boolean> = _showCastDialog.asStateFlow()

    private val _connectedCastDevice = MutableStateFlow<CastDevice?>(null)
    val connectedCastDevice: StateFlow<CastDevice?> = _connectedCastDevice.asStateFlow()

    val availableCastDevices = listOf(
        CastDevice("cast_1", "Living Room TV (4K UHD)", "Google TV • Living Room"),
        CastDevice("cast_2", "Bedroom OLED Screen", "Chromecast Ultra • Bedroom"),
        CastDevice("cast_3", "Family Den Shield TV", "Android TV • Downstairs")
    )

    private val prefs by lazy { application.getSharedPreferences("netflix_prefs", android.content.Context.MODE_PRIVATE) }

    // Preference settings
    private val _isSmartDownloadsEnabled = MutableStateFlow(prefs.getBoolean("pref_smart_downloads_enabled", true))
    val isSmartDownloadsEnabled: StateFlow<Boolean> = _isSmartDownloadsEnabled.asStateFlow()

    private val _allocatedStorageGb = MutableStateFlow(prefs.getFloat("pref_allocated_storage_gb", 3.0f))
    val allocatedStorageGb: StateFlow<Float> = _allocatedStorageGb.asStateFlow()
    private val _downloadsForYouEnabled = MutableStateFlow(prefs.getBoolean("pref_downloads_for_you", false))
    val downloadsForYouEnabled: StateFlow<Boolean> = _downloadsForYouEnabled.asStateFlow()
    private val _profileDownloadAllocations = MutableStateFlow<Map<String, Float>>(
        prefs.all.filterKeys { it.startsWith("profile_download_gb_") }.mapNotNull { (key, value) ->
            (value as? Float)?.let { key.removePrefix("profile_download_gb_") to it }
        }.toMap())
    val profileDownloadAllocations: StateFlow<Map<String, Float>> = _profileDownloadAllocations.asStateFlow()

    private val mobileSettings by lazy { MobileSettingsStore(prefs) }
    val playbackNetworkState = observePlaybackNetwork(application).stateIn(viewModelScope,
        SharingStarted.WhileSubscribed(5000), playbackNetwork(application))
    private val _isWifiOnlyEnabled = MutableStateFlow(mobileSettings.get(MobileSetting.WIFI_ONLY_DOWNLOADS))
    val isWifiOnlyEnabled: StateFlow<Boolean> = _isWifiOnlyEnabled.asStateFlow()

    private val _isHighQualityEnabled = MutableStateFlow(mobileSettings.get(MobileSetting.HIGH_QUALITY))
    val isHighQualityEnabled: StateFlow<Boolean> = _isHighQualityEnabled.asStateFlow()

    private val _isAutoPlayNextEnabled = MutableStateFlow(mobileSettings.get(MobileSetting.AUTOPLAY_NEXT))
    val isAutoPlayNextEnabled: StateFlow<Boolean> = _isAutoPlayNextEnabled.asStateFlow()

    private val _isAutoPlayPreviewsEnabled = MutableStateFlow(mobileSettings.get(MobileSetting.AUTOPLAY_PREVIEWS))
    val isAutoPlayPreviewsEnabled: StateFlow<Boolean> = _isAutoPlayPreviewsEnabled.asStateFlow()

    private val _platformsEnabled = MutableStateFlow(mobileSettings.get(MobileSetting.PLATFORMS))
    val platformsEnabled: StateFlow<Boolean> = _platformsEnabled.asStateFlow()
    fun setPlatformsEnabled(enabled: Boolean) {
        if (enabled && !_userSubscription.value.isPlatformsAllowed) {
            showToast("Platforms is included with Premium. Upgrade to customize the app's appearance.")
            openSubscriptionSheet(true)
            return
        }
        mobileSettings.setPlatformsEnabled(enabled, _selectedCategoryGenre.value)
        _platformsEnabled.value = enabled
    }

    private val _useGlassyTheme = MutableStateFlow(mobileSettings.get(MobileSetting.GLASSY_THEME))
    val useGlassyTheme: StateFlow<Boolean> = _useGlassyTheme.asStateFlow()
    fun setGlassyTheme(enabled: Boolean) {
        _useGlassyTheme.value = enabled
        mobileSettings.set(MobileSetting.GLASSY_THEME, enabled)
    }

    private val _isSpatialAudioEnabled = MutableStateFlow(mobileSettings.get(MobileSetting.SPATIAL_AUDIO))
    val isSpatialAudioEnabled: StateFlow<Boolean> = _isSpatialAudioEnabled.asStateFlow()

    private val _cellularDataOption = MutableStateFlow(mobileSettings.cellularDataMode.label)
    val cellularDataOption: StateFlow<String> = _cellularDataOption.asStateFlow()

    // Network diagnostic test state
    private val _diagnosticRunning = MutableStateFlow(false)
    val diagnosticRunning: StateFlow<Boolean> = _diagnosticRunning.asStateFlow()

    private val _diagnosticResult = MutableStateFlow<String?>(null)
    val diagnosticResult: StateFlow<String?> = _diagnosticResult.asStateFlow()

    // 2026 Dynamic Ambient Color for Bottom Nav
    private val _ambientColor = MutableStateFlow(Color.Black)
    val ambientColor: StateFlow<Color> = _ambientColor.asStateFlow()

    fun updateAmbientColor(color: Color) {
        _ambientColor.value = color
    }

    // 2026 Netflix Games Catalog state
    private val _games = MutableStateFlow<List<GameItem>>(CatalogData.gamesList)
    val games: StateFlow<List<GameItem>> = _games.asStateFlow()

    val displayGames: StateFlow<List<GameItem>> = combine(_games, _activeProfile) { list, profile ->
        if (profile.hasMaturityRestriction) {
            list.filter { it.isKidFriendly() }
        } else {
            list
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CatalogData.gamesList)

    // Filtered search results
    private val _searchResults = MutableStateFlow<List<MediaItem>>(emptyList())
    val searchResults: StateFlow<List<MediaItem>> = _searchResults.asStateFlow()

    private var searchJob: Job? = null
    private var searchGeneration = 0L
    private var searchOwnerProfile: String? = null
    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()
    private val _searchError = MutableStateFlow<String?>(null)
    val searchError: StateFlow<String?> = _searchError.asStateFlow()

    private var startupCacheJob: Job? = null

    init {
        setUserSubscription(_userSubscription.value)
        fetchTmdbCatalog()
        startLiveDiscovery()

        // Load Room DB profiles on startup for immediate offline availability
        startupCacheJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                ensureLocalAccountOwnership()
                val roomProfiles = repository.getAllProfilesList()
                if (roomProfiles.isNotEmpty()) {
                    val mapped = roomProfiles.map { it.toUserProfile() }
                    withContext(Dispatchers.Main) {
                        _profiles.value = mapped
                        if (mapped.none { it.id == _activeProfile.value.id }) {
                            _activeProfile.value = mapped.first()
                        }
                        saveProfilesLocally(mapped)
                        connectCloudDataForActiveProfile()
                    }
                } else {
                    withContext(Dispatchers.Main) { connectCloudDataForActiveProfile() }
                }
            } catch (e: Exception) {
                android.util.Log.e("NetflixViewModel", "Error loading Room profiles on startup: ${e.message}")
            }
        }

        viewModelScope.launch {
            startupCacheJob?.join()
            if (!syncManager.isAuthenticated()) return@launch
            syncManager.listenToProfiles { remoteProfiles ->
                if (remoteProfiles.isNotEmpty()) {
                    _profiles.value = remoteProfiles
                    if (_profiles.value.none { it.id == _activeProfile.value.id }) {
                        _activeProfile.value = _profiles.value.first()
                    }
                    saveProfilesLocally(remoteProfiles)
                    connectCloudDataForActiveProfile()
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            repository.insertProfiles(remoteProfiles.map { it.toEntity() })
                        } catch (e: Exception) {
                            android.util.Log.e("NetflixViewModel", "Error caching Firestore profiles to Room: ${e.message}")
                        }
                    }
                }
            }
        }

        retryStartup()
        viewModelScope.launch {
            startupCacheJob?.join()
            syncManager.confirmedEntrySubscription.collect { entry ->
                // Reconnection refreshes entry admission in the background. Publish its
                // verified tier without restarting splash or interrupting local files.
                if (entry != null && _isWarmupFinished.value) {
                    syncManager.withCurrentConfirmedEntry(entry, ::acceptSubscriptionUpdate)
                }
            }
        }
        viewModelScope.launch {
            syncManager.entryError.collect { failure ->
                if (failure != null) {
                    _startupError.value = failure
                    _isWarmupFinished.value = false
                    if (_playerState.value.sourceId != "Trailer") closePlayer()
                }
            }
        }

        viewModelScope.launch {
            combine(_catalogMedia, _activeProfile) { catalog, _ -> catalog }.collect {
                if (_searchQuery.value.isBlank() || searchOwnerProfile != _activeProfile.value.id) {
                    _searchResults.value = emptyList()
                    searchJob?.cancel()
                    performSearch()
                }
            }
        }

        viewModelScope.launch {
            downloadManager.toastEvents.collect { msg ->
                showToast(msg)
            }
        }
    }

    val currentUserEmail: StateFlow<String?> = syncManager.currentUserEmail
    val isAccountAuthenticated: StateFlow<Boolean> = syncManager.isAccountAuthenticated

    private fun connectCloudDataForActiveProfile() {
        _watchHistory.value = emptyList()
        if (!syncManager.isAuthenticated()) return
        val uid = syncManager.getUserId()
        val profileId = _activeProfile.value.id
        viewModelScope.launch {
            val saved = repository.reminders.first()
            if (syncManager.getUserId() != uid || _activeProfile.value.id != profileId) return@launch
            sharedReleaseReminders.select(profileId, saved.mapNotNull { reminder ->
                _catalogMedia.value.firstOrNull { it.id == reminder.mediaId }?.recommendationTitle()?.key
            }.toSet())
        }
        if (uid.isBlank() || profileId == "p_guest" || profileId == "p_temp") return

        viewModelScope.launch(Dispatchers.IO) {
            val key = "my_list_migrated_${uid}_${profileId}"
            val prefs = getProfilePrefs()
            if (!prefs.getBoolean(key, false) && syncManager.getUserId() == uid) {
                val localEntries = repository.getWatchlistEntriesOnce(profileId)
                if (syncManager.seedMyListIfCloudEmpty(profileId, localEntries) &&
                    syncManager.getUserId() == uid) {
                    prefs.edit().putBoolean(key, true).apply()
                }
            }
        }

        syncManager.listenToMyList(profileId) { changes ->
            viewModelScope.launch(Dispatchers.IO) {
                if (syncManager.getUserId() != uid || _activeProfile.value.id != profileId) return@launch
                changes.forEach { change ->
                    repository.applyRemoteMyListChange(
                        profileId, change.mediaId, change.isAdded, change.addedAt
                    )
                }
            }
        }
        syncManager.listenToContinueWatching(profileId) { updates, removedIds ->
            viewModelScope.launch(Dispatchers.IO) {
                if (syncManager.getUserId() != uid || _activeProfile.value.id != profileId) return@launch
                removedIds.forEach { repository.deleteLegacyRemoteProgress(profileId, it) }
                updates.forEach { repository.upsertRemoteProgressIfNewer(it) }
            }
        }
        syncManager.listenToWatchHistory(profileId) { items ->
            if (syncManager.getUserId() == uid && _activeProfile.value.id == profileId) {
                _watchHistory.value = items
            }
        }
    }

    /** Returns the Firebase UID of the signed-in user, or a stable fallback for guest users. */
    fun getCurrentUserId(): String = syncManager.getUserId()

    private val _showAuthScreen = MutableStateFlow(syncManager.currentUserEmail.value == null)
    val showAuthScreen: StateFlow<Boolean> = _showAuthScreen.asStateFlow()

    private var authenticationInProgress = false

    fun openAuthScreen(open: Boolean) {
        if (!open && authenticationInProgress) return
        _showAuthScreen.value = open
        if (!open && syncManager.currentUserEmail.value == null) {
            setGuestMode()
        }
    }

    fun browseAsGuest() {
        _showAuthScreen.value = false
        setGuestMode()
    }

    fun setGuestMode() {
        startupPreparationJob?.cancel()
        _startupError.value = null
        _isWarmupFinished.value = true
        subscribeAfterAuthentication = false
        sharedReleaseReminders.close()
        syncManager.signOutUser()
        accountResetJob = viewModelScope.launch(Dispatchers.IO) {
            repository.clearAccountData()
        }
        getProfilePrefs().edit().clear().putString("local_account_uid", "").apply()
        _watchHistory.value = emptyList()
        val guestSub = com.example.data.model.UserSubscription(
            status = "NONE",
            planId = "plan_guest",
            planName = "Guest",
            amount = 0,
            expiresAt = 0L
        )
        setUserSubscription(guestSub)
        saveStoredSubscription(guestSub)
        val guestProfile = UserProfile(
            id = "p_guest",
            name = "Guest",
            avatarType = com.example.data.model.AvatarType.CUSTOM,
            avatarUrl = com.example.data.model.AvatarUrls.urls[0]
        )
        _activeProfile.value = guestProfile
        _profiles.value = listOf(guestProfile)
        saveProfilesLocally(_profiles.value)
    }

    fun signInUser(email: String, pass: String, onSuccess: () -> Unit, onError: (String) -> Unit) =
        authenticateUser(email, pass, createAccount = false, onSuccess, onError)

    fun signUpUser(email: String, pass: String, onSuccess: () -> Unit, onError: (String) -> Unit) =
        authenticateUser(email, pass, createAccount = true, onSuccess, onError)

    private fun authenticateUser(
        email: String,
        pass: String,
        createAccount: Boolean,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        // UI calls are on the main thread. Acquire before launch so repeated taps cannot race.
        if (authenticationInProgress) {
            onError("A sign-in request is already running. Please wait.")
            return
        }
        authenticationInProgress = true
        viewModelScope.launch {
            try {
                startupCacheJob?.join()
                accountResetJob?.join()
                var authenticatedEmail: String? = null
                var failure: String? = null
                if (createAccount) {
                    syncManager.signUpWithEmail(email.trim(), pass,
                        onSuccess = { authenticatedEmail = it }, onError = { failure = it })
                } else {
                    syncManager.signInWithEmail(email.trim(), pass,
                        onSuccess = { authenticatedEmail = it }, onError = { failure = it })
                }
                val userEmail = authenticatedEmail
                if (userEmail == null) {
                    val message = failure ?: "Unable to authenticate. Please try again."
                    showToast(message)
                    onError(message)
                    return@launch
                }
                withContext(Dispatchers.IO) { ensureLocalAccountOwnership() }
                val confirmedSubscription = syncManager.prepareEntrySession()
                setUserSubscription(confirmedSubscription)
                saveStoredSubscription(confirmedSubscription)
                _startupError.value = null
                _isWarmupFinished.value = true
                if (createAccount) {
                    showToast("Welcome to NetflixPro! Account created.")
                    syncManager.listenToSubscription(::acceptSubscriptionUpdate)
                    val primary = createDefaultPrimaryProfile(userEmail)
                    _profiles.value = listOf(primary)
                    _activeProfile.value = primary
                    saveProfilesLocally(_profiles.value)
                    viewModelScope.launch(Dispatchers.IO) {
                        try {
                            repository.insertProfiles(_profiles.value.map { it.toEntity() })
                        } catch (e: Exception) {
                            android.util.Log.e("NetflixViewModel", "Error saving profiles to Room: ${e.message}")
                        }
                    }
                    syncManager.syncProfilesToCloud(_profiles.value, primary.id)
                    connectCloudDataForActiveProfile()
                    syncManager.listenToProfiles { remoteProfiles ->
                        if (remoteProfiles.isNotEmpty()) {
                            _profiles.value = remoteProfiles
                            if (_profiles.value.none { it.id == _activeProfile.value.id }) {
                                _activeProfile.value = _profiles.value.first()
                            }
                            saveProfilesLocally(remoteProfiles)
                            connectCloudDataForActiveProfile()
                            viewModelScope.launch(Dispatchers.IO) {
                                try {
                                    repository.insertProfiles(remoteProfiles.map { it.toEntity() })
                                } catch (e: Exception) {
                                    android.util.Log.e("NetflixViewModel", "Error saving profiles to Room: ${e.message}")
                                }
                            }
                        }
                    }
                    _showAuthScreen.value = false
                    openProfileWalkthrough(primary)
                } else {
                    showToast("Signed in as $userEmail")
                    syncManager.listenToSubscription(::acceptSubscriptionUpdate)
                    syncManager.listenToProfiles { remoteProfiles ->
                        if (remoteProfiles.isNotEmpty()) {
                            _profiles.value = remoteProfiles
                            if (_profiles.value.none { it.id == _activeProfile.value.id }) {
                                _activeProfile.value = _profiles.value.first()
                            }
                            saveProfilesLocally(remoteProfiles)
                            connectCloudDataForActiveProfile()
                            viewModelScope.launch(Dispatchers.IO) {
                                try {
                                    repository.insertProfiles(remoteProfiles.map { it.toEntity() })
                                } catch (e: Exception) {
                                    android.util.Log.e("NetflixViewModel", "Error saving profiles to Room: ${e.message}")
                                }
                            }
                        }
                    }
                    _showAuthScreen.value = false
                    _showProfilePicker.value = true
                }
                onSuccess()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("NetflixViewModel", "Account setup failed", error)
                val message = "Unable to finish account setup. Please try again."
                showToast(message)
                onError(message)
            } finally {
                authenticationInProgress = false
            }
        }
    }

    fun signOutUser() {
        startupPreparationJob?.cancel()
        _startupError.value = null
        _isWarmupFinished.value = true
        dismissDownloadMembershipPrompt()
        subscribeAfterAuthentication = false
        pendingSmartReplacement = null
        pendingSmartCurator = false
        downloadManager.setForegroundPlayback(false)
        profileWriteJob?.cancel()
        smartCuratorJob?.cancel()
        syncManager.signOutUser()
        _watchHistory.value = emptyList()
        accountResetJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                downloadManager.cancelAndJoinTransfers()
                profileWriteJob?.join()
                repository.clearAccountData()
            } catch (e: Exception) {
                android.util.Log.e("NetflixViewModel", "Account cache cleanup failed", e)
            }
        }
        getProfilePrefs().edit().clear().putString("local_account_uid", "").apply()
        getProfilePrefs().edit()
            .putString("user_plan_id", "plan_guest")
            .putString("user_plan_name", "Guest")
            .putString("user_plan_status", "NONE")
            .putLong("user_plan_expires_at", 0L)
            .apply()
        setUserSubscription(com.example.data.model.UserSubscription(
            status = "NONE",
            planId = "plan_guest",
            planName = "Guest",
            expiresAt = 0L
        ))
        _showProfileWalkthrough.value = false
        _editingProfile.value = null
        _profiles.value = emptyList()
        _activeProfile.value = UserProfile(id = "p_guest", name = "Guest", avatarType = com.example.data.model.AvatarType.CUSTOM, avatarUrl = com.example.data.model.AvatarUrls.urls[0])
        _showAuthScreen.value = true
        _showProfilePicker.value = false
        showToast("Signed out")
    }

    fun pairTvWithCode(
        code: String,
        onSuccess: (TvSessionData) -> Unit,
        onError: (String) -> Unit
    ) {
        val message = "Sign in with your account email and password on the TV to connect it."
        showToast(message)
        onError(message)
    }

    /** Legacy entry point for old QR links; direct TV sign-in is required. */
    fun pairTvSession(
        rawCode: String,
        onSuccess: (TvSessionData) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        pairTvWithCode(rawCode, onSuccess, onError)
    }

    fun unpairTv(sessionCode: String) {
        viewModelScope.launch {
            syncManager.unpairTv(sessionCode)
            showToast("TV removed from this phone. Sign out on the TV to disconnect it.")
        }
    }

    fun sendTvRemoteCommand(sessionCode: String, command: String) {
        showToast("TV remote control is unavailable. Use the TV remote instead.")
    }

    fun selectTab(tab: NavigationTab) {
        if (tab == NavigationTab.CLIPS && _userSubscription.value.isClipsAllowed && !hasVerifiedMembership()) {
            showToast("Connect to verify your membership before watching Clips.")
            return
        }
        if (tab == NavigationTab.CLIPS && !_userSubscription.value.isClipsAllowed) {
            if (_userSubscription.value.isGuest) {
                showToast("Sign in and upgrade to Premium to access Fast Laughs & Clips.")
                _showAuthScreen.value = true
            } else {
                showToast("Clips is exclusive to Premium plan. Upgrade to unlock.")
                _showSubscriptionSheet.value = true
            }
            return
        }
        _selectedTab.value = tab
    }

    fun setCategoryFilter(filter: CategoryFilter, genre: String? = null) {
        if (filter == CategoryFilter.GAMES && _userSubscription.value.isGamesAllowed && !hasVerifiedMembership()) {
            showToast("Connect to verify your membership before playing games.")
            return
        }
        if (filter == CategoryFilter.GAMES && !_userSubscription.value.isGamesAllowed) {
            if (_userSubscription.value.isGuest) {
                showToast("Sign in and subscribe to Standard or Premium to play NetflixPro Games.")
                _showAuthScreen.value = true
            } else {
                showToast("Games are included with Standard and Premium plans. Upgrade to play.")
                _showSubscriptionSheet.value = true
            }
            return
        }
        _categoryFilter.value = if (filter == CategoryFilter.ALL && genre != null) CategoryFilter.CATEGORIES else filter
        _selectedCategoryGenre.value = genre
        if (_userSubscription.value.isPlatformsAllowed) mobileSettings.selectPlatformCategory(genre)
    }

    fun openProfilePicker(show: Boolean) {
        if (show && !syncManager.isAuthenticated()) {
            showToast("Sign in to create and manage profiles.")
            _showAuthScreen.value = true
            return
        }
        _showProfilePicker.value = show
    }

    fun selectProfile(profile: UserProfile) {
        _activeProfile.value = profile
        _allocatedStorageGb.value = _profileDownloadAllocations.value[profile.id] ?: 0f
        _showProfilePicker.value = false
        finishSubscriptionNavigation()
        _transitioningProfile.value = profile
        syncManager.syncProfilesToCloud(_profiles.value, profile.id)
        connectCloudDataForActiveProfile()
        showToast("Switched to ${profile.name}'s profile")
        viewModelScope.launch {
            performSearch()
        }
    }

    fun clearTransitioningProfile() {
        _transitioningProfile.value = null
    }

    fun openEditProfile(profile: UserProfile? = null) {
        _profileSaveError.value = null
        if (!syncManager.isAuthenticated()) {
            showToast("Sign in to create or edit profiles.")
            _showAuthScreen.value = true
            return
        }
        if (profile == null) {
            if (_profiles.value.size >= _userSubscription.value.maxProfiles) {
                showToast("Profile limit reached (${_userSubscription.value.maxProfiles} profile(s) on ${_userSubscription.value.planName} Plan). Upgrade plan to add more.")
                _showSubscriptionSheet.value = true
                return
            }
            val newProfile = UserProfile(
                id = "p_${System.currentTimeMillis()}",
                name = "Profile ${_profiles.value.size + 1}",
                avatarType = com.example.data.model.AvatarType.CUSTOM,
                avatarUrl = com.example.data.model.AvatarUrls.urls.random()
            )
            _editingProfile.value = newProfile
        } else {
            _editingProfile.value = profile
        }
        _showEditProfileScreen.value = true
    }

    fun closeEditProfile() {
        _showEditProfileScreen.value = false
        _editingProfile.value = null
    }

    fun openProfileWalkthrough(profile: UserProfile? = null) {
        openEditProfile(profile)
        if (_editingProfile.value == null || !_showEditProfileScreen.value) return
        _showProfileWalkthrough.value = true
        _showEditProfileScreen.value = false
        _showProfilePicker.value = false
    }
    fun closeProfileWalkthrough() {
        if (_isSavingProfile.value) return
        _showProfileWalkthrough.value = false
        _editingProfile.value = null
        _showProfilePicker.value = true
    }

    fun openAvatarPicker() {
        _showAvatarPicker.value = true
    }

    fun closeAvatarPicker() {
        _showAvatarPicker.value = false
    }

    fun selectAvatarUrl(url: String) {
        _editingProfile.update { current ->
            current?.copy(avatarUrl = url, avatarType = com.example.data.model.AvatarType.CUSTOM)
        }
        _showAvatarPicker.value = false
    }

    fun saveProfile(updatedProfile: UserProfile) {
        if (_isSavingProfile.value || !syncManager.isAuthenticated()) return
        val name = updatedProfile.name.trim().filterNot { it.isISOControl() }.take(25)
        if (name.isBlank()) { _profileSaveError.value = "Enter a profile name."; return }
        val handle = updatedProfile.gameHandle?.trim()?.takeIf { it.isNotBlank() }
        if (handle != null && !handle.matches(Regex("[a-zA-Z0-9_]{3,16}"))) {
            _profileSaveError.value = "Game handles need 3–16 letters, numbers or underscores."; return
        }
        val safeProfile = updatedProfile.copy(name = name, gameHandle = handle,
            maxAge = updatedProfile.maxAge.coerceIn(7, if (updatedProfile.isKids) 12 else 18),
            pin = ProfilePin.hash(updatedProfile.pin))
        val isNew = _profiles.value.none { it.id == safeProfile.id }
        if (isNew && _profiles.value.size >= _userSubscription.value.maxProfiles) {
            _profileSaveError.value = "Your plan's profile limit has been reached."; return
        }
        val owner = syncManager.getUserId()
        _isSavingProfile.value = true; _profileSaveError.value = null
        profileWriteJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repository.insertProfile(safeProfile.toEntity()) }
                ensureActive()
                if (owner != syncManager.getUserId()) return@launch
                _profiles.update { list -> if (isNew) list + safeProfile else list.map { if (it.id == safeProfile.id) safeProfile else it } }
                if (_activeProfile.value.id == safeProfile.id || _profiles.value.size == 1) _activeProfile.value = safeProfile
                saveProfilesLocally(_profiles.value)
                syncManager.syncProfilesToCloud(_profiles.value, _activeProfile.value.id)
                if (_showProfileWalkthrough.value) {
                    _activeProfile.value = safeProfile
                    _showProfileWalkthrough.value = false
                    _showProfilePicker.value = false
                    finishSubscriptionNavigation()
                    connectCloudDataForActiveProfile()
                }
                _showEditProfileScreen.value = false; _editingProfile.value = null
                showToast("Saved ${safeProfile.name}'s profile")
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { _profileSaveError.value = "Couldn't save your profile. Try again." }
            finally { _isSavingProfile.value = false }
        }
    }

    fun deleteProfile(profileId: String) {
        if (_profiles.value.size <= 1) {
            showToast("Cannot delete the only profile")
            return
        }
        val target = _profiles.value.find { it.id == profileId } ?: return
        downloadManager.clearAllDownloads(profileId)
        _profiles.update { list -> list.filter { it.id != profileId } }
        if (_activeProfile.value.id == profileId) {
            _activeProfile.value = _profiles.value.first()
        }
        _showEditProfileScreen.value = false
        _editingProfile.value = null
        saveProfilesLocally(_profiles.value)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.deleteProfile(profileId)
            } catch (e: Exception) {
                android.util.Log.e("NetflixViewModel", "Error deleting profile from Room: ${e.message}")
            }
        }
        syncManager.deleteProfileFromCloud(profileId)
        syncManager.syncProfilesToCloud(_profiles.value, _activeProfile.value.id)
        showToast("Deleted ${target?.name ?: "profile"}")
    }

    private var detailJob: Job? = null
    private var seasonJob: Job? = null
    private var detailGeneration = 0L
    private var seasonGeneration = 0L
    private val seasonCache = object : java.util.LinkedHashMap<String, List<Episode>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Episode>>?) = size > 12
    }
    private val _detailLoadState = MutableStateFlow(DetailLoadState())
    val detailLoadState = _detailLoadState.asStateFlow()

    fun openDetail(media: MediaItem) {
        if (!titleAllowed(media)) return
        detailJob?.cancel()
        seasonJob?.cancel()
        detailGeneration++
        seasonGeneration++
        val latest = allWatchProgress.value.filter { it.mediaId == media.id }.maxByOrNull { it.lastWatchedTimestamp }
        val season = latest?.takeIf { it.canResume() }?.let { SeriesEpisodeOrder.displaySeason(media.id, it.season, it.episode) } ?: 1
        _detailLoadState.value = DetailLoadState(loading = true, season = season)
        _selectedMedia.value = media
        fetchMediaDetails(media)
        if (media.type == MediaType.TV_SHOW) fetchTvSeasonEpisodes(media, season)
    }

    fun retryMediaDetails() { _selectedMedia.value?.let(::fetchMediaDetails) }


    fun openHistoryDetail(item: CloudWatchHistoryItem) {
        val candidates = (_catalogMedia.value + CatalogData.allMedia)
            .filter { it.id == item.mediaId }
        val expectedType = when {
            item.type.equals("Series", ignoreCase = true) ||
                item.type.equals("TV_SHOW", ignoreCase = true) -> MediaType.TV_SHOW
            item.type.equals("Movie", ignoreCase = true) -> MediaType.MOVIE
            else -> null
        }
        val media = candidates.firstOrNull { expectedType == null || it.type == expectedType }
            ?: candidates.firstOrNull()
        if (media != null) openDetail(media)
        else showToast("This title is no longer available in the catalog.")
    }

    private fun resolveTmdbId(id: String): Int? {
        return id.toIntOrNull() ?: when (id) {
            "squid_game", "squid_game_s3" -> 93405
            "stranger_things", "stranger_things_5" -> 66732
            "cyberpunk_edgerunners" -> 105248
            "wednesday_s2" -> 119051
            "umthetho" -> 1182392
            "top_show_4" -> 91363
            "top_show_5" -> 202250
            "top_movie_2" -> 280180
            "top_movie_3" -> 1022789
            "knives_out_3" -> 1051891
            "frankenstein_del_toro" -> 1001835
            else -> null
        }
    }

    private suspend fun loadSeasonEpisodes(media: MediaItem, season: Int): List<Episode> {
        val key = "${media.type}:${media.id}:$season"
        seasonCache[key]?.let { return it }
        val id = resolveTmdbId(media.id) ?: error("Title metadata is unavailable")
        val details = kotlinx.coroutines.withTimeoutOrNull(12_000L) {
            TmdbClient.service.getTvSeasonDetails(id, SeriesEpisodeOrder.sourceSeason(media.id, season), TmdbClient.apiKey)
        } ?: throw java.io.IOException("Season lookup timed out")
        val episodes = details.episodes.filter { ep -> SeriesEpisodeOrder.contains(media.id, season, ep.episodeNumber) }.map { ep ->
            Episode("ep_${media.id}_S${SeriesEpisodeOrder.sourceSeason(media.id, season)}_${ep.episodeNumber}", ep.episodeNumber,
                ep.name.ifEmpty { "Episode ${ep.episodeNumber}" }, ep.runtime ?: 45,
                ep.overview.orEmpty(), ep.stillPath?.let { "https://image.tmdb.org/t/p/w500$it" })
        }.sortedBy { it.episodeNumber }
        if (episodes.isNotEmpty()) seasonCache[key] = episodes
        return episodes
    }

    fun fetchTvSeasonEpisodes(media: MediaItem, seasonNumber: Int) {
        if (_selectedMedia.value?.let { it.id == media.id && it.type == media.type } != true) return
        if (_detailLoadState.value.season == seasonNumber && _detailLoadState.value.seasonLoading) return
        seasonJob?.cancel()
        val generation = ++seasonGeneration
        _detailLoadState.update { it.copy(season = seasonNumber, seasonLoading = true, seasonError = null) }
        // Hide outgoing-season episodes immediately; a late response cannot replace the requested season.
        _selectedMedia.update { it?.copy(episodes = emptyList()) }
        seasonJob = viewModelScope.launch {
            try {
                val episodes = loadSeasonEpisodes(media, seasonNumber)
                ensureActive()
                if (generation != seasonGeneration) return@launch
                _selectedMedia.update { current ->
                    if (current?.id == media.id && current.type == media.type) current.copy(episodes = episodes) else current
                }
                if (episodes.isEmpty()) _detailLoadState.update { it.copy(seasonError = "No episodes are available for this season yet.") }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == seasonGeneration) _detailLoadState.update { it.copy(seasonError = "Episodes couldn't load. Check your connection and retry.") }
            } finally {
                if (generation == seasonGeneration) _detailLoadState.update { it.copy(seasonLoading = false) }
            }
        }
    }

    private fun fetchMediaDetails(media: MediaItem) {
        detailJob?.cancel()
        val generation = ++detailGeneration
        _detailLoadState.update { it.copy(loading = true, error = null) }
        detailJob = viewModelScope.launch {
            try {
                val apiKey = TmdbClient.apiKey
                val mediaIdInt = resolveTmdbId(media.id) ?: return@launch

                if (media.type == MediaType.MOVIE) {
                    val details = TmdbClient.service.getMovieDetails(mediaIdInt, apiKey)

                    val castNames = details.credits?.cast?.take(6)?.map { it.name } ?: emptyList()
                    val directorName = details.credits?.crew?.find { it.job == "Director" }?.name
                        ?: details.credits?.crew?.firstOrNull()?.name
                        ?: "Unknown Director"
                    val durationStr = details.runtime?.let {
                        val hours = it / 60
                        val mins = it % 60
                        if (hours > 0) "${hours}h ${mins}m" else "${mins}m"
                    } ?: media.durationOrSeasons

                    val logoPath = details.images?.logos?.firstOrNull { it.language == "en" }?.filePath
                        ?: details.images?.logos?.firstOrNull()?.filePath
                    val logoUrl = logoPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: media.logoUrl
                    val posterUrl = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: media.posterUrl
                    val backdropUrl = details.backdropPath?.let { "https://image.tmdb.org/t/p/w780$it" } ?: media.backdropUrl

                    val similarItems = details.similar?.results?.take(6)?.map { res ->
                        mapResultToMedia(res, MediaType.MOVIE)
                    } ?: emptyList()

                    _selectedMedia.update { current ->
                        if (generation == detailGeneration && current?.id == media.id && current.type == media.type) {
                            current.copy(
                                tagline = details.tagline?.ifBlank { null } ?: current.tagline,
                                cast = if (castNames.isNotEmpty()) castNames else current.cast,
                                castMembers = details.credits?.cast?.take(6)?.map { person ->
                                    com.example.data.model.CastMember(person.name, person.character,
                                        person.profilePath?.let { "https://image.tmdb.org/t/p/w185$it" })
                                } ?: current.castMembers,
                                director = directorName,
                                durationOrSeasons = durationStr,
                                description = details.overview?.ifBlank { null } ?: current.description,
                                logoUrl = logoUrl,
                                posterUrl = posterUrl,
                                backdropUrl = backdropUrl,
                                similarMedia = similarItems
                            )
                        } else current
                    }
                } else {
                    val details = TmdbClient.service.getTvShowDetails(mediaIdInt, apiKey)

                    val castNames = details.credits?.cast?.take(6)?.map { it.name } ?: emptyList()
                    val directorName = details.credits?.crew?.find { it.job == "Executive Producer" || it.job == "Director" }?.name
                        ?: details.credits?.crew?.firstOrNull()?.name
                        ?: "Unknown Creator"

                    val numSeasons = SeriesEpisodeOrder.seasons(media.id)?.size ?: details.numberOfSeasons ?: 1
                    val numEpisodes = if (SeriesEpisodeOrder.applies(media.id)) 170 else details.numberOfEpisodes ?: 0
                    val seasonsStr = "$numSeasons ${if (numSeasons == 1) "Season" else "Seasons"}" +
                        if (numEpisodes > 0) " ($numEpisodes Ep)" else ""

                    val logoPath = details.images?.logos?.firstOrNull { it.language == "en" }?.filePath
                        ?: details.images?.logos?.firstOrNull()?.filePath
                    val logoUrl = logoPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: media.logoUrl
                    val posterUrl = details.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: media.posterUrl
                    val backdropUrl = details.backdropPath?.let { "https://image.tmdb.org/t/p/w780$it" } ?: media.backdropUrl

                    val similarItems = details.similar?.results?.take(6)?.map { res ->
                        mapResultToMedia(res, MediaType.TV_SHOW)
                    } ?: emptyList()

                    _selectedMedia.update { current ->
                        if (generation == detailGeneration && current?.id == media.id && current.type == media.type) {
                            current.copy(
                                tagline = details.tagline?.ifBlank { null } ?: current.tagline,
                                cast = if (castNames.isNotEmpty()) castNames else current.cast,
                                castMembers = details.credits?.cast?.take(6)?.map { person ->
                                    com.example.data.model.CastMember(person.name, person.character,
                                        person.profilePath?.let { "https://image.tmdb.org/t/p/w185$it" })
                                } ?: current.castMembers,
                                director = directorName,
                                durationOrSeasons = seasonsStr,
                                totalSeasons = numSeasons,
                                totalEpisodes = numEpisodes,
                                description = details.overview?.ifBlank { null } ?: current.description,
                                logoUrl = logoUrl,
                                posterUrl = posterUrl,
                                backdropUrl = backdropUrl,
                                similarMedia = similarItems
                            )
                        } else current
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == detailGeneration) _detailLoadState.update { it.copy(error = "Some title information couldn't load. You can retry below.") }
            } finally {
                if (generation == detailGeneration) _detailLoadState.update { it.copy(loading = false) }
            }
        }
    }

    /** The current hero, including series/genre heroes beyond the old first-15 batch. */
    suspend fun ensureHeroArtwork(media: MediaItem) {
        val current = com.example.data.enrichHeroArtwork(listOf(
            _catalogMedia.value.firstOrNull { it.id == media.id && it.type == media.type } ?: media),
            heroArtworkUpdates.value).single()
        val checkedArtwork = heroArtworkUpdates.value.any { it.id == media.id && it.type == media.type }
        if ((!current.logoUrl.isNullOrBlank() && checkedArtwork) || !hasCatalogNetwork()) return
        val id = resolveTmdbId(media.id)?.takeIf { it > 0 } ?: return
        if (TmdbClient.apiKey.isBlank() || TmdbClient.apiKey == "PLACEHOLDER") return
        try {
            val artwork = heroArtwork.load(media.type, id) ?: return
            if (artwork.logoUrl == null && artwork.portraitUrl == null && current.logoUrl.isNullOrBlank()) return
            val updated = artwork.applyTo(current).copy(episodes = emptyList(), similarMedia = emptyList())
            heroArtworkUpdates.update { previous ->
                (previous.filterNot { it.id == media.id && it.type == media.type } + updated).takeLast(64)
            }
            _catalogMedia.update { latest -> latest.map { item ->
                if (item.id == media.id && item.type == media.type) artwork.applyTo(item) else item
            } }
            CatalogData.allMedia = _catalogMedia.value
            persistCatalog()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Artwork must never block catalog entry or playback. */ }
    }

    fun closeDetail() {
        detailGeneration++
        seasonGeneration++
        detailJob?.cancel()
        seasonJob?.cancel()
        _selectedMedia.value = null
    }

    fun openContinueWatchingOptions(media: MediaItem, progress: WatchProgressEntity) {
        _continueWatchingOptions.value = Pair(media, progress)
    }

    fun closeContinueWatchingOptions() {
        _continueWatchingOptions.value = null
    }

    fun removeFromContinueWatching(mediaId: String) {
        viewModelScope.launch {
            val profileId = _activeProfile.value.id
            repository.removeProgress(profileId, mediaId)
            val synced = if (syncManager.isAuthenticated()) {
                syncManager.removeContinueWatchingFromCloud(profileId, mediaId)
            } else true
            closeContinueWatchingOptions()
            showToast(if (synced) "Removed from Continue Watching" else "Removed locally; cloud sync failed")
        }
    }

    fun isMediaInWatchlist(mediaId: String): Boolean {
        return watchlist.value.any { it.id == mediaId }
    }

    fun toggleWatchlist(media: MediaItem) {
        if (!syncManager.isAuthenticated()) {
            showToast("Sign in to add titles to My List.")
            _showAuthScreen.value = true
            return
        }
        viewModelScope.launch {
            val profileId = _activeProfile.value.id
            val inList = repository.isInWatchlistOnce(profileId, media.id)
            repository.toggleWatchlist(profileId, media.id, inList)
            syncManager.syncMyListItem(profileId, media.id, !inList, System.currentTimeMillis())
            showToast(if (inList) "Removed from My List" else "Added to My List")
        }
    }

    fun toggleReminder(media: MediaItem) {
        if (_userSubscription.value.isGuest) {
            showToast("Sign in to set reminders for upcoming releases.")
            _showAuthScreen.value = true
            return
        }
        sharedReleaseReminders.toggle(media.recommendationTitle().key)
    }

    fun setRating(mediaId: String, rating: String) {
        if (_userSubscription.value.isGuest) {
            showToast("Sign in to rate titles and get personalized recommendations.")
            _showAuthScreen.value = true
            return
        }
        viewModelScope.launch {
            repository.setRating(_activeProfile.value.id, mediaId, rating)
            showToast(
                when (rating) {
                    "DOUBLE_LIKE" -> "Loved it! We'll recommend more like this."
                    "LIKE" -> "Liked! Feedback saved."
                    else -> "Not for you. We'll adjust your suggestions."
                }
            )
        }
    }

    fun toggleLike(mediaId: String) {
        if (_userSubscription.value.isGuest) { setRating(mediaId, "LIKE"); return }
        val uid = syncManager.authenticatedUserId.value ?: return
        val profileId = _activeProfile.value.id
        viewModelScope.launch {
            ratingActionsMutex.withLock {
                if (syncManager.authenticatedUserId.value != uid || _activeProfile.value.id != profileId) return@withLock
                val existing = repository.getRating(profileId, mediaId).firstOrNull()?.ratingType
                if (syncManager.authenticatedUserId.value != uid || _activeProfile.value.id != profileId) return@withLock
                if (existing == "LIKE" || existing == "DOUBLE_LIKE") repository.clearRating(profileId, mediaId)
                else repository.setRating(profileId, mediaId, "LIKE")
            }
        }
    }

    // Playback Controls
    private var resolveJob: Job? = null
    private var playbackRequestGeneration = 0L
    private val progressTracker = PlaybackProgressTracker()
    private var pendingSmartReplacement: (() -> Unit)? = null

    private fun titleAllowed(media: MediaItem): Boolean {
        val profile = _activeProfile.value
        if (profile.hasMaturityRestriction && !media.isKidSafe(profile.contentMaxAge)) {
            showToast("This title is not available for this profile.")
            return false
        }
        return true
    }

    private fun finishSmartReplacement() {
        val replacement = pendingSmartReplacement
        pendingSmartReplacement = null
        replacement?.invoke()
    }

    fun playMedia(media: MediaItem, episode: Episode? = null, offlineOnly: Boolean = false,
                  initialPositionSeconds: Int? = null, initialDurationSeconds: Int? = null, fromParty: Boolean = false) {
        if (viewing.isGuest && !fromParty) { showToast("Leave the party to choose another title."); return }
        val pending = _playerState.value
        if (resolveJob?.isActive == true && pending.media?.id == media.id &&
            (episode == null || pending.episode?.id == episode.id)) return
        if (!_isWarmupFinished.value) {
            showToast(_startupError.value ?: "Preparing your account. Please wait.")
            return
        }
        if (!offlineOnly && !com.example.discovery.ReleasePolicy.isPlayableDate(media.releaseDate)) {
            showToast("This title hasn't been released yet. Add a reminder in Coming Soon.")
            return
        }
        if (!titleAllowed(media)) return
        smartCuratorJob?.cancel() // A background availability probe must yield to an explicit Play tap.
        persistPlayerProgress(_playerState.value)
        progressTracker.reset()
        val requestGeneration = ++playbackRequestGeneration
        if (isMovieLocked(media)) {
            resolveJob?.cancel()
            if (syncManager.isOfflineLibraryEntry() && !syncManager.hasAdmittedEntrySession()) {
                showToast("Connect to verify the membership for these downloads. Your saved files are still on this device.")
                return
            }
            _membershipPrompt.value = media
            return
        }

        if (viewing.party.value?.isHost == true) viewing.clearPlayback()
        downloadManager.setForegroundPlayback(true)
        nextEpisodeJob?.cancel()
        val latestProgress = allWatchProgress.value.filter { it.mediaId == media.id }.maxByOrNull { it.lastWatchedTimestamp }
        val targetEpisode = initialPlaybackEpisode(media, episode, latestProgress)
        val totalSec = initialDurationSeconds?.takeIf { it > 0 }
            ?: targetEpisode?.durationMinutes?.times(60) ?: 7200

        _playerState.value = PlayerState(
            media = media,
            subtitleOffsetMs = subtitleTimingStore.get(syncManager.getUserId().orEmpty(), _activeProfile.value.id, subtitleTimingKey(media)),
            episode = targetEpisode,
            nextEpisode = targetEpisode?.let { nextLoadedEpisode(it, media.episodes) },
            nextEpisodeChecked = targetEpisode?.let { nextLoadedEpisode(it, media.episodes) != null } == true,
            audioLanguage = _activeProfile.value.audioLanguage,
            subtitleLanguage = _activeProfile.value.subtitleLanguage,
            audioTrack = _activeProfile.value.audioLanguage,
            subtitleTrack = _activeProfile.value.subtitleLanguage,
            nextEpisodeMedia = media,
            isPlaying = false,
            isResolving = true,
            currentPositionSec = initialPositionSeconds?.coerceAtLeast(0) ?: 0,
            durationSec = totalSec,
            playbackSpeed = 1.0f,
            showControls = true,
            isLocked = false,
            showSkipIntro = false
        )

        val downloadKey = if (episode != null) "${media.id}_${episode.id}" else if (media.type == MediaType.TV_SHOW && targetEpisode != null) "${media.id}_${targetEpisode.id}" else media.id
        val existingDownload = downloads.value.find { it.downloadKey == downloadKey && it.isComplete }

        resolveJob?.cancel()
        val playbackUid = syncManager.getUserId()
        resolveJob = viewModelScope.launch {
            if (syncManager.getUserId() != playbackUid || requestGeneration != playbackRequestGeneration) return@launch
            // Entry already confirmed membership/device and reserved this app session's screen.
            // Play, episode transitions and resolver retries use that local admission.
            val progressEntity = repository.getProgress(_activeProfile.value.id, media.id).firstOrNull()
            if (requestGeneration != playbackRequestGeneration) return@launch
            if (syncManager.getUserId() != playbackUid || isMovieLocked(media)) {
                _playerState.update { it.copy(isResolving = false, isPlaying = false, resolvedUrl = null,
                    resolveError = "Your membership changed. Choose a plan to continue.") }
                _membershipPrompt.value = media
                return@launch
            }
            if (progressEntity != null && initialPositionSeconds == null) {
                if (targetEpisode == null || episodeCoordinates(targetEpisode.id) ==
                    episodeCoordinates(progressEntity.episodeId, progressEntity.season, progressEntity.episode)) {
                    if (progressEntity.canResume() && progressEntity.positionSeconds > 10) {
                        _playerState.update { it.copy(currentPositionSec = progressEntity.positionSeconds) }
                    }
                }
            }

            // Real Offline Download Playback Check
            if (existingDownload != null) {
                val offlineCaptions = deserializeCaptions(existingDownload.captionsJson)
                if (!existingDownload.localFilePath.isNullOrEmpty()) {
                    val file = java.io.File(existingDownload.localFilePath)
                    if (file.exists() && file.length() > 0) {
                        showToast("Playing downloaded media offline...")
                        _playerState.update {
                            it.copy(
                                isResolving = false,
                                resolvedUrl = file.absolutePath,
                                resolveHeaders = emptyMap(),
                                sourceId = "Offline Download (${file.length() / (1024 * 1024)} MB)",
                                captions = offlineCaptions,
                                isPlaying = true
                            )
                        }
                        return@launch
                    }
                }

            }

            if (offlineOnly) {
                _playerState.update { it.copy(isResolving = false, isPlaying = false,
                    resolveError = "This download is missing from your device. Delete it in Downloads and download it again.") }
                return@launch
            }
            if (!syncManager.hasOnlineEntrySession()) {
                _playerState.update { it.copy(isResolving = false, isPlaying = false,
                    resolveError = "Connect to the internet to prepare streaming, then try again. Your saved downloads are available offline.") }
                return@launch
            }
            if (!MobilePlaybackPolicy.permitsStreaming(mobileSettings.cellularDataMode,
                    playbackNetwork(getApplication()).wifiOrEthernet)) {
                _playerState.update { it.copy(isResolving = false, isPlaying = false,
                    resolveError = "Connect to Wi-Fi or change Cellular Data in App Settings to play this title.") }
                return@launch
            }
            try {
                showToast("Loading video...")
                // A rapid tap sequence settles before contacting the playback provider.
                kotlinx.coroutines.delay(250L)
                val streamResult = kotlinx.coroutines.withTimeoutOrNull(35_000L) {
                    netMirrorResolver.resolvePlayback(media, targetEpisode)
                } ?: throw java.io.IOException("Playback took too long. Please try again.")
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (requestGeneration != playbackRequestGeneration) return@launch
                if (syncManager.getUserId() != playbackUid || isMovieLocked(media)) {
                    _playerState.update { it.copy(isResolving = false, isPlaying = false, resolvedUrl = null,
                        resolveError = "Your membership changed. Choose a plan to continue.") }
                        _membershipPrompt.value = media
                    return@launch
                }

                _playerState.update {
                    it.copy(
                        isResolving = false,
                        resolvedUrl = streamResult.url,
                        resolveHeaders = streamResult.headers,
                        sourceId = streamResult.sourceId,
                        captions = streamResult.captions,
                        isPlaying = true
                    )
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (requestGeneration != playbackRequestGeneration) return@launch
                if (syncManager.getUserId() != playbackUid || isMovieLocked(media)) {
                    _playerState.update { it.copy(isResolving = false, isPlaying = false, resolvedUrl = null,
                        resolveError = "Your membership changed. Choose a plan to continue.") }
                        _membershipPrompt.value = media
                    return@launch
                }
                _playerState.update {
                    it.copy(
                        isResolving = false,
                        resolveError = if (e is com.example.data.PlaybackRateLimitedException) {
                            val seconds = ((e.retryAfterMs ?: 60_000L) + 999L) / 1_000L
                            "Playback is busy. Please wait $seconds seconds before trying again."
                        } else "This title cannot be played. Try again later.",
                        resolvedUrl = null,
                        isPlaying = false
                    )
                }
            }
        }
    }

    fun evictFailedPlayback() {
        val state = _playerState.value
        val media = state.media ?: return
        if (state.sourceId?.startsWith("Offline") == true || state.sourceId == "Trailer") return
        netMirrorResolver.evictPlayback(media, state.episode)
    }

    fun updatePlayerProgress(currentSec: Int, totalDurationSec: Int) {
        val currentState = _playerState.value
        val showSkip = currentState.sourceId != "Trailer" &&
            currentState.introWindow?.let { currentSec in it.startSec until it.endSec } == true
        val dur = if (totalDurationSec > 0) totalDurationSec else _playerState.value.durationSec
        if (currentState.media?.type == MediaType.TV_SHOW && !isMovieLocked(currentState.media) &&
            currentState.sourceId != "Trailer" && dur > 60 && currentSec >= dur - 120) prepareNextEpisode()
        _playerState.update { it.copy(currentPositionSec = currentSec, durationSec = dur, showSkipIntro = showSkip) }

        val media = _playerState.value.media ?: return
        if (_playerState.value.sourceId != "Trailer" && qualifiedPlayback.sample(media.recommendationTitle().key, currentSec,
                _playerState.value.isPlaying, android.os.SystemClock.elapsedRealtime()))
            viewModelScope.launch(Dispatchers.IO) { communityDiscovery.record(media.recommendationTitle().key) }
        val ep = _playerState.value.episode
        val coordinates = episodeCoordinates(ep?.id)
        val isTrailer = _playerState.value.sourceId == "Trailer"
        val ownerUid = syncManager.getUserId()
        val ownerProfile = _activeProfile.value.id

        if (!isTrailer && syncManager.isAuthenticated() && progressTracker.shouldSave(currentSec)) {
            val eventTimestamp = com.example.data.ContinueWatchingEventPolicy.newTimestamp()
            viewModelScope.launch {
                if (syncManager.getUserId() != ownerUid || _activeProfile.value.id != ownerProfile) return@launch
                repository.saveProgress(
                    ownerProfile,
                    media.id,
                    currentSec,
                    dur,
                    ep?.id,
                    ep?.title,
                    season = coordinates.first,
                    episode = coordinates.second,
                    watchedAt = eventTimestamp
                )
                val progressEntity = WatchProgressEntity(
                    profileId = ownerProfile,
                    mediaId = media.id,
                    positionSeconds = currentSec,
                    totalSeconds = dur,
                    episodeId = ep?.id ?: "",
                    episodeTitle = ep?.title,
                    season = coordinates.first,
                    episode = coordinates.second,
                    lastWatchedTimestamp = eventTimestamp
                )
                if (syncManager.getUserId() != ownerUid) return@launch
                syncManager.syncWatchProgressToCloud(progressEntity, media)
            }
        }

        maybeStartSmartDownload(_playerState.value)
    }

    private fun maybeStartSmartDownload(state: PlayerState) {
        val media = state.media ?: return
        val episode = state.episode
        if (state.sourceId == "Trailer" || !_userSubscription.value.isActive || _userSubscription.value.maxDownloads <= 0 ||
            !smartDownloadCompletionReady(state)) return
        if (media.type == MediaType.MOVIE) {
            if (_downloadsForYouEnabled.value && progressTracker.claimSmartDownload()) runSmartDownloadCurator()
            return
        }
        if (episode == null || !state.nextEpisodeChecked || state.nextEpisodeLoading || state.nextEpisodeError != null) return
        if (state.nextEpisode == null) {
            if (_downloadsForYouEnabled.value && progressTracker.claimSmartDownload()) runSmartDownloadCurator()
            return
        }
        if (!_isSmartDownloadsEnabled.value || !_userSubscription.value.isSmartNextEpisodeAllowed || !progressTracker.claimSmartDownload()) return
        // Cross-season metadata is ready before replacing the watched download.
        val nextMedia = (state.nextEpisodeMedia ?: media).copy(episodes = listOf(episode) + listOfNotNull(state.nextEpisode))
        val ownerUid = syncManager.getUserId()
        val ownerProfile = _activeProfile.value.id
        val replacement = {
            if (syncManager.getUserId() == ownerUid && _activeProfile.value.id == ownerProfile && _userSubscription.value.isSmartNextEpisodeAllowed && _isSmartDownloadsEnabled.value) {
                downloadManager.handleEpisodeWatched(ownerProfile, nextMedia, episode, true,
                    true, _isHighQualityEnabled.value, _allocatedStorageGb.value,
                    emptyList(), _userSubscription.value.maxDownloads)
            }
        }
        // Do not resolve/download the next episode while the current stream or its
        // countdown is active. A transition keeps this pending until the player closes.
        pendingSmartReplacement = replacement
    }

    fun saveCurrentMoment() {
        val uid = syncManager.authenticatedUserId.value ?: run {
            showToast("Sign in to save moments to your profile."); return
        }
        val profileId = _activeProfile.value.id
        val state = _playerState.value
        val media = state.media ?: return
        if (state.sourceId == "Trailer" || state.isResolving || state.resolvedUrl == null ||
            state.currentPositionSec !in 0 until state.durationSec) return
        val coordinates = state.episode?.let { episode ->
            Regex("(?:_S|^s)(\\d+)(?:_e|_)(\\d+)$", RegexOption.IGNORE_CASE)
                .find(episode.id)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }
        }
        if (media.type == MediaType.TV_SHOW && coordinates == null) {
            showToast("This episode's details are not ready to save a moment."); return
        }
        val moment = SavedMoment(
            id = java.util.UUID.randomUUID().toString(), media = media,
            positionSeconds = state.currentPositionSec,
            durationSeconds = minOf(15, state.durationSec - state.currentPositionSec),
            createdAt = System.currentTimeMillis(), episodeId = state.episode?.id,
            episodeNumber = coordinates?.second, seasonNumber = coordinates?.first,
            episodeTitle = state.episode?.title, titleDurationSeconds = state.durationSec
        )
        viewModelScope.launch(Dispatchers.IO) {
            if (syncManager.authenticatedUserId.value != uid || _activeProfile.value.id != profileId) return@launch
            val saved = momentsRepository.save(uid, profileId, moment)
            withContext(Dispatchers.Main) {
                if (syncManager.authenticatedUserId.value == uid && _activeProfile.value.id == profileId) {
                    showToast(if (saved) "Moment saved in My Netflix." else "Couldn't save this moment. Check device storage.")
                }
            }
        }
    }

    fun playSavedMoment(moment: SavedMoment) {
        val uid = syncManager.authenticatedUserId.value ?: return
        val saved = momentsRepository.get(uid, _activeProfile.value.id).firstOrNull { it.id == moment.id } ?: return
        val media = _catalogMedia.value.firstOrNull { it.id == saved.media.id && it.type == saved.media.type }
            ?: saved.media
        val episode = if (media.type == MediaType.TV_SHOW) {
            media.episodes.firstOrNull { it.id == saved.episodeId } ?: Episode(
                id = saved.episodeId ?: return, episodeNumber = saved.episodeNumber ?: return,
                title = saved.episodeTitle.orEmpty(),
                durationMinutes = ((saved.titleDurationSeconds ?: 7_200) + 59) / 60,
                description = ""
            )
        } else null
        // Bookmarks supply a start position only; the normal local/online admission
        // and download selection below still decide whether this title can play.
        playMedia(media, episode, initialPositionSeconds = saved.positionSeconds,
            initialDurationSeconds = saved.titleDurationSeconds)
    }

    fun removeSavedMoment(moment: SavedMoment) {
        val uid = syncManager.authenticatedUserId.value ?: return
        val profileId = _activeProfile.value.id
        viewModelScope.launch(Dispatchers.IO) {
            if (syncManager.authenticatedUserId.value != uid || _activeProfile.value.id != profileId) return@launch
            val removed = momentsRepository.remove(uid, profileId, moment.id)
            if (!removed) withContext(Dispatchers.Main) { showToast("Couldn't remove this moment. Check device storage.") }
        }
    }

    fun togglePlayPause() {
        if (viewing.isGuest) { showToast("The party host controls playback."); return }
        val nextPlaying = !_playerState.value.isPlaying
        _playerState.update { it.copy(isPlaying = nextPlaying) }
    }

    fun seekTo(seconds: Int) {
        if (viewing.isGuest) return
        val state = _playerState.value
        val clamped = seconds.coerceIn(0, state.durationSec)
        val showSkip = state.sourceId != "Trailer" &&
            state.introWindow?.let { clamped in it.startSec until it.endSec } == true
        _playerState.update { it.copy(currentPositionSec = clamped, showSkipIntro = showSkip, hasEnded = false) }
    }

    fun skipForward10() {
        val state = _playerState.value
        seekTo(state.currentPositionSec + 10)
    }

    fun skipBackward10() {
        val state = _playerState.value
        seekTo(state.currentPositionSec - 10)
    }

    private val subtitleTimingStore by lazy { com.example.playback.SubtitleTimingStore(getApplication()) }
    private fun subtitleTimingKey(media: MediaItem) = "${media.type}:${media.id}"
    fun setSubtitleOffset(value: Int) {
        val media = _playerState.value.media ?: return
        val offset = com.example.playback.SubtitleTiming.clamp(value)
        subtitleTimingStore.put(syncManager.getUserId().orEmpty(), _activeProfile.value.id, subtitleTimingKey(media), offset)
        _playerState.update { it.copy(subtitleOffsetMs = offset) }
    }

    fun skipIntro() {
        val intro = _playerState.value.introWindow ?: return
        seekTo(intro.endSec)
        _playerState.update { it.copy(showSkipIntro = false) }
        showToast("Skipped Intro")
    }

    fun updateIntroWindow(window: IntroWindow?) {
        _playerState.update { it.copy(introWindow = window) }
    }

    fun setPlaybackSpeed(speed: Float) {
        if (viewing.party.value != null) { showToast("Party playback uses normal speed."); return }
        _playerState.update { it.copy(playbackSpeed = speed) }
        showToast("Speed set to ${speed}x")
    }

    fun setAudioTrack(track: String) {
        _playerState.update { it.copy(audioTrack = track, audioLanguage = track, showAudioSubtitleDialog = false) }
        showToast("Audio: $track")
    }

    fun setSubtitleTrack(track: String) {
        _playerState.update { it.copy(subtitleTrack = track, subtitleLanguage = track, showAudioSubtitleDialog = false) }
        showToast("Subtitles: $track")
    }

    fun toggleLock() {
        val isLocked = !_playerState.value.isLocked
        _playerState.update { it.copy(isLocked = isLocked, showControls = true) }
        showToast(if (isLocked) "Screen locked" else "Screen unlocked")
    }

    fun toggleControlsVisibility() {
        _playerState.update { it.copy(showControls = !it.showControls) }
    }

    fun showAudioSubtitleDialog(show: Boolean) {
        _playerState.update { it.copy(showAudioSubtitleDialog = show) }
    }

    fun showEpisodeDrawer(show: Boolean) {
        _playerState.update { it.copy(showEpisodeDrawer = show) }
    }

    private var nextEpisodeJob: Job? = null

    /** Metadata warming happens near the end, never on Home or before stream resolution. */
    fun prepareNextEpisode(retry: Boolean = false) {
        val state = _playerState.value
        val media = state.media ?: return
        val episode = state.episode ?: return
        if (state.sourceId == "Trailer" || state.isResolving || state.nextEpisode != null || nextEpisodeJob?.isActive == true) return
        if (!retry && (state.nextEpisodeError != null || state.nextEpisodeChecked)) return
        val generation = playbackRequestGeneration
        _playerState.update { it.copy(nextEpisodeLoading = true, nextEpisodeError = null) }
        nextEpisodeJob = viewModelScope.launch {
            try {
                val season = episodeCoordinates(episode.id).let { SeriesEpisodeOrder.displaySeason(media.id, it.first, it.second) }
                val loaded = media.episodes.takeIf { list -> list.any { it.id == episode.id } } ?: loadSeasonEpisodes(media, season)
                var targetMedia = media.copy(episodes = loaded)
                var next = nextLoadedEpisode(episode, loaded)
                if (next == null) {
                    if (loaded.any { episodeCoordinates(it.id).let { coordinates -> SeriesEpisodeOrder.displaySeason(media.id, coordinates.first, coordinates.second) } == season && it.episodeNumber > episode.episodeNumber }) {
                        throw java.io.IOException("Episode metadata is incomplete")
                    }
                    val id = resolveTmdbId(media.id) ?: error("Title metadata is unavailable")
                    val details = kotlinx.coroutines.withTimeoutOrNull(12_000L) { TmdbClient.service.getTvShowDetails(id, TmdbClient.apiKey) } ?: throw java.io.IOException("Series lookup timed out")
                    val seasons = SeriesEpisodeOrder.seasons(media.id)?.size ?: details.numberOfSeasons ?: media.totalSeasons
                    targetMedia = targetMedia.copy(totalSeasons = seasons)
                    if (season < seasons) {
                        val nextSeason = loadSeasonEpisodes(media, season + 1)
                        next = nextSeason.firstOrNull()
                        targetMedia = targetMedia.copy(episodes = nextSeason)
                    }
                }
                ensureActive()
                if (generation != playbackRequestGeneration) return@launch
                _playerState.update { it.copy(nextEpisode = next, nextEpisodeMedia = targetMedia.takeIf { next != null }, nextEpisodeLoading = false, nextEpisodeChecked = true) }
                maybeStartSmartDownload(_playerState.value)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (generation == playbackRequestGeneration) _playerState.update { it.copy(nextEpisodeLoading = false, nextEpisodeError = "Couldn't check the next episode. Retry or choose one from Episodes.") }
            }
        }
    }

    fun onContentPlaybackEnded() {
        val state = _playerState.value
        if (state.sourceId == "Trailer") return
        _playerState.update { it.copy(isPlaying = false, hasEnded = true, showControls = false) }
        persistPlayerProgress(_playerState.value)
        if (state.media?.type == MediaType.TV_SHOW) prepareNextEpisode()
        maybeStartSmartDownload(_playerState.value)
    }

    fun replayCurrent() {
        if (viewing.isGuest) return
        pendingSmartReplacement = null
        progressTracker.reset()
        _playerState.update { it.copy(currentPositionSec = 0, hasEnded = false, isPlaying = true, showControls = true) }
    }

    fun playNextEpisode() {
        if (viewing.isGuest) return
        val state = _playerState.value
        if (state.isResolving) return
        val next = state.nextEpisode
        val media = state.nextEpisodeMedia ?: state.media ?: return
        if (next != null) {
            val speed = state.playbackSpeed
            playMedia(media, next)
            _playerState.update { it.copy(playbackSpeed = speed, audioTrack = state.audioTrack, subtitleTrack = state.subtitleTrack, audioLanguage = state.audioLanguage, subtitleLanguage = state.subtitleLanguage) }
        } else prepareNextEpisode(retry = true)
    }

    fun closePlayer() {
        viewing.clearPlayback()
        nextEpisodeJob?.cancel()
        playbackRequestGeneration++
        resolveJob?.cancel()
        val current = _playerState.value
        persistPlayerProgress(current)
        _playerState.value = PlayerState(media = null)
        downloadManager.setForegroundPlayback(false)
        finishSmartReplacement()
        if (pendingSmartCurator) { pendingSmartCurator = false; runSmartDownloadCurator() }
    }

    private fun persistPlayerProgress(current: PlayerState) {
        val coordinates = episodeCoordinates(current.episode?.id)
        val ownerUid = syncManager.getUserId()
        val ownerProfile = _activeProfile.value.id
        if (current.media != null && current.sourceId != "Trailer" && current.currentPositionSec >= 0 && current.resolvedUrl != null && !current.isResolving && syncManager.isAuthenticated()) {
            val eventTimestamp = com.example.data.ContinueWatchingEventPolicy.newTimestamp()
            viewModelScope.launch {
                if (syncManager.getUserId() != ownerUid || _activeProfile.value.id != ownerProfile) return@launch
                repository.saveProgress(
                    ownerProfile,
                    current.media.id,
                    current.currentPositionSec,
                    current.durationSec,
                    current.episode?.id,
                    current.episode?.title,
                    season = coordinates.first,
                    episode = coordinates.second,
                    watchedAt = eventTimestamp
                )
                val progressEntity = WatchProgressEntity(
                    profileId = ownerProfile,
                    mediaId = current.media.id,
                    positionSeconds = current.currentPositionSec,
                    totalSeconds = current.durationSec,
                    episodeId = current.episode?.id ?: "",
                    episodeTitle = current.episode?.title,
                    season = coordinates.first,
                    episode = coordinates.second,
                    lastWatchedTimestamp = eventTimestamp
                )
                if (syncManager.getUserId() != ownerUid) return@launch
                syncManager.syncWatchProgressToCloud(progressEntity, current.media)
            }
        }
    }

    fun savePlayerProgress() = persistPlayerProgress(_playerState.value)

    override fun onCleared() {
        viewing.close()
        incomingViewingJob?.cancel()
        downloadManager.setForegroundPlayback(false)
        detailJob?.cancel()
        seasonJob?.cancel()
        nextEpisodeJob?.cancel()
        resolveJob?.cancel()
        syncManager.cleanup()
        super.onCleared()
        sharedReleaseReminders.close()
    }

    // Search Actions
    fun setSearchQuery(query: String) {
        _searchQuery.value = query.take(150)
        _isSearching.value = query.isNotBlank()
        _searchError.value = null
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (_searchQuery.value.isNotBlank()) delay(300)
            performSearch()
        }
    }

    fun setSearchGenre(genre: String?) {
        _selectedSearchGenre.value = if (_selectedSearchGenre.value == genre) null else genre
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            performSearch()
        }
    }

    private suspend fun performSearch() {
        val generation = ++searchGeneration
        val query = _searchQuery.value.trim()
        val genre = _selectedSearchGenre.value
        val profile = _activeProfile.value
        searchOwnerProfile = profile.id
        fun ownsRequest() = generation == searchGeneration && profile.id == _activeProfile.value.id &&
            query == _searchQuery.value.trim() && genre == _selectedSearchGenre.value
        _isSearching.value = query.isNotBlank(); _searchError.value = null
        try {
            if (query.isBlank()) {
                val list = _catalogMedia.value.filter { !profile.hasMaturityRestriction || it.isKidSafe(profile.contentMaxAge) }
                    .filter { genre == null || it.matchesGenre(genre) }
                if (ownsRequest()) _searchResults.value = list
                return
            }
            val apiKey = TmdbClient.apiKey
            if (!hasCatalogNetwork() || apiKey.isEmpty() || apiKey == "PLACEHOLDER") {
                if (ownsRequest()) { fallbackLocalSearch(query, genre); _searchError.value = "Showing saved titles. Connect for more results." }
                return
            }
            val response = kotlinx.coroutines.withTimeoutOrNull(12_000) { TmdbClient.service.searchMulti(apiKey, query) }
                ?: throw java.io.IOException("Search timed out")
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val list = response.results.mapNotNull { result ->
                when (result.mediaType) {
                    "movie" -> mapResultToMedia(result, MediaType.MOVIE)
                    "tv" -> mapResultToMedia(result, MediaType.TV_SHOW)
                    else -> null
                }
            }.filter { !profile.hasMaturityRestriction || it.isKidSafe(profile.contentMaxAge) }
                .filter { genre == null || it.matchesGenre(genre) }.distinctBy { it.type to it.id }
            if (ownsRequest()) _searchResults.value = list
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (ownsRequest()) { fallbackLocalSearch(query, genre); _searchError.value = "Search couldn't refresh. Showing saved matches." }
        } finally { if (ownsRequest()) _isSearching.value = false }
    }

    private fun fallbackLocalSearch(query: String, genre: String?) {
        val profile = _activeProfile.value
        var list = if (profile.hasMaturityRestriction) {
            _catalogMedia.value.filter { it.isKidSafe(profile.contentMaxAge) }
        } else {
            _catalogMedia.value
        }
        val q = query.lowercase()
        list = list.filter {
            it.title.lowercase().contains(q) ||
            it.description.lowercase().contains(q) ||
            it.genres.any { g -> g.lowercase().contains(q) } ||
            it.cast.any { c -> c.lowercase().contains(q) } ||
            it.director.lowercase().contains(q)
        }
        if (genre != null) {
            list = list.filter { it.matchesGenre(genre) }
        }
        _searchResults.value = list
    }

    // Downloads with real stream resolution and local file storage
    fun startDownload(media: MediaItem, episode: Episode? = null) {
        if (!syncManager.isAuthenticated() || !_userSubscription.value.isActive || _userSubscription.value.maxDownloads <= 0) {
            requestDownloadMembership()
            return
        }
        if (isMovieLocked(media)) {
            showToast("This title is outside your plan. Upgrade to download it.")
            requestDownloadMembership()
            return
        }
        val key = if (episode == null) media.id else "${media.id}_${episode.id}"
        if (downloads.value.any { it.downloadKey == key && it.isComplete }) {
            showToast("Already downloaded. Open Downloads to watch or delete this title.")
            return
        }
        if (key !in downloadTasks.value && downloads.value.size + downloadTasks.value.size >= _userSubscription.value.maxDownloads) {
            showToast("Download limit reached (${_userSubscription.value.maxDownloads} titles on ${_userSubscription.value.planName}). Upgrade plan to download more.")
            requestDownloadMembership()
            return
        }

        val epTitle = episode?.let(::episodeDownloadLabel)
        val itemTitle = if (epTitle != null) "${media.title} ($epTitle)" else media.title

        addNotification(
            NotificationItem(
                id = "notif_dl_start_${System.currentTimeMillis()}",
                title = "Download Started",
                message = "$itemTitle is downloading for offline viewing.",
                timestamp = "Just now",
                mediaId = media.id,
                isRead = false,
                iconType = NotificationIconType.DOWNLOAD
            )
        )

        downloadManager.startOrResumeDownload(
            profileId = _activeProfile.value.id,
            media = media,
            episode = episode,
            isWifiOnly = _isWifiOnlyEnabled.value,
            isHighQuality = _isHighQualityEnabled.value
        )
    }

    fun repairDownload(media: MediaItem, episode: Episode? = null) {
        if (!syncManager.isAuthenticated() || !_userSubscription.value.isActive || _userSubscription.value.maxDownloads <= 0) {
            requestDownloadMembership(); return
        }
        if (!titleAllowed(media) || isMovieLocked(media)) { showToast("This title is outside your current plan."); return }
        val key = if (episode == null) media.id else "${media.id}_${episode.id}"
        if (downloads.value.none { it.downloadKey == key && it.isComplete }) { showToast("Open Downloads and select a saved title to repair."); return }
        downloadManager.startOrResumeDownload(_activeProfile.value.id, media, episode,
            isWifiOnly = _isWifiOnlyEnabled.value, isHighQuality = _isHighQualityEnabled.value)
    }

    fun pauseDownload(key: String) {
        downloadManager.pauseDownload(key)
    }

    fun resumeDownload(key: String, media: MediaItem? = null, episode: Episode? = null) {
        if (!_userSubscription.value.isActive || _userSubscription.value.maxDownloads <= 0) {
            requestDownloadMembership()
            return
        }
        if (downloadManager.resumeSavedDownload(key, _activeProfile.value.id)) return
        val task = downloadTasks.value[key]
        val matchedMedia = media ?: task?.mediaId?.let { CatalogData.getById(it) }
            ?: CatalogData.allMedia.sortedByDescending { it.id.length }.firstOrNull { key == it.id || key.startsWith("${it.id}_") }
        if (matchedMedia == null) { showToast("This title's metadata is unavailable. Open its details to retry."); return }
        val episodeId = task?.episodeId ?: downloadEpisodeId(matchedMedia.id, key)
        val matchedEpisode = episode ?: episodeId?.let { id ->
            matchedMedia.episodes.find { it.id == id } ?: Episode(id, episodeCoordinates(id).second,
                task?.episodeTitle ?: "Episode ${episodeCoordinates(id).second}", 45, "")
        }
        startDownload(matchedMedia, matchedEpisode)
    }

    fun cancelDownload(key: String) {
        downloadManager.cancelDownload(key)
    }

    fun removeDownload(downloadKey: String) {
        downloadManager.deleteCompletedDownload(_activeProfile.value.id, downloadKey)
    }

    fun clearAllDownloads() {
        downloadManager.clearAllDownloads(_activeProfile.value.id)
    }

    fun updateAllocatedStorage(allocatedGb: Float) {
        _allocatedStorageGb.value = allocatedGb
        prefs.edit().putFloat("pref_allocated_storage_gb", allocatedGb).apply()
        showToast("Storage allocated for downloads: ${String.format(java.util.Locale.US, "%.1f", allocatedGb)} GB")
        setProfileDownloadAllocation(_activeProfile.value.id, allocatedGb)
        if (_downloadsForYouEnabled.value) runSmartDownloadCurator()
    }

    fun setupDownloadsForYouWithAllocation(allocatedGb: Float) {
        if (!_userSubscription.value.isDownloadsForYouAllowed) {
            showToast("Downloads for You is included with Premium."); _showSubscriptionSheet.value = true; return
        }
        _allocatedStorageGb.value = allocatedGb
        _downloadsForYouEnabled.value = true
        setProfileDownloadAllocation(_activeProfile.value.id, allocatedGb)
        prefs.edit()
            .putFloat("pref_allocated_storage_gb", allocatedGb)
            .putBoolean("pref_downloads_for_you", true)
            .apply()
        showToast("Downloads for You enabled (${String.format(java.util.Locale.US, "%.1f", allocatedGb)} GB allocated)")
        runSmartDownloadCurator()
    }

    fun setupDownloadsForYou() {
        setupDownloadsForYouWithAllocation(_allocatedStorageGb.value)
    }

    fun setProfileDownloadAllocation(profileId: String, gb: Float) {
        if (!gb.isFinite() || _profiles.value.none { it.id == profileId }) return
        val amount = gb.coerceIn(0f, 10f)
        _profileDownloadAllocations.update { it + (profileId to amount) }
        prefs.edit().putFloat("profile_download_gb_$profileId", amount).apply()
        if (profileId == _activeProfile.value.id) _allocatedStorageGb.value = amount
    }

    fun toggleDownloadsForYou(enabled: Boolean) {
        if (enabled && !_userSubscription.value.isDownloadsForYouAllowed) {
            showToast("Downloads for You is included with Premium."); _showSubscriptionSheet.value = true; return
        }
        _downloadsForYouEnabled.value = enabled
        prefs.edit().putBoolean("pref_downloads_for_you", enabled).apply()
        if (enabled) runSmartDownloadCurator() else smartCuratorJob?.cancel()
    }

    private var smartCuratorJob: Job? = null
    private var pendingSmartCurator = false
    fun runSmartDownloadCurator() {
        smartCuratorJob?.cancel()
        val subscription = _userSubscription.value
        if (!_downloadsForYouEnabled.value || !subscription.isDownloadsForYouAllowed) { pendingSmartCurator = false; return }
        if (_playerState.value.media != null) { pendingSmartCurator = true; return }
        pendingSmartCurator = false
        smartCuratorJob = viewModelScope.launch {
            val profile = _activeProfile.value
            val pool = if (profile.hasMaturityRestriction) {
                _catalogMedia.value.ifEmpty { CatalogData.allMedia }.filter { it.isKidSafe(profile.contentMaxAge) }
            } else {
                _catalogMedia.value.ifEmpty { CatalogData.allMedia }
            }

            val likedIds = likedMedia.value.map { it.id }.toSet()
            val watchlistIds = watchlist.value.map { it.id }.toSet()

            downloadManager.curateSmartDownloads(
                profileId = profile.id,
                allocatedGb = _profileDownloadAllocations.value[profile.id] ?: _allocatedStorageGb.value,
                isWifiOnly = true,
                isHighQuality = _isHighQualityEnabled.value,
                candidatePool = pool,
                userLikedIds = likedIds,
                watchlistIds = watchlistIds,
                maxDownloads = subscription.maxDownloads
            )
        }
    }

    // Downloads screen navigation state
    private val _showDownloadsScreen = MutableStateFlow(false)
    val showDownloadsScreen: StateFlow<Boolean> = _showDownloadsScreen.asStateFlow()
    private val _openSmartDownloadSettings = MutableStateFlow(false)
    val openSmartDownloadSettings: StateFlow<Boolean> = _openSmartDownloadSettings.asStateFlow()

    fun openDownloadsScreen(show: Boolean, smartSettings: Boolean = false) {
        _openSmartDownloadSettings.value = smartSettings
        _showDownloadsScreen.value = show
    }

    // TV Pairing Screen navigation state
    private val _showTvPairScreen = MutableStateFlow(false)
    val showTvPairScreen: StateFlow<Boolean> = _showTvPairScreen.asStateFlow()

    fun openTvPairScreen(show: Boolean) {
        if (show && !syncManager.isAuthenticated()) {
            showToast("Please sign in or create an account to pair with Android TV.")
            _showAuthScreen.value = true
            return
        }
        _showTvPairScreen.value = show
    }

    // 2026 My Netflix Actions
    fun openNotificationsSheet(show: Boolean) {
        _showNotificationsSheet.value = show
    }

    fun markNotificationAsRead(id: String) {
        _notifications.update { list ->
            list.map { if (it.id == id) it.copy(isRead = true) else it }
        }
    }

    fun markAllNotificationsAsRead() {
        _notifications.update { list ->
            list.map { it.copy(isRead = true) }
        }
        showToast("All notifications marked as read")
    }

    fun addNotification(item: NotificationItem) {
        _notifications.update { list ->
            listOf(item) + list
        }
    }

    private fun sendSystemDownloadNotification(
        title: String,
        message: String,
        notificationId: Int,
        isComplete: Boolean
    ) {
        try {
            val app = getApplication<Application>()
            val notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val channelId = "netflix_downloads_channel"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel(
                    channelId,
                    "Downloads",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "NetflixPro Download Notifications"
                }
                notificationManager.createNotificationChannel(channel)
            }

            val intent = Intent(app, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("open_downloads", true)
            }

            val pendingIntent = android.app.PendingIntent.getActivity(
                app,
                notificationId,
                intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )

            val notificationBuilder = androidx.core.app.NotificationCompat.Builder(app, channelId)
                .setSmallIcon(R.drawable.ic_netflix_download_custom)
                .setContentTitle(title)
                .setContentText(message)
                .setAutoCancel(true)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)

            if (!isComplete) {
                notificationBuilder.setProgress(100, 0, true)
            }

            notificationManager.notify(notificationId, notificationBuilder.build())
        } catch (e: Exception) {
            android.util.Log.e("NetflixVM", "Failed to send system notification: ${e.message}")
        }
    }

    fun removeNotification(id: String) {
        _notifications.update { list ->
            list.filter { it.id != id }
        }
        showToast("Notification removed")
    }

    fun openSettingsDrawer(show: Boolean) {
        _showSettingsDrawer.value = show
    }

    fun openCastDialog(show: Boolean) {
        if (show && _userSubscription.value.isGuest) {
            showToast("Sign in & subscribe to Basic or above to cast to TV.")
            _showAuthScreen.value = true
            return
        }
        if (show && !_userSubscription.value.isTvAllowed) {
            showToast("Casting to TV requires Basic plan or above. Upgrade to cast.")
            _showSubscriptionSheet.value = true
            return
        }
        _showCastDialog.value = show
    }

    fun connectCastDevice(device: CastDevice) {
        viewModelScope.launch {
            _showCastDialog.value = false
            showToast("Connecting to ${device.name}...")
            delay(800)
            _connectedCastDevice.value = device
            showToast("Connected to ${device.name}")
        }
    }

    fun disconnectCastDevice() {
        _connectedCastDevice.value = null
        showToast("Disconnected from TV")
    }

    fun toggleSmartDownloads(enabled: Boolean) {
        if (enabled && !_userSubscription.value.isSmartNextEpisodeAllowed) {
            showToast("Download Next Episode is included with Standard and Premium."); _showSubscriptionSheet.value = true; return
        }
        _isSmartDownloadsEnabled.value = enabled
        prefs.edit().putBoolean("pref_smart_downloads_enabled", enabled).apply()
        showToast("Smart Downloads ${if (enabled) "turned ON" else "turned OFF"}")
        // Next-episode replacement is triggered by completed playback, not by this toggle.
    }

    fun toggleWifiOnly(enabled: Boolean) {
        _isWifiOnlyEnabled.value = enabled
        mobileSettings.set(MobileSetting.WIFI_ONLY_DOWNLOADS, enabled)
        downloadManager.updateWifiOnlyPolicy(enabled)
        showToast("Wi-Fi Only ${if (enabled) "enabled" else "disabled"}")
    }

    fun toggleHighQuality(enabled: Boolean) {
        _isHighQualityEnabled.value = enabled
        mobileSettings.set(MobileSetting.HIGH_QUALITY, enabled)
        showToast("Video Quality set to ${if (enabled) "High" else "Standard"}")
    }

    fun toggleAutoPlayNext(enabled: Boolean) {
        _isAutoPlayNextEnabled.value = enabled
        mobileSettings.set(MobileSetting.AUTOPLAY_NEXT, enabled)
        updateActivePlaybackPreferences(next = enabled)
        showToast("Auto-play Next Episode ${if (enabled) "ON" else "OFF"}")
    }

    fun toggleAutoPlayPreviews(enabled: Boolean) {
        _isAutoPlayPreviewsEnabled.value = enabled
        mobileSettings.set(MobileSetting.AUTOPLAY_PREVIEWS, enabled)
        updateActivePlaybackPreferences(previews = enabled)
        showToast("Auto-play Previews ${if (enabled) "ON" else "OFF"}")
    }

    fun toggleSpatialAudio(enabled: Boolean) {
        _isSpatialAudioEnabled.value = enabled
        mobileSettings.set(MobileSetting.SPATIAL_AUDIO, enabled)
        showToast("Spatial Audio ${if (enabled) "Enabled" else "Disabled"}")
    }

    fun setCellularDataOption(option: String) {
        val mode = CellularDataMode.fromLabel(option)
        mobileSettings.cellularDataMode = mode
        _cellularDataOption.value = mode.label
        showToast("Cellular Data: ${mode.label}")
    }

    private var passwordResetPending = false
    fun requestPasswordReset() {
        if (passwordResetPending) return
        passwordResetPending = true
        syncManager.requestPasswordReset { success ->
            passwordResetPending = false
            showToast(if (success) "Password reset email sent to your account address."
                else "Couldn't send the reset email. Check your connection and try again.")
        }
    }

    private val playbackPreferenceWrites = kotlinx.coroutines.sync.Mutex()
    private fun updateActivePlaybackPreferences(next: Boolean? = null, previews: Boolean? = null) {
        val owner = syncManager.getUserId()
        val profile = _activeProfile.value.let { it.copy(autoplayNext = next ?: it.autoplayNext,
            autoplayPreviews = previews ?: it.autoplayPreviews) }
        _activeProfile.value = profile
        _profiles.update { list -> list.map { if (it.id == profile.id) profile else it } }
        saveProfilesLocally(_profiles.value)
        viewModelScope.launch {
            playbackPreferenceWrites.lock()
            try {
                if (owner != syncManager.getUserId()) return@launch
                val latest = _profiles.value.firstOrNull { it.id == profile.id } ?: return@launch
                kotlinx.coroutines.withContext(Dispatchers.IO) { repository.insertProfile(latest.toEntity()) }
                if (owner == syncManager.getUserId()) syncManager.syncProfilesToCloud(_profiles.value, _activeProfile.value.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { showToast("Playback preference saved locally. Profile sync couldn't finish.") }
            finally { playbackPreferenceWrites.unlock() }
        }
    }

    fun runDiagnosticTest() {
        if (_diagnosticRunning.value) return
        _diagnosticRunning.value = true
        viewModelScope.launch {
            _diagnosticResult.value = null
            try {
                _diagnosticResult.value = NetworkDiagnostic().run(playbackNetwork(getApplication()).online)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            finally { _diagnosticRunning.value = false }
        }
    }

    fun playTrailer(trailer: TrailerItem) {
        playTrailer(trailer.media, trailer.trailerTitle)
    }

    fun playTrailer(media: MediaItem, title: String) {
        if (viewing.isGuest) { showToast("Leave the party to watch a trailer."); return }
        viewing.clearPlayback()
        if (!titleAllowed(media)) return
        if (!MobilePlaybackPolicy.permitsStreaming(mobileSettings.cellularDataMode,
                playbackNetwork(getApplication()).wifiOrEthernet)) {
            showToast("Connect to Wi-Fi or change Cellular Data in App Settings to play trailers.")
            return
        }
        smartCuratorJob?.cancel()
        downloadManager.setForegroundPlayback(true)
        val durationSec = if (title.contains("teaser", ignoreCase = true)) 105 else 192
        _playerState.value = PlayerState(
            media = media.copy(title = title),
            episode = null,
            isPlaying = false,
            isResolving = true,
            sourceId = "Trailer",
            currentPositionSec = 0,
            durationSec = durationSec,
            playbackSpeed = 1.0f,
            showControls = true,
            isLocked = false,
            showSkipIntro = false
        )

        resolveJob?.cancel()
        resolveJob = viewModelScope.launch {
            try {
                val tmdbId = resolveTmdbId(media.id)?.toString() ?: media.id
                val type = if (media.type == MediaType.MOVIE) "movie" else "tv"
                showToast("Loading trailer...")

                val trailerStream = kotlinx.coroutines.suspendCancellableCoroutine<TrailerStream?> { continuation ->
                    val resolver = TrailerResolver(
                        context = getApplication(),
                        tmdbId = tmdbId,
                        mediaType = type,
                        callback = object : TrailerResolverCallback {
                            override fun onResolved(stream: TrailerStream) {
                                if (continuation.isActive) continuation.resume(stream)
                            }

                            override fun onError(error: String) {
                                if (continuation.isActive) continuation.resume(null)
                            }
                            override fun onExternalTrailer(url: String) {
                                if (continuation.isActive) continuation.resume(TrailerStream(url, "youtube"))
                            }
                        }
                    )
                    continuation.invokeOnCancellation { resolver.cancel() }
                    resolver.start()
                }
                if (trailerStream?.type == "youtube") {
                    val app = getApplication<Application>()
                    try {
                        app.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(trailerStream.url)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {
                        showToast("Install or enable YouTube to open this official trailer.")
                    }
                    closePlayer()
                } else if (trailerStream != null) {
                    _playerState.update { it.copy(isResolving = false, resolvedUrl = trailerStream.url,
                        resolveHeaders = trailerStream.headers, sourceId = "Trailer", isPlaying = true) }
                } else {
                    _playerState.update { it.copy(isResolving = false, resolveError = "Trailer not available for this title.", isPlaying = false) }
                    showToast("Trailer not available for this title.")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _playerState.update {
                    it.copy(
                        isResolving = false,
                        resolveError = e.message,
                        isPlaying = false
                    )
                }
                showToast("Unable to play trailer")
            }
        }
    }

    fun installGame(gameId: String) {
        if (_userSubscription.value.isGamesAllowed && !hasVerifiedMembership()) {
            showToast("Connect to verify your membership before playing games.")
            return
        }
        if (_userSubscription.value.isGuest) {
            showToast("Sign in and subscribe to Standard or Premium to play NetflixPro Games.")
            _showAuthScreen.value = true
            return
        }
        if (!_userSubscription.value.isGamesAllowed) {
            showToast("Games are included with Standard and Premium plans. Upgrade to play.")
            _showSubscriptionSheet.value = true
            return
        }
        viewModelScope.launch {
            val game = _games.value.find { it.id == gameId } ?: return@launch
            showToast("Downloading ${game.title}...")

            for (step in 1..10) {
                delay(180)
                _games.update { list ->
                    list.map {
                        if (it.id == gameId) it.copy(downloadProgress = step / 10f) else it
                    }
                }
            }

            _games.update { list ->
                list.map {
                    if (it.id == gameId) it.copy(isInstalled = true, downloadProgress = null) else it
                }
            }
            showToast("${game.title} is installed and ready to play!")
        }
    }

    fun launchGame(game: GameItem) {
        if (_userSubscription.value.isGamesAllowed && !hasVerifiedMembership()) {
            showToast("Connect to verify your membership before playing games.")
            return
        }
        if (_userSubscription.value.isGuest) {
            showToast("Sign in and subscribe to Standard or Premium to play NetflixPro Games.")
            _showAuthScreen.value = true
            return
        }
        if (!_userSubscription.value.isGamesAllowed) {
            showToast("Games are included with Standard and Premium plans. Upgrade to play.")
            _showSubscriptionSheet.value = true
            return
        }
        showToast("Launching ${game.title} • NetflixPro Games Engine")
    }

    fun showToast(message: String) {
        viewModelScope.launch {
            _toastEvent.emit(message)
        }
    }

    private fun serializeCaptions(captions: List<com.example.data.Caption>): String {
        val arr = org.json.JSONArray()
        for (caption in captions) {
            val obj = org.json.JSONObject()
            obj.put("url", caption.url)
            obj.put("language", caption.language)
            obj.put("type", caption.type)
            obj.put("languageCode", caption.languageCode)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun deserializeCaptions(jsonStr: String?): List<com.example.data.Caption> {
        if (jsonStr.isNullOrEmpty()) return emptyList()
        val list = mutableListOf<com.example.data.Caption>()
        try {
            val arr = org.json.JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    com.example.data.Caption(
                        url = obj.optString("url"),
                        language = obj.optString("language"),
                        type = obj.optString("type"),
                        languageCode = obj.optString("languageCode", "und")
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return list
    }
}
