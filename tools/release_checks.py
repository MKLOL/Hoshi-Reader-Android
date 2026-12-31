"""Fail-closed readers for the test reports used by every release path."""
from __future__ import annotations

from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

PREFIX = "moe.antimony.hoshi."
REQUIRED_JVM_CLASSES = {
    PREFIX + name for name in (
        "features.report.BugReportTest",
        "features.sync.integration.RealServerKvClientTest",
        "features.sync.integration.RealServerResumeIntegrationTest",
        "features.sync.integration.SyncIntegrationTest",
        "features.sync.integration.SyncReleaseRegressionTest",
        "features.sync.integration.SyncReleasePerformanceTest",
        "features.sync.integration.CrossDeviceReadingHistoryTest",
        "features.sync.integration.MangaPaceSyncIntegrationTest",
        "features.mangareader.MangaReadingPaceTest",
        "features.sync.http.HttpSyncStatisticsLaneTest",
        "epub.StatisticsHistoryTest",
        "features.sync.http.HttpSyncBatchExchangeTest",
        "features.sync.http.HttpSyncDownloadTest",
        "features.sync.http.HttpSyncDeletionRaceTest",
        "features.bookshelf.BookshelfViewModelTest",
        "features.sync.v3.V3LocalTranslationHashTest",
        "features.sync.http.MangaUpdatesTest",
        "features.sync.http.HttpEpubSyncInteropTest",
        "features.sync.http.HttpSyncFullCycleRunnerTest",
        "features.sync.http.HttpSyncManualSyncTest",
        "features.sync.http.HttpSyncTransferProgressTest",
        "features.sync.http.HttpSyncMetadataIndexTest",
        "features.sync.http.HttpSyncStatisticsConcurrencyTest",
        "features.sync.http.HttpSyncStatisticsValidationCacheTest",
        "features.sync.http.HttpSyncSettingsRepositoryTest",
        "features.sync.http.LiveSyncTestConfigurationTest",
        "features.statistics.StreakHistoryTest",
        "features.statistics.SyncedReadingTrendsTest",
        "features.backup.HoshiBackupRepositoryTest",
        "features.bookshelf.BookTranslationAvailabilityTest",
        "features.storage.StorageCleanupRepositoryTest",
        "features.anki.AnkiConnectBackendTest",
        "navigation.ReaderRoutePayloadStabilityTest",
        "storage.AtomicSidecarTest",
        "features.update.AppEditionTest",
        "features.update.GitHubRedirectTest",
        "features.web.WebAddressTest",
        "features.web.WebLibraryTest",
        "features.web.WebReaderTest",
        "features.video.VideoBarDetectionTest",
        "features.video.VideoBookSyncTest",
        "features.video.VideoSeriesTest",
        "features.video.VideoCaptionTextTest",
        "features.video.VideoPlaybackTest",
        "features.video.VideoProgressSyncTest",
        "features.video.VideoRepositoryTest",
        "features.video.VideoSubtitlesTest",
        "features.sync.integration.LibraryProtectionIntegrationTest",
        "features.sync.integration.LargeArchiveIntegrationTest",
        "features.sync.integration.DamagedAndDuplicateBooksIntegrationTest",
        "features.sync.integration.RateLimitIntegrationTest",
        "features.sync.integration.WebArticleSyncTest",
        "features.sync.integration.ShelfFollowsSyncTest",
        "features.backup.BackupIntegrityTest",
        "features.backup.BackupDocumentTest",
        "epub.BookRepositoryDataSourceTest",
        "dictionary.DictionaryRepositoryTest",
        "network.HttpEndpointsTest",
        "features.dictionary.LookupPopupHtmlTest",
        "features.web.WebSessionTest",
        "features.web.WebArchiveTest",
        "features.video.VideoDownloadsTest",
        "features.video.VideoHandoffTest",
        "features.video.VideoProgressRecordsTest",
        "features.video.VideoEntryTest",
        "features.video.VideoCheckpointsTest",
        "features.video.VideoPlaybackSessionTest",
        "features.video.VideoAudioTest",
        "features.video.VideoPictureTest",
        "features.video.SharedVideoCasesTest",
    )
}
# These are optional tests of an external deployment, not the mandatory local simulator.
OPTIONAL_LIVE_TESTS = {
    "freshDeviceDownloadsBookBookmarkChatAndAiSettings",
    "putGetListDeleteRoundTripsAgainstLiveServer",
    "missingKeyReturnsNullNotException",
    "multipartPutFileRoundTripsAgainstLiveServer",
    "payloadCodecRoundTripsAgainstLiveServer",
    "wrongTokenReturnsHttpSyncException",
}
ANDROID_CLASSES = tuple(PREFIX + name for name in (
    "data.dictionary.DictionaryRankingParityTest",
    "features.bookshelf.BookPretranslationBadgeTest",
    "features.bookshelf.MainShellAdaptiveUiTest",
    "features.podcasts.PodcastConnectionInstrumentedTest",
    "features.report.BugReportInstrumentedTest",
    "features.report.ScreenshotReportIntentTest",
    "navigation.AppShellVideoRequestTest",
    "features.sync.v3.StubKvServerTest",
    "features.sync.v3.V3SyncIntegrationTest",
    "features.sync.v3.V3SyncFailureModeTest",
    "features.sync.v3.V3SyncRaceIntegrationTest",
    "features.sync.v3.V3SyncLargeLibraryTest",
    "features.sync.v3.EpubHttpSyncE2ETest",
    "features.sync.http.HttpSyncPayloadArchiveInstrumentedTest",
    "features.sync.http.HttpSyncBookshelfButtonInstrumentedTest",
    "features.sync.http.MangaPackReportInstrumentedTest",
    "features.sync.http.HttpSyncDownloadInstrumentedTest",
    "features.sync.http.HttpSyncSleepTransferTest",
    "features.sync.http.HttpSyncTransferProgressInstrumentedTest",
    "features.sync.http.HttpSyncSettingsInputTest",
    "features.sync.http.HttpSyncStatisticsCacheDeviceTest",
    "features.sync.http.HttpSyncReaderSettingsInstrumentedTest",
    "features.reader.ReaderSelectionUnicodeWebViewTest",
    "features.reader.MangaFuriganaSettingsInstrumentedTest",
    "features.reader.ReaderSettingsConsolidationInstrumentedTest",
    "features.reader.PopupCardsSettingsSyncEditTest",
    "features.settings.SettingsDetailLayoutTest",
    "features.mangareader.MangaFuriganaRuntimeInstrumentedTest",
    "features.mangareader.MangaStatisticsSheetInstrumentedTest",
    "features.mangareader.MangaStatisticsIdleInstrumentedTest",
    "features.mangareader.MangaFuriganaInstrumentedTest",
    "features.mangareader.MangaBubbleScrollGestureInstrumentedTest",
    "features.mangareader.MangaActionPlacementInstrumentedTest",
    "features.mangareader.MangaReaderFullscreenInstrumentedTest",
    "features.mangareader.MangaTextSizePreviewInstrumentedTest",
    "features.mangareader.MangaPageZoomInstrumentedTest",
    "features.dictionary.AdaptiveLookupPopupInstrumentedTest",
    "features.dictionary.PopupActionButtonWebViewTest",
    "features.dictionary.RendererLossInstrumentedTest",
    "features.dictionary.LookupPopupBackInstrumentedTest",
    "features.reader.ReaderBackInstrumentedTest",
    "features.backup.BackupRestoreQuestionInstrumentedTest",
    "features.backup.BackupDirectoryExchangeInstrumentedTest",
    "features.web.WebBrowserInstrumentedTest",
    "features.web.WebSessionInstrumentedTest",
    "features.web.WebReaderInstrumentedTest",
    "features.web.WebLookupInstrumentedTest",
    "features.web.WebArchiveInstrumentedTest",
    "features.video.VideoCaptionInstrumentedTest",
    "features.video.VideoPlayersInstrumentedTest",
    "features.video.VideoSessionRestoreTest",
    "features.video.VideoFromAnotherAppTest",
    "features.video.VideoShowBrowserTest",
    "features.video.VideoDownloadWorkerTest",
    "features.update.AboutUpdateLinkInstrumentedTest",
    "features.update.AppEditionInstrumentedTest",
    "features.video.VideoSurfaceCropInstrumentedTest",
    "features.reader.sentence.SentenceTextTest",
))


