package com.labteto.dshmobile.update

import com.labteto.dshmobile.connection.HostsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** The subset of a GitHub release this app reads. */
@Serializable
private data class GithubRelease(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    /** The release notes, in GitHub's Markdown. */
    val body: String? = null,
    val assets: List<GithubAsset> = emptyList(),
)

@Serializable
private data class GithubAsset(
    val name: String = "",
    @SerialName("browser_download_url") val downloadUrl: String = "",
    val size: Long = -1,
)

/** One file attached to a release, by the name GitHub lists it under; [size] is -1 when unknown. */
data class ReleaseAsset(val name: String, val url: String, val size: Long = -1)

/**
 * A release newer than the running build.
 *
 * [apk] and [checksums] are what the in-app download and "install via Termux" need, and are null
 * when the release carries no such files; the release page at [url] is always there. [notes] are
 * the release notes in Markdown, when the release has any.
 */
data class AvailableUpdate(
    val version: String,
    val url: String,
    val apk: ReleaseAsset? = null,
    val checksums: ReleaseAsset? = null,
    val notes: String? = null,
    val fallbackApk: ReleaseAsset? = null,
    val fallbackChecksums: ReleaseAsset? = null,
)

/** Release notes longer than this are cut, with a link to the release page for the rest. */
internal const val MAX_NOTES_CHARS = 6_000

/**
 * The APK to install and the checksum file to verify it with, out of a release's assets.
 *
 * The release workflow uploads `app-release.apk` and `SHA256SUMS.txt`; the APK is matched by
 * that name first and by extension second, so a renamed asset still installs. Only URLs [allowed]
 * accepts are considered: by default `https://` ones, because the URL is spliced into a shell
 * command in Termux; the in-app updater passes its [DownloadHostPolicy], which is stricter still.
 */
internal fun pickReleaseAssets(
    assets: List<ReleaseAsset>,
    allowed: (String) -> Boolean = { it.startsWith("https://") },
): Pair<ReleaseAsset?, ReleaseAsset?> {
    val safe = assets.filter { allowed(it.url) && it.name.isNotBlank() }
    val apk = safe.firstOrNull { it.name == "app-release.apk" }
        ?: safe.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
    val sums = safe.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
    return apk to sums
}

/** Release notes as the dialog shows them: trimmed, empty as null, and cut at [MAX_NOTES_CHARS]. */
internal fun trimNotes(body: String?): String? {
    val text = body?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (text.length > MAX_NOTES_CHARS) text.take(MAX_NOTES_CHARS).trimEnd() + "\n\n…" else text
}

/**
 * Is [candidate] a later version than [current]?
 *
 * Compares the numeric core only, so a `v` prefix and any `-rc1`/`-beta` suffix are ignored — which
 * also means a pre-release of a version already installed does not count as newer. Anything
 * unparseable in a component reads as 0 rather than throwing: a malformed tag should mean "no
 * update", never a crash on a screen the user did not ask for.
 *
 * A free function so the comparison can be tested without a network.
 */
internal fun isNewerVersion(candidate: String, current: String): Boolean {
    fun parts(value: String): List<Int> = value.trim()
        .removePrefix("v")
        .substringBefore('-')
        .substringBefore('+')
        .split('.')
        .map { it.trim().toIntOrNull() ?: 0 }

    val a = parts(candidate)
    val b = parts(current)
    if (a.all { it == 0 }) return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val left = a.getOrElse(i) { 0 }
        val right = b.getOrElse(i) { 0 }
        if (left != right) return left > right
    }
    return false
}

/**
 * Asks GitHub whether a newer release exists.
 *
 * This is the only request the app itself makes to anything other than the harness the user
 * pointed it at, which is why it is behind a setting and why it never blocks anything: a failure
 * — offline, rate limited, no releases yet — leaves [available] null and is not reported. A
 * release the user has already declined stays declined until a later one appears. (Installing
 * through Termux downloads the APK too, but that is Termux fetching a file the user just asked
 * for, not this app phoning anywhere.)
 */
