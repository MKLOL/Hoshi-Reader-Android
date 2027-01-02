package moe.antimony.hoshi.features.report

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.dictionary.openPopupExternalLink
import moe.antimony.hoshi.features.update.UpdateConfig

private const val SUPPORT_ADDRESS = "ristachedragos@gmail.com"

@Composable
internal fun BugReportDialog(
    close: () -> Unit,
    captureFrame: (suspend () -> Bitmap?)? = null,
    canCapture: () -> Boolean = { false },
    sharedScreenshot: Uri? = null,
    initialArea: ReportArea? = null,
    initialScreenshot: ByteArray? = null,
) {
    val settings = LocalHoshiAppContainer.current.httpSyncSettingsRepository.settings
    val available by remember(settings) {
        settings.map { it.acceptsReports }.catch { emit(false) }
    }.collectAsStateWithLifecycle(initialValue = false)
    val client = remember(settings) { BugReportClient(currentSettings = { settings.first() }) }
    BugReportForm(
        available, client::send, close, captureFrame, canCapture, sharedScreenshot, client::videoLimit,
        initialArea, initialScreenshot,
    )
}

@Composable
internal fun BugReportForm(
    available: Boolean,
    send: suspend (BugReport) -> ReportResult,
    close: () -> Unit,
    captureFrame: (suspend () -> Bitmap?)? = null,
    canCapture: () -> Boolean = { false },
    sharedScreenshot: Uri? = null,
    videoLimit: suspend () -> Long = { REGULAR_VIDEO_LIMIT },
    initialArea: ReportArea? = null,
    initialScreenshot: ByteArray? = null,
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    // Keep screenshots and user input in this composition only, out of saved-state bundles.
    var report by remember {
        mutableStateOf(BugReport(
            version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})".take(80),
            device = "${Build.MODEL} · Android ${Build.VERSION.RELEASE}".take(128),
            area = initialArea ?: if (captureFrame == null) ReportArea.General else ReportArea.Video,
            screenshot = initialScreenshot,
        ), referentialEqualityPolicy())
    }
    var armed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var loadingAttachment by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<ReportResult?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var confirmVideo by remember { mutableStateOf(false) }
    var preparingVideo by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose { report.video?.file?.delete() }
    }

    fun edit(next: BugReport) {
        if (next !== report) {
            if (next.video !== report.video) report.video?.file?.delete()
            report = next
            error = 0
            outcome = null
        }
    }

    val connection by supportLog.connection.collectAsStateWithLifecycle()
    LaunchedEffect(connection, busy) {
        if (!busy && outcome != ReportResult.Sent && !report.snapshot.current) {
            confirmVideo = false
            edit(report.copy(snapshot = supportLog.snapshot()))
        }
    }

    fun perform(failure: Int, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = 0
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = failure
            } finally {
                busy = false
                armed = false
            }
        }
    }

    fun attach(uri: Uri) = perform(R.string.report_image_failed) {
        // A shared image can come from a slow or unavailable cloud provider. Allow cancellation.
        loadingAttachment = true
        try {
            edit(report.edit(screenshot = selectedScreenshot(context.contentResolver, uri), video = null))
        } finally {
            loadingAttachment = false
        }
    }

    fun attachVideo(uri: Uri) = perform(R.string.report_video_failed) {
        preparingVideo = true
        try {
            val prepared = prepareReportVideo(context, uri, videoLimit())
            edit(report.edit(video = prepared, screenshot = null))
        } catch (_: ReportVideoTooLarge) {
            error = R.string.report_video_too_large
        } finally {
            preparingVideo = false
        }
    }

    fun submit() = perform(R.string.report_unconfirmed) {
        outcome = send(report)
        if (outcome == ReportResult.Sent) report.video?.file?.delete()
    }

    // Consume once for this draft. Removing the image must not cause it to be attached again.
    LaunchedEffect(sharedScreenshot) { sharedScreenshot?.let(::attach) }
    val pick = rememberLauncherForActivityResult(PickVisualMedia()) { uri -> uri?.let(::attach) }
    val photos = rememberLauncherForActivityResult(PickVisualMedia()) { uri -> uri?.let(::attachVideo) }
    val files = rememberLauncherForActivityResult(OpenDocument()) { uri -> uri?.let(::attachVideo) }
    if (armed) {
        BackHandler { if (!busy) armed = false }
        CaptureShortcut(busy, allowed = canCapture(), cancel = { armed = false }) {
            perform(R.string.report_image_failed) {
                check(canCapture())
                val image = checkNotNull(captureAppWindow(checkNotNull(activity).window))
                if (!canCapture()) {
                    image.recycle()
                    error = R.string.report_capture_blocked
                    return@perform
                }
                edit(report.edit(screenshot = encodeScreenshot(image), video = null))
            }
        }
        return
    }

    val screenshot = report.screenshot
    val video = report.video
    val preview by produceState<Bitmap?>(null, screenshot) {
        value = null
        if (screenshot != null) value = withContext(Dispatchers.Default) {
            BitmapFactory.decodeByteArray(screenshot, 0, screenshot.size)
        }
    }
    val ready = !busy && report.snapshot.current && report.ready && (screenshot == null || preview != null)
    val details = stringResource(R.string.report_details, report.version, report.area.value, report.device)
    val canClose = !busy || loadingAttachment || preparingVideo
    val submitAction: @Composable () -> Unit = {
        if (outcome == ReportResult.Conflict) {
            OutlinedButton({ edit(report.copy()) }, enabled = !busy) {
                Text(stringResource(R.string.report_new_id))
            }
        } else {
            Button({
                if (video != null) confirmVideo = true else submit()
            }, Modifier.fillMaxWidth(), enabled = ready && available) {
                Text(stringResource(if (outcome != null) R.string.report_retry else R.string.report_send))
            }
        }
    }
    Dialog(onDismissRequest = { if (canClose) close() }, properties = DialogProperties(
        dismissOnBackPress = canClose, dismissOnClickOutside = canClose, usePlatformDefaultWidth = false,
    )) {
        Surface(Modifier.padding(12.dp).widthIn(max = 620.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val title = when {
                        sharedScreenshot != null -> R.string.report_share_target
                        captureFrame != null -> R.string.video_report
                        else -> R.string.settings_report_issue
                    }
                    Text(stringResource(title),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close, enabled = canClose) { Text(stringResource(R.string.action_done)) }
                }
                HorizontalDivider()
                if (outcome == ReportResult.Sent) {
                    Receipt(report.id)
                    return@Column
                }
                val form = if (initialScreenshot != null) Modifier.weight(1f, fill = false) else Modifier
                Column(form.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AreaPicker(report.area, enabled = !busy) { edit(report.edit(area = it)) }
                    OutlinedTextField(report.description, { edit(report.edit(description = it)) },
                        Modifier.fillMaxWidth(), enabled = !busy, minLines = if (sharedScreenshot == null && initialScreenshot == null) 3 else 1, maxLines = 6,
                        label = {
                            Text(stringResource(if (screenshot == null && video == null) R.string.video_report_details
                                else R.string.report_screenshot_note))
                        },
                        isError = report.characters > MAX_DESCRIPTION || report.logsDoNotFit,
                        supportingText = { Text(stringResource(R.string.report_count, report.characters, MAX_DESCRIPTION)) })
                    if (video != null) {
                        VideoAttachment(video, enabled = !busy) { edit(report.edit(video = null)) }
                    }
                    if (screenshot == null && video == null) {
                        if (captureFrame == null && sharedScreenshot == null) {
                            Text(stringResource(R.string.report_capture_help), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton({ armed = true }, enabled = !busy && activity != null) {
                                Icon(Icons.Rounded.Screenshot, null)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.report_capture))
                            }
                        } else if (captureFrame != null) {
                            OutlinedButton({
                                perform(R.string.report_image_failed) {
                                    edit(report.edit(screenshot = encodeScreenshot(checkNotNull(captureFrame())), video = null))
                                }
                            }, enabled = !busy) { Text(stringResource(R.string.video_attach)) }
                        }
                        TextButton({
                            try {
                                pick.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                            } catch (_: Exception) {
                                error = R.string.report_image_failed
                            }
                        }, enabled = !busy) { Text(stringResource(R.string.video_pick_screenshot)) }
                    } else if (screenshot != null) {
                        preview?.let { ScreenshotPreview(it) }
                        TextButton({ edit(report.edit(screenshot = null)) }, enabled = !busy) {
                            Text(stringResource(R.string.video_detach))
                        }
                    }
                    if (preparingVideo) {
                        Text(stringResource(R.string.report_video_preparing))
                    } else if (video == null && screenshot == null) {
                        Text(stringResource(R.string.report_video_hint), style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton({
                                try {
                                    photos.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly))
                                } catch (_: Exception) {
                                    error = R.string.report_video_failed
                                }
                            }, enabled = !busy) { Text(stringResource(R.string.report_video_photos)) }
                            TextButton({
                                try {
                                    files.launch(arrayOf("video/*"))
                                } catch (_: Exception) {
                                    error = R.string.report_video_failed
                                }
                            }, enabled = !busy) { Text(stringResource(R.string.report_video_files)) }
                        }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    LogAttachment(report, enabled = !busy) { edit(report.edit(attachLogs = it)) }
                    SelectionContainer { Text(details, style = MaterialTheme.typography.bodyMedium) }
                    Text(stringResource(R.string.report_privacy), style = MaterialTheme.typography.bodySmall)
                    if (!available) Text(stringResource(R.string.report_setup))
                    val problem = if (error != 0) error else outcome?.message
                    if (problem != null) Text(stringResource(problem), color = MaterialTheme.colorScheme.error)
                    if (initialScreenshot == null) submitAction()
                    HorizontalDivider()
                    Text(stringResource(R.string.report_email_hint, SUPPORT_ADDRESS),
                        style = MaterialTheme.typography.bodySmall)
                    TextButton({
                        perform(R.string.video_report_failed) {
                            val intent = reportIntent(context, report, details)
                            val chooser = Intent.createChooser(intent, null).putExtra(
                                Intent.EXTRA_EXCLUDE_COMPONENTS,
                                arrayOf(ComponentName(context, ScreenshotReportActivity::class.java)),
                            )
                            if (report.snapshot.current) context.startActivity(chooser)
                        }
                    }, enabled = ready) { Text(stringResource(R.string.video_draft)) }
                    TextButton({
                        if (!context.openPopupExternalLink("${UpdateConfig.REPO_URL}/issues")) error = R.string.video_report_failed
                    }, enabled = !busy) { Text(stringResource(R.string.report_github)) }
                }
                if (initialScreenshot != null) {
                    HorizontalDivider()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) { submitAction() }
                }
            }
        }
    }
    if (confirmVideo && video != null && ready && available) {
        AlertDialog(
            onDismissRequest = { confirmVideo = false },
            text = { Text(stringResource(R.string.report_video_confirm)) },
            confirmButton = {
                TextButton({ confirmVideo = false; submit() }) { Text(stringResource(R.string.report_video_send)) }
            },
            dismissButton = {
                TextButton({ confirmVideo = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
@androidx.annotation.OptIn(UnstableApi::class)
private fun VideoAttachment(video: ReportVideo, enabled: Boolean, remove: () -> Unit) {
    val context = LocalContext.current
    var expanded by remember(video) { mutableStateOf(false) }
    Text(stringResource(R.string.report_video_size, (video.durationMs + 999) / 1000,
        Formatter.formatShortFileSize(context, video.bytes)))
    Row {
        TextButton({ expanded = true }, enabled = enabled) { Text(stringResource(R.string.report_video_preview)) }
        TextButton(remove, enabled = enabled) { Text(stringResource(R.string.report_video_remove)) }
    }
    if (expanded) Dialog({ expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var failed by remember { mutableStateOf(false) }
        val playback = remember(video) {
            ExoPlayer.Builder(context).build().apply {
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { failed = true }
                })
                setMediaItem(MediaItem.fromUri(Uri.fromFile(video.file)))
                prepare()
            }
        }
        LifecycleStartEffect(playback) { onStopOrDispose { playback.pause() } }
        DisposableEffect(playback) { onDispose { playback.release() } }
        Surface {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (failed) Text(stringResource(R.string.report_video_failed))
                else AndroidView(
                    factory = { PlayerView(it).apply { player = playback } },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onRelease = { it.player = null },
                )
                TextButton({ expanded = false }) { Text(stringResource(R.string.action_close)) }
            }
        }
    }
}

@Composable
private fun LogAttachment(report: BugReport, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).toggleable(
                value = report.attachLogs, enabled = enabled, role = Role.Checkbox, onValueChange = onToggle,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = report.attachLogs, onCheckedChange = null, enabled = enabled)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.report_attach_logs))
        }
        if (report.logBlock != null) {
            TextButton({ expanded = !expanded }, enabled = enabled) {
                Text(stringResource(if (expanded) R.string.report_hide_logs else R.string.report_preview_logs))
            }
        }
    }
    when {
        report.logsDoNotFit && report.characters <= MAX_DESCRIPTION ->
            Text(stringResource(R.string.report_logs_no_room), color = MaterialTheme.colorScheme.error)
        report.attachLogs ->
            Text(stringResource(R.string.report_logs_hint), style = MaterialTheme.typography.bodySmall)
    }
    if (expanded && report.logBlock != null) {
        SelectionContainer { Text(report.logBlock.trimStart(), style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun AreaPicker(area: ReportArea, enabled: Boolean, onChange: (ReportArea) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton({ open = true }, enabled = enabled) {
            Text(stringResource(R.string.report_area, stringResource(area.label)))
            Icon(Icons.Rounded.ArrowDropDown, null)
        }
        DropdownMenu(open, { open = false }) {
            ReportArea.entries.forEach { item ->
                DropdownMenuItem(text = { Text(stringResource(item.label)) }, onClick = {
                    onChange(item)
                    open = false
                })
            }
        }
    }
}

@Composable
private fun ScreenshotPreview(image: Bitmap) {
    var expanded by remember { mutableStateOf(false) }
    Image(image.asImageBitmap(), stringResource(R.string.report_preview),
        Modifier.fillMaxWidth().heightIn(max = 180.dp).clickable { expanded = true })
    if (expanded) Dialog({ expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(image.asImageBitmap(), null, Modifier.weight(1f).fillMaxWidth())
                TextButton({ expanded = false }) { Text(stringResource(R.string.action_close)) }
            }
        }
    }
}

@Composable
private fun Receipt(id: String) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.report_sent), style = MaterialTheme.typography.titleMedium)
        SelectionContainer { Text(id) }
        Button({
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("", id))
            copied = true
        }) { Text(stringResource(if (copied) R.string.report_copied else R.string.report_copy)) }
    }
}