def check_junit(directory: Path, required: set[str] = REQUIRED_JVM_CLASSES) -> dict[str, int]:
    passed_classes: set[str] = set()
    seen: set[tuple[str, str]] = set()
    passed = skipped = 0
    reports = sorted(directory.glob("TEST-*.xml"))
    if not reports:
        raise ValueError(f"No JVM test reports in {directory}")
    for report in reports:
        suite = ET.parse(report).getroot()
        cases = suite.findall("testcase")
        if suite.tag != "testsuite" or not cases or int(suite.get("tests", "-1")) != len(cases):
            raise ValueError(f"Empty or inconsistent test report: {report}")
        if int(suite.get("failures", "0")) or int(suite.get("errors", "0")):
            raise ValueError(f"Failed test suite: {report}")
        if int(suite.get("skipped", "0")) != sum(case.find("skipped") is not None for case in cases):
            raise ValueError(f"Inconsistent skipped test count: {report}")
        for case in cases:
            identity = (case.get("classname", ""), case.get("name", ""))
            if not all(identity) or identity in seen:
                raise ValueError(f"Missing or duplicate test identity: {identity}")
            seen.add(identity)
            if case.find("failure") is not None or case.find("error") is not None:
                raise ValueError(f"Failed test: {identity}")
            skip = case.find("skipped")
            if skip is not None:
                optional = identity[0] == PREFIX + "features.sync.http.HttpSyncLiveServerSmokeTest"
                reason = skip.get("message", "") + (skip.text or "")
                if not (optional and identity[1] in OPTIONAL_LIVE_TESTS and "HOSHI_KV_BASE_URL not set" in reason):
                    raise ValueError(f"Unexpected skipped test: {identity}: {reason}")
                skipped += 1
            else:
                passed += 1
                passed_classes.add(identity[0])
    missing = required - passed_classes
    if missing:
        raise ValueError(f"Mandatory test classes did not run: {sorted(missing)}")
    return {"passed": passed, "optional_live_skipped": skipped}


