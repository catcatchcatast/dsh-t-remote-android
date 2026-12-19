package com.labteto.dshmobile.update

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which URLs the updater is willing to fetch.
 *
 * Checked on the first request and again on every redirect hop, so a release asset that bounces
 * from `github.com` to GitHub's download CDN is followed while a hop to anywhere else stops the
 * download before a single byte is read from it.
 */
fun interface DownloadHostPolicy {
    fun allows(url: HttpUrl): Boolean

    companion object {
        /**
         * GitHub itself and the hosts GitHub serves release downloads from. A release asset URL
         * answers with a redirect to a short-lived signed URL on one of the `githubusercontent.com`
         * hosts; which one has changed over the years, so the three GitHub has used are listed.
         * Nothing else, and only over HTTPS on the default port.
         */
        val GITHUB_HOSTS: Set<String> = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )

        /** Domestic static mirror hosting `latest.json`, `app-release.apk` and `SHA256SUMS.txt`. */
        const val MIRROR_HOST: String = "catcatchcatast.cn"

        val GitHub = DownloadHostPolicy { url ->
            url.isHttps && url.port == 443 && url.host in GITHUB_HOSTS &&
                url.username.isEmpty() && url.password.isEmpty()
        }

        val Mirror = DownloadHostPolicy { url ->
            url.isHttps && url.port == 443 && url.host == MIRROR_HOST &&
                url.username.isEmpty() && url.password.isEmpty()
        }

        /** Combined policy allowing verified HTTPS downloads from either the domestic mirror or GitHub. */
        val Default = DownloadHostPolicy { url ->
            Mirror.allows(url) || GitHub.allows(url)
        }
    }
}

/** [DownloadHostPolicy.allows] for a URL that may not parse; anything unparseable is refused. */
fun DownloadHostPolicy.allowsUrl(url: String): Boolean = url.toHttpUrlOrNull()?.let(::allows) ?: false

/** Where the app asks for the latest release, and which hosts it may download that release from. */
data class UpdateFeed(
    val latestReleaseUrl: String,
    val releasesPageUrl: String,
    val policy: DownloadHostPolicy,
) {
    companion object {
        const val REPO = "catcatchcatast/dsh-t-remote-android"

        val Mirror = UpdateFeed(
            latestReleaseUrl = "https://${DownloadHostPolicy.MIRROR_HOST}/dsh-mobile/latest.json",
            releasesPageUrl = "https://gitee.com/$REPO/releases",
            policy = DownloadHostPolicy.Mirror,
        )

        val GitHub = UpdateFeed(
            latestReleaseUrl = "https://api.github.com/repos/$REPO/releases/latest",
            releasesPageUrl = "https://github.com/$REPO/releases/latest",
            policy = DownloadHostPolicy.GitHub,
        )

        /** Domestic mirror first for fast China connectivity; GitHub as automatic fallback. */
        val DefaultCandidates: List<UpdateFeed> = listOf(Mirror, GitHub)
    }
}

/** The feed to use right now. An interface so the checker can be driven by a fake in tests. */
fun interface UpdateFeedSource {
    fun current(): UpdateFeed

    /** Ordered list of feeds to try during update checks. */
    fun candidates(): List<UpdateFeed> = listOf(current())

    /** Host allowlist applied when downloading an APK or its checksums from any candidate feed. */
    fun downloadPolicy(): DownloadHostPolicy = current().policy

    /** True when a debug build explicitly pointed the updater at a local test feed. */
    fun isOverridden(): Boolean = false
}

/**
 * Domestic mirror (`catcatchcatast.cn`) with automatic fallback to GitHub, unless a debug build
 * was pointed at a local test feed.
 *
 * `UpdateFeedOverride` has two implementations: the one in `src/debug` reads a file a developer
 * puts in the app's private storage (see its documentation), and the one in `src/release` always
 * answers null, so a release build can only fetch updates from the built-in mirror or GitHub.
 */
@Singleton
class DefaultUpdateFeedSource @Inject constructor(
    @ApplicationContext private val context: Context,
) : UpdateFeedSource {
    override fun current(): UpdateFeed = UpdateFeedOverride.read(context) ?: UpdateFeed.Mirror

    override fun candidates(): List<UpdateFeed> =
        UpdateFeedOverride.read(context)?.let(::listOf) ?: UpdateFeed.DefaultCandidates

    override fun downloadPolicy(): DownloadHostPolicy =
        UpdateFeedOverride.read(context)?.policy ?: DownloadHostPolicy.Default

    override fun isOverridden(): Boolean = UpdateFeedOverride.read(context) != null
}