/** Non-focusable so navigation keeps working. Only the button tap requests any pixels. */
@Composable
private fun CaptureShortcut(busy: Boolean, allowed: Boolean, cancel: () -> Unit, capture: () -> Unit) {
    val host = LocalView.current
    val onShortcut by rememberUpdatedState { if (allowed && !busy) capture() }
    DisposableEffect(host) {
        val listener = ViewCompat.OnUnhandledKeyEventListenerCompat { _, event ->
            val shortcut = event.hasModifiers(KeyEvent.META_CTRL_ON) &&
                (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
            if (shortcut && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) onShortcut()
            shortcut
        }
        ViewCompat.addOnUnhandledKeyEventListener(host, listener)
        onDispose { ViewCompat.removeOnUnhandledKeyEventListener(host, listener) }
    }
    var offset by remember { mutableStateOf(IntOffset.Zero) }
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    var button by remember { mutableStateOf(IntSize.Zero) }
    fun clamped(value: IntOffset): IntOffset {
        val vertical = ((bounds.height - button.height) / 2).coerceAtLeast(0)
        return IntOffset(value.x.coerceIn(minOf(0, button.width - bounds.width), 0),
            value.y.coerceIn(-vertical, vertical))
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().onSizeChanged { bounds = it }) {
        Popup(alignment = Alignment.CenterEnd, offset = clamped(offset),
            properties = PopupProperties(focusable = false, dismissOnClickOutside = false)) {
            Surface(shape = MaterialTheme.shapes.large, tonalElevation = 8.dp, shadowElevation = 4.dp,
                modifier = Modifier.onSizeChanged { button = it }.pointerInput(Unit) {
                    detectDragGestures { change, delta ->
                        change.consume()
                        offset = clamped(clamped(offset) + IntOffset(delta.x.roundToInt(), delta.y.roundToInt()))
                    }
                }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(capture, enabled = allowed && !busy) {
                        Text(stringResource(if (allowed) R.string.report_capture_now else R.string.report_capture_blocked))
                    }
                    IconButton(cancel, enabled = !busy) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.action_cancel))
                    }
                }
            }
        }
    }
}