@Singleton
class UpdateChecker @Inject constructor(
    private val client: OkHttpClient,
    private val hostsStore: HostsStore,
    private val feeds: UpdateFeedSource,
) {
    /** Tunable grace windows so unit tests can run deterministically in milliseconds. */
    internal var secondaryGraceMs: Long = DEFAULT_SECONDARY_GRACE_MS
    internal var upToDateGraceMs: Long = DEFAULT_UP_TO_DATE_GRACE_MS

    private val json = Json { ignoreUnknownKeys = true }
    private val checkClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(CHECK_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(CHECK_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(CHECK_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    private val _available = MutableStateFlow<AvailableUpdate?>(null)

    /** The update to offer, or null when there is none, none wanted, or none confirmed yet. */
    val available: StateFlow<AvailableUpdate?> = _available.asStateFlow()

    private val _latest = MutableStateFlow<AvailableUpdate?>(null)

    /**
     * The newest release known to be ahead of this build, whether or not the person declined it.
     * Settings shows it beside the version, so "Later" in the dialog never hides the way to update.
     */
    val latest: StateFlow<AvailableUpdate?> = _latest.asStateFlow()

    /** When the automatic check last ran, so a warm reopen can decide whether to run it again. */
    @Volatile
    private var lastAutoCheckAt = 0L

    /**
     * The automatic check: on start, and again when the app comes back to the foreground after
     * [AUTO_CHECK_INTERVAL_MS]. The old once-per-process latch meant a phone that keeps the app in
     * memory for days never asked again, which is why a release published after the last cold
     * start was never offered.
     */
    suspend fun checkOnce(currentVersion: String): AvailableUpdate? {
        val now = System.currentTimeMillis()
        if (now - lastAutoCheckAt < AUTO_CHECK_INTERVAL_MS) return null
        val settings = runCatching { hostsStore.settingsOnce() }.getOrNull() ?: return null
        if (!settings.updateCheckEnabled) return null
        // Stamped only once a check really runs, so switching the check on is honoured at the
        // next resume rather than up to six hours later.
        lastAutoCheckAt = now
        // A check that never reached any feed does not count: the next return to the app tries
        // again instead of waiting six hours.
        val outcome = check(currentVersion, ignoreDismissed = false, announceImmediately = false)
        if (outcome == CheckOutcome.Unreachable) lastAutoCheckAt = 0L
        return (outcome as? CheckOutcome.Available)?.update
    }

    /**
     * The manual check from Settings. Ignores the automatic-check switch (the user just asked) and
     * the dismissed version (asking again is withdrawing the dismissal), and updates [latest] so
     * Settings → About renders the release panel immediately without blocking on a download.
     */
    suspend fun checkNow(currentVersion: String): CheckOutcome =
        check(currentVersion, ignoreDismissed = true, announceImmediately = false)

    /**
     * The check the daily background job makes: like the automatic one, it respects a declined
     * release, does not touch the foreground rate limit, and keeps [available] quiet until
     * [InAppUpdater] finishes downloading and verifying the APK.
     */
    suspend fun checkInBackground(currentVersion: String): CheckOutcome =
        check(currentVersion, ignoreDismissed = false, announceImmediately = false)

    private data class FeedProbe(
        val index: Int,
        val feed: UpdateFeed,
        val release: GithubRelease?,
    )

    private suspend fun check(
        currentVersion: String,
        ignoreDismissed: Boolean,
        announceImmediately: Boolean,
    ): CheckOutcome {
        val candidates = feeds.candidates()
        if (candidates.isEmpty()) return CheckOutcome.Unreachable

        var anyReachable = false
        var bestUpToDate: String? = null
        var bestNewer: AvailableUpdate? = null
        var bestNewerIndex = Int.MAX_VALUE
        val newerByIndex = LinkedHashMap<Int, AvailableUpdate>()

        coroutineScope {
            val channel = Channel<FeedProbe>(capacity = candidates.size)
            val jobs = candidates.mapIndexed { idx, feed ->
                launch {
                    val release = fetchLatest(feed)
                    channel.trySend(FeedProbe(idx, feed, release))
                }
            }

            fun record(probe: FeedProbe) {
                val release = probe.release ?: return
                anyReachable = true
                val version = release.tagName.trim().removePrefix("v")
                if (version.isEmpty() || !isNewerVersion(version, currentVersion)) {
                    if (version.isNotEmpty() && (bestUpToDate == null || isNewerVersion(version, bestUpToDate!!))) {
                        bestUpToDate = version
                    }
                    return
                }
                val (apk, checksums) = pickReleaseAssets(
                    release.assets.map { ReleaseAsset(it.name, it.downloadUrl, it.size) },
                    allowed = { probe.feed.policy.allowsUrl(it) },
                )
                val pageUrl = release.htmlUrl.takeIf { it.startsWith("https://") || probe.feed.policy.allowsUrl(it) }
                    ?: probe.feed.releasesPageUrl
                val candidate = AvailableUpdate(version, pageUrl, apk, checksums, trimNotes(release.body))
                newerByIndex[probe.index] = candidate

                val current = bestNewer
                val replace = when {
                    current == null -> true
                    isNewerVersion(candidate.version, current.version) -> true
                    isNewerVersion(current.version, candidate.version) -> false
                    current.apk == null && candidate.apk != null -> true
                    current.apk != null && candidate.apk == null -> false
                    else -> probe.index < bestNewerIndex
                }
                if (replace) {
                    bestNewer = candidate
                    bestNewerIndex = probe.index
                }
            }

            var received = 0
            while (received < candidates.size) {
                val best = bestNewer
                val waitBudgetMs: Long? = when {
                    // Highest-priority feed already returned a newer release with an APK: return immediately!
                    best != null && best.apk != null && bestNewerIndex == 0 -> 0L
                    // A secondary feed returned a newer APK first: give primary only a short grace window.
                    best != null && best.apk != null -> secondaryGraceMs
                    // At least one feed already answered UpToDate: wait briefly for slower peer, then stop.
                    anyReachable -> upToDateGraceMs
                    else -> null
                }
                if (waitBudgetMs == 0L) break
                val probe = if (waitBudgetMs != null) {
                    withTimeoutOrNull(waitBudgetMs) { channel.receive() }
                } else {
                    channel.receive()
                } ?: break
                received++
                record(probe)
            }

            jobs.forEach { it.cancel() }
            channel.close()
        }

        val picked = bestNewer
        if (picked == null) {
            if (!anyReachable) return CheckOutcome.Unreachable
            _available.value = null
            _latest.value = null
            return CheckOutcome.UpToDate(bestUpToDate ?: currentVersion)
        }

        // Attach a fallback APK / checksum URL from the other source (observed or symmetric default)
        // so InAppUpdater can seamlessly switch sources mid-download if one host stalls.
        val update = attachFallback(picked, bestNewerIndex, newerByIndex, feeds.downloadPolicy())

        _latest.value = update
        if (!ignoreDismissed) {
            val dismissed = runCatching { hostsStore.settingsOnce().dismissedUpdate }.getOrNull()
            if (dismissed == update.version) return CheckOutcome.Dismissed(update.version)
        }
        if (announceImmediately) {
            _available.value = update
        }
        return CheckOutcome.Available(update)
    }

    private fun attachFallback(
        picked: AvailableUpdate,
        pickedIndex: Int,
        observed: Map<Int, AvailableUpdate>,
        policy: DownloadHostPolicy,
    ): AvailableUpdate {
        val peerObserved = observed.entries
            .firstOrNull { (idx, item) -> idx != pickedIndex && item.version == picked.version && item.apk != null }
            ?.value
        if (peerObserved != null) {
            return picked.copy(
                fallbackApk = peerObserved.apk?.takeIf { policy.allowsUrl(it.url) },
                fallbackChecksums = peerObserved.checksums?.takeIf { policy.allowsUrl(it.url) },
            )
        }
        val apk = picked.apk ?: return picked
        val tag = "v${picked.version.removePrefix("v")}"
        val mirrorBase = "https://${DownloadHostPolicy.MIRROR_HOST}/dsh-mobile/$tag"
        val githubBase = "https://github.com/${UpdateFeed.REPO}/releases/download/$tag"
        val altBase = when {
            apk.url.startsWith("https://${DownloadHostPolicy.MIRROR_HOST}/") -> githubBase
            apk.url.startsWith("https://github.com/") -> mirrorBase
            else -> return picked
        }
        val fallbackApkUrl = "$altBase/${apk.name}"
        val fallbackSumsUrl = "$altBase/SHA256SUMS.txt"
        return picked.copy(
            fallbackApk = ReleaseAsset(apk.name, fallbackApkUrl, apk.size).takeIf { policy.allowsUrl(it.url) },
            fallbackChecksums = ReleaseAsset("SHA256SUMS.txt", fallbackSumsUrl).takeIf { policy.allowsUrl(it.url) },
        )
    }

    /**
     * Offer [update] without asking GitHub: a download the updater found on disk after a restart,
     * still ahead of this build. A newer release found since wins.
     */
    fun offer(update: AvailableUpdate) {
        if (_latest.value?.let { isNewerVersion(it.version, update.version) } == true) return
        _latest.value = update
        _available.value = update
    }

    /** Stop offering [version]; a later release will still be offered. */
    suspend fun dismiss(version: String) {
        // [latest] keeps it: Settings still offers the update after "Later".
        _available.value = null
        runCatching { hostsStore.setDismissedUpdate(version) }
    }

    private suspend fun fetchLatest(feed: UpdateFeed): GithubRelease? = withContext(Dispatchers.IO) {
        if (!feed.policy.allowsUrl(feed.latestReleaseUrl)) return@withContext null
        val accept = if (feed.latestReleaseUrl.contains("api.github.com")) {
            "application/vnd.github+json"
        } else {
            "application/json"
        }
        val request = Request.Builder()
            .url(feed.latestReleaseUrl)
            .header("Accept", accept)
            .get()
            .build()
        val call = checkClient.newCall(request)
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val parsed = runCatching {
                        response.use { r ->
                            if (!r.isSuccessful) return@use null
                            val body = r.body?.string() ?: return@use null
                            json.decodeFromString(GithubRelease.serializer(), body)
                        }
                    }.getOrNull()
                    if (cont.isActive) cont.resume(parsed)
                }
            })
        }
    }

    /** What a check found. */
    sealed interface CheckOutcome {
        data class Available(val update: AvailableUpdate) : CheckOutcome
        data class UpToDate(val latest: String) : CheckOutcome
        data class Dismissed(val version: String) : CheckOutcome
        data object Unreachable : CheckOutcome
    }

    internal companion object {
        /** Six hours: often enough to notice a release the same day, rare enough to be free. */
        const val AUTO_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val CHECK_CONNECT_TIMEOUT_SEC = 4L
        private const val CHECK_READ_TIMEOUT_SEC = 5L
        private const val CHECK_CALL_TIMEOUT_SEC = 6L
        internal const val DEFAULT_SECONDARY_GRACE_MS = 800L
        internal const val DEFAULT_UP_TO_DATE_GRACE_MS = 1_500L
    }
}
