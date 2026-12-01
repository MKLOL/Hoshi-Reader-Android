package moe.antimony.hoshi.features.update

/**
 * Compile-time configuration for the GitHub-release auto-updater.
 *
 * This fork enables release checks. The user controls automatic downloads in Reader settings.
 */
internal object UpdateConfig {
    /**
     * Master switch for the auto-updater. `false` = offline (dormant, no network calls);
     * `true` = the original GitHub-release check / download / install-prompt path runs.
     *
     * Fork owners flip this here, rebuild, and ship.
     */
    const val AUTO_UPDATE_ENABLED: Boolean = true

    /**
     * The GitHub `<owner>/<repo>` whose releases the updater polls. Change these to point
     * at your fork's releases. The repo must publish releases with a `.apk` asset, matching
     * upstream's release layout (see [GitHubReleaseUpdateRepository] for the parser).
     */
    const val GITHUB_OWNER: String = "MKLOL"
    const val GITHUB_REPO: String = "Hoshi-Reader-Android"

    /** Human-facing repository URL used by the About screen's "Source" link. */
    const val REPO_URL: String = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO"

    /** Always opens the newest release, including when API checks or downloads are unavailable. */
    const val LATEST_RELEASE_URL: String = "$REPO_URL/releases/latest"

    /** GitHub Releases API endpoint for the latest release of [GITHUB_OWNER]/[GITHUB_REPO]. */
    const val LATEST_RELEASE_API_URL: String =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
}