/** Write a shareable file only when the user explicitly requests an email/share draft. */
internal suspend fun reportIntent(context: Context, report: BugReport, details: String): Intent = withContext(Dispatchers.IO) {
    val subject = context.getString(R.string.video_report_subject, report.version)
    val video = report.video
    val mime = when {
        video != null -> "video/mp4"
        report.screenshot != null -> "image/jpeg"
        else -> "text/plain"
    }
    val draft = Intent(Intent.ACTION_SEND).setType(mime)
        .putExtra(Intent.EXTRA_EMAIL, arrayOf(SUPPORT_ADDRESS)).putExtra(Intent.EXTRA_SUBJECT, subject)
        .putExtra(Intent.EXTRA_TEXT, "${report.reportText}\n\n$details")
    if (video != null || report.screenshot != null) {
        val directory = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        cleanupReportFiles(context.cacheDir)
        val file = File.createTempFile("video-report-", if (video != null) ".mp4" else ".jpg", directory)
        try {
            if (video != null) {
                check(video.intact())
                video.file.copyTo(file, overwrite = true)
            } else file.writeBytes(checkNotNull(report.screenshot))
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            draft.putExtra(Intent.EXTRA_STREAM, uri)
            draft.clipData = ClipData.newUri(context.contentResolver, "", uri)
            draft.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }
    draft
}