def check_instrumentation(output: str, required: tuple[str, ...] = ANDROID_CLASSES) -> int:
    """adb can exit zero for failed or aborted instrumentation; inspect every result."""
    if re.search(r"^INSTRUMENTATION_(FAILED|ABORTED):|^INSTRUMENTATION_RESULT: (shortMsg|longMsg)=", output, re.MULTILINE):
        raise ValueError("Instrumentation explicitly reported failure or process termination")
    fields: dict[str, str] = {}
    started: set[tuple[str, str]] = set()
    passed: set[tuple[str, str]] = set()
    counts: set[int] = set()
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, sep, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            if sep:
                fields[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            code = int(line.split(":", 1)[1])
            identity = (fields.get("class", ""), fields.get("test", ""))
            if code not in (0, 1) or not all(identity):
                raise ValueError(f"Android test failed, skipped, or aborted: {code} {identity}")
            counts.add(int(fields.get("numtests", "-1")))
            if code == 1:
                if identity in started:
                    raise ValueError(f"Duplicate Android test: {identity}")
                started.add(identity)
            else:
                if identity not in started or identity in passed:
                    raise ValueError(f"Unmatched Android result: {identity}")
                passed.add(identity)
            fields = {}
    summary = re.findall(r"^OK \((\d+) tests?\)\s*$", output, re.MULTILINE)
    final_codes = re.findall(r"^INSTRUMENTATION_CODE: (-?\d+)\s*$", output, re.MULTILINE)
    missing = set(required) - {item[0] for item in passed}
    if (not passed or started != passed or counts != {len(passed)} or
            summary != [str(len(passed))] or final_codes != ["-1"] or missing):
        raise ValueError(f"Incomplete Android run: {len(passed)} passed, missing classes {sorted(missing)}")
    return len(passed)


def apk_native_abis(apk: Path) -> set[str]:
    """ABIs the APK ships native code for; an empty set means it runs on any ABI."""
    with zipfile.ZipFile(apk) as archive:
        return {parts[1] for parts in (name.split("/") for name in archive.namelist())
                if len(parts) == 3 and parts[0] == "lib" and parts[2].endswith(".so")}


def checked_study_abis(apk: Path) -> set[str]:
    """Every supported reader ABI must carry the study bridge and its C++ runtime."""
    required = {"libhoshiepub.so", "libc++_shared.so"}
    abis = apk_native_abis(apk)
    if not abis:
        raise ValueError(f"No native study libraries in {apk.name}")
    with zipfile.ZipFile(apk) as archive:
        entries = set(archive.namelist())
        for abi in sorted(abis):
            missing = sorted(name for name in required if f"lib/{abi}/{name}" not in entries)
            if missing:
                raise ValueError(f"{apk.name} is missing {', '.join(missing)} for {abi}")
    return abis


def check_edition(apk: Path, edition: str, declared: str) -> None:
    """The file must really be the edition its name promises, and say so to the in-app updater."""
    if edition not in ("video", "no-video"):
        raise ValueError(f"Unknown edition {edition!r}")
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        vlc = {name for name in names if name.startswith("lib/") and "vlc" in name.rsplit("/", 1)[-1].lower()}
        classes = any(b"Lorg/videolan/" in archive.read(name)
                      for name in names if re.fullmatch(r"classes\d*\.dex", name))
    if edition == "video":
        missing = sorted(path for abi in apk_native_abis(apk) for library in ("libvlc.so", "libvlcjni.so")
                         if (path := f"lib/{abi}/{library}") not in vlc)
        if missing or not vlc or not classes:
            raise ValueError(f"The video edition {apk.name} is missing VLC: {missing or 'libraries or classes'}")
    elif vlc or classes:
        raise ValueError(f"The edition without video {apk.name} contains VLC: {sorted(vlc) or 'classes'}")
    if declared != edition:
        raise ValueError(f"{apk.name} declares itself the {declared} edition, not {edition}")


def check_device_abi(apk_abis: set[str], device_abilist: str) -> None:
    """The release APK must run natively or through the image's translation, never silently not at all."""
    device = {abi.strip() for abi in device_abilist.split(",") if abi.strip()}
    if not device:
        raise ValueError("Cannot read the emulator's supported ABIs")
    if apk_abis and not apk_abis & device:
        raise ValueError(
            f"Release APK smoke test cannot run: the APK ships only {sorted(apk_abis)}, but this emulator "
            f"supports {sorted(device)}. Use a host/system image that can execute {sorted(apk_abis)}; "
            "the release is not published without this check.")


def launcher_component(resolve_output: str, package: str) -> str:
    """Parses `cmd package resolve-activity --brief`; its last line is the launcher component."""
    lines = [line.strip() for line in resolve_output.splitlines() if line.strip()]
    component = lines[-1] if lines else ""
    if not component.startswith(package + "/"):
        raise ValueError(f"Release APK has no launcher activity for {package}: {resolve_output.strip()!r}")
    return component


def check_launch(output: str) -> bool:
    """`am start -W` exits zero even when the launch failed; require an explicit status.

    Returns False for `Status: timeout`: a slow emulator may not draw the first frame within
    the wait, so the caller must then prove the process is alive and its activity focused.
    """
    if re.search(r"^Error", output, re.MULTILINE):
        raise ValueError(f"Release APK did not launch: {output.strip()}")
    if re.search(r"^Status: ok\s*$", output, re.MULTILINE):
        return True
    if re.search(r"^Status: timeout\s*$", output, re.MULTILINE):
        return False
    raise ValueError(f"Release APK did not launch: {output.strip()}")


def app_has_focus(window_dump: str, package: str) -> bool:
    """`dumpsys window`: the focused window must be one of the package's activities.

    An ANR or crash dialog takes focus with a title such as `Application Not Responding:
    <package>`, which has no `<package>/` component and so does not count.
    """
    focus = re.search(r"^\s*mCurrentFocus=(.*)$", window_dump, re.MULTILINE)
    return bool(focus and re.search(r"\s" + re.escape(package) + r"/\S", focus.group(1)))


def check_smoke(package: str, pid_at_launch: str, pid_after_wait: str, logcat: str) -> None:
    """Fails when the launched release process crashed, hung, restarted, or died."""
    # `pkg:service` processes belong to the app; `pkg.debug` is a different application.
    name = re.escape(package) + r"(?![\w.])"
    process = name + r"(?::[\w.]+)?"
    problems = [
        (r"AndroidRuntime.*Process: " + process, "crashed with an uncaught exception"),
        (r"ANR in " + process, "stopped responding (ANR)"),
        (r">>> " + process + r" <<<", "crashed in native code"),
        (r"Process " + process + r" \(pid \d+\) has died", "process died"),
        (r"Force finishing activity " + name, "was force-finished"),
    ]
    for pattern, problem in problems:
        if re.search(pattern, logcat):
            raise ValueError(f"Release APK {problem} after launch; see the smoke logcat")
    first, last = pid_at_launch.split(), pid_after_wait.split()
    if len(first) != 1 or not first[0].isdigit():
        raise ValueError(f"Release APK process was not running after launch: {pid_at_launch.strip()!r}")
    if last != first:
        raise ValueError(f"Release APK process did not stay alive (pid {first[0]} -> {pid_after_wait.strip() or 'none'})")
