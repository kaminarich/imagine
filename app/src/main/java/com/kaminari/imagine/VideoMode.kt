@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.kaminari.imagine

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun VideoScreen(engineReady: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var supports by remember { mutableStateOf<Map<Int, ScaleSupport>>(emptyMap()) }
    var preflight by remember { mutableStateOf<Preflight?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var scale by remember { mutableIntStateOf(2) }
    var selectedModel by remember { mutableStateOf<Engine.ModelInfo?>(null) }
    var showConfirm by remember { mutableStateOf(false) }
    var slider by remember { mutableFloatStateOf(0.5f) }

    val job by VideoJobState.state.collectAsState()

    LaunchedEffect(Unit) { VideoJobState.restore(context) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    val writePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        selectedUri = uri
        info = null
        preview = null
        supports = emptyMap()
        preflight = null
        error = null
        loading = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val probed = VideoProbe.probe(context, uri)
                    val frame = VideoProbe.firstFrame(context, uri)
                    val support = VideoProbe.scaleSupports(probed)
                    Triple(probed, frame, support)
                }
            }
            loading = false
            result.onSuccess { (probed, frame, support) ->
                info = probed
                preview = frame
                supports = support
                val firstSupported = listOf(2, 3, 4).firstOrNull { support[it]?.supported == true } ?: 2
                scale = firstSupported
                selectedModel = defaultModel(firstSupported)
            }.onFailure { e ->
                error = e.message ?: "Cannot read this video"
            }
        }
    }

    LaunchedEffect(info, scale) {
        val current = info ?: return@LaunchedEffect
        preflight = withContext(Dispatchers.IO) {
            runCatching { VideoProbe.preflight(context, current, scale) }.getOrNull()
        }
        val models = Engine.MODELS.filter { it.scale == scale }
        val selectedNow = selectedModel
        if (selectedNow == null || models.none { it == selectedNow }) selectedModel = defaultModel(scale)
    }

    val models = remember(scale) { Engine.MODELS.filter { it.scale == scale } }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (selectedUri == null) {
            if (job.running) {
                VideoProgressCard(job = job, onCancel = { VideoUpscaleService.cancel(context) })
                Spacer(Modifier.height(14.dp))
            }
            VideoEmptyState(onPick = { picker.launch(arrayOf("video/*")) })
        } else {
            if (preview != null) {
                VideoPreview(preview!!)
                Spacer(Modifier.height(14.dp))
            }

            if (loading) {
                FlatCard(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Brand
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("Reading video…", fontSize = 14.sp, color = TextSecondary)
                    }
                }
            } else if (error != null) {
                FlatCard(Modifier.fillMaxWidth()) {
                    Text(error!!, fontSize = 14.sp, color = TextPrimary)
                    Spacer(Modifier.height(10.dp))
                    SecondaryButton(
                        label = "Choose Another Video",
                        onClick = { picker.launch(arrayOf("video/*")) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else if (info != null) {
                VideoMetaCard(info = info!!, preflight = preflight, scale = scale, model = selectedModel)
                Spacer(Modifier.height(10.dp))
                VideoModelPanel(
                    models = models,
                    selected = selectedModel,
                    onSelect = { selectedModel = it }
                )
                Spacer(Modifier.height(10.dp))
                VideoScalePanel(
                    scale = scale,
                    supports = supports,
                    onScale = { scale = it }
                )
                Spacer(Modifier.height(14.dp))

                if (job.running) {
                    VideoProgressCard(job = job, onCancel = { VideoUpscaleService.cancel(context) })
                } else {
                    PrimaryButton(
                        label = "Upscale Video",
                        onClick = { showConfirm = true },
                        enabled = preflight?.ok == true && selectedModel != null && engineReady,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    SecondaryButton(
                        label = "New Video",
                        onClick = { picker.launch(arrayOf("video/*")) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (!engineReady) {
                        Text(
                            "GPU not available. Video mode needs the on-device Vulkan engine.",
                            fontSize = 12.sp,
                            color = TextSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }

                if (job.terminal) {
                    Spacer(Modifier.height(14.dp))
                    VideoResultCard(job = job, slider = slider, onSlider = { slider = it })
                }
            }
        }
    }

    val preflightValue = preflight
    val infoValue = info
    val modelValue = selectedModel
    if (showConfirm && preflightValue != null && infoValue != null && modelValue != null) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            containerColor = SurfaceFlat,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = { Text("Start video upscale?", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    val outW = if (infoValue.rotation == 90 || infoValue.rotation == 270) {
                        preflightValue.outHeight
                    } else preflightValue.outWidth
                    val outH = if (infoValue.rotation == 90 || infoValue.rotation == 270) {
                        preflightValue.outWidth
                    } else preflightValue.outHeight
                    Text(
                        "${infoValue.displayWidth}×${infoValue.displayHeight} → ${outW}×${outH} (${preflightValue.scale}×)",
                        fontSize = 14.sp, color = TextPrimary
                    )
                    Text(
                        "≈ ${preflightValue.frames} frames · ${modelValue.label}",
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Video upscaling is heavy. Keep the phone cool and plugged in; you can cancel anytime.",
                        fontSize = 13.sp
                    )
                    preflightValue.warnings.forEach {
                        Text("• $it", fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showConfirm = false
                    val needsWrite = Build.VERSION.SDK_INT < 29 &&
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.WRITE_EXTERNAL_STORAGE
                        ) != PackageManager.PERMISSION_GRANTED
                    if (needsWrite) {
                        writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        Toast.makeText(
                            context,
                            "Grant storage permission, then start again.",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        val modelIndex = Engine.MODELS.indexOf(modelValue)
                        val source = selectedUri
                        if (source != null && modelIndex >= 0) {
                            runCatching {
                                VideoUpscaleService.start(context, source, scale, modelIndex)
                            }.onFailure {
                                Toast.makeText(
                                    context,
                                    "Cannot start video service: ${it.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    // Ask for notification permission only after the foreground
                    // service has been requested; the permission dialog can make
                    // the activity non-visible and block FGS starts on Android 12+.
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }) {
                    Text("Start", color = BrandDark, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }
}

private fun defaultModel(scale: Int): Engine.ModelInfo? {
    val models = Engine.MODELS.filter { it.scale == scale }
    return models.firstOrNull { it.assetParam.contains("animevideov3") } ?: models.firstOrNull()
}

// ── Video widgets ─────────────────────────────────────────────────────────

@Composable
private fun VideoEmptyState(onPick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(96.dp)
                .shadow(4.dp, RoundedCornerShape(28.dp))
                .clip(RoundedCornerShape(28.dp))
                .background(BrandContainer),
            contentAlignment = Alignment.Center
        ) {
            Text("▶", fontSize = 36.sp, color = BrandDark)
        }
        Spacer(Modifier.height(18.dp))
        Text(
            "Upscale any video with Real-ESRGAN",
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "On-device GPU · offline · private",
            fontSize = 13.sp,
            color = TextSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(20.dp))
        PrimaryButton("Choose Video", onClick = onPick, modifier = Modifier.fillMaxWidth(0.7f))
    }
}

@Composable
private fun VideoPreview(bitmap: Bitmap) {
    val aspect = bitmap.width.toFloat() / bitmap.height
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(aspect.coerceIn(0.55f, 1.9f))
            .shadow(6.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFFEFEBE6))
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "First frame",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit
        )
        Text(
            "FIRST FRAME",
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = Color.White,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .background(Color(0xB3000000), RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun VideoMetaCard(
    info: VideoInfo,
    preflight: Preflight?,
    scale: Int,
    model: Engine.ModelInfo?
) {
    FlatCard(Modifier.fillMaxWidth()) {
        SectionLabel("Source video")
        Spacer(Modifier.height(6.dp))
        MetaRow("Resolution", "${info.displayWidth}×${info.displayHeight}")
        MetaRow("Frame rate", "${info.fps.roundToInt()} fps" + if (info.fpsEstimated) " (estimated)" else "")
        MetaRow("Duration", formatDuration(info.durationMs))
        MetaRow("Codec", shortMime(info.videoMime))
        MetaRow("Audio", if (info.hasAudio) shortMime(info.audioMime ?: "audio") else "none")

        Spacer(Modifier.height(10.dp))
        SectionLabel("Output")
        Spacer(Modifier.height(6.dp))
        if (preflight != null) {
            val outW = if (info.rotation == 90 || info.rotation == 270) preflight.outHeight else preflight.outWidth
            val outH = if (info.rotation == 90 || info.rotation == 270) preflight.outWidth else preflight.outHeight
            MetaRow("Resolution", "${outW}×${outH} (${scale}×)")
            MetaRow("Frames", if (preflight.frames > 0) "≈ ${preflight.frames}" else "unknown")
            MetaRow("Storage", if (preflight.estimatedBytes > 0) "≈ ${formatBytes(preflight.estimatedBytes)}" else "unknown")
        }
        MetaRow("Model", model?.label ?: "—")

        if (preflight != null && (preflight.errors.isNotEmpty() || preflight.warnings.isNotEmpty())) {
            Spacer(Modifier.height(8.dp))
            preflight.errors.forEach {
                Text(it, fontSize = 12.sp, color = Color(0xFF9B3B3B))
            }
            preflight.warnings.forEach {
                Text("• $it", fontSize = 12.sp, color = TextSecondary)
            }
        }
    }
}

@Composable
private fun MetaRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 13.sp, color = TextSecondary)
        Text(value, fontSize = 13.sp, color = TextPrimary, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun VideoModelPanel(
    models: List<Engine.ModelInfo>,
    selected: Engine.ModelInfo?,
    onSelect: (Engine.ModelInfo) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    FlatCard(Modifier.fillMaxWidth()) {
        SectionLabel("Model")
        Spacer(Modifier.height(8.dp))
        ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary)
            ) {
                Text(
                    selected?.label ?: "Choose model",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text("▾", color = BrandDark)
            }
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .exposedDropdownSize()
                    .background(SurfaceFlat)
            ) {
                models.forEach { model ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    model.label,
                                    fontSize = 14.sp,
                                    fontWeight = if (model == selected) FontWeight.Bold else FontWeight.Normal,
                                    color = TextPrimary
                                )
                                Text(
                                    "${model.scale}× upscale" + if (model.bundled) " · fast" else " · large",
                                    fontSize = 12.sp,
                                    color = TextSecondary
                                )
                            }
                        },
                        onClick = {
                            onSelect(model)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun VideoScalePanel(
    scale: Int,
    supports: Map<Int, ScaleSupport>,
    onScale: (Int) -> Unit
) {
    FlatCard(Modifier.fillMaxWidth()) {
        SectionLabel("Scale")
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(2, 3, 4).forEach { s ->
                PresetChip(
                    label = "${s}×",
                    selected = scale == s,
                    onClick = { onScale(s) },
                    enabled = supports[s]?.supported == true
                )
            }
        }
        supports[scale]?.reason?.let {
            Text(
                it,
                fontSize = 11.sp,
                color = TextSecondary,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }
}

@Composable
private fun VideoProgressCard(job: VideoJobState.Status, onCancel: () -> Unit) {
    FlatCard(Modifier.fillMaxWidth()) {
        SectionLabel("Upscaling video")
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(
            progress = job.fraction,
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp)),
            color = Brand,
            trackColor = SurfaceInset
        )
        Spacer(Modifier.height(8.dp))
        Text(
            buildString {
                append("Frame ${job.frame}")
                if (job.totalFrames > 0) append(" / ${job.totalFrames}")
                append(" · ${(job.fraction * 100).toInt()}%")
                if (job.etaMs > 0) append(" · ~${formatDuration(job.etaMs)} left")
            },
            fontSize = 13.sp,
            color = TextPrimary
        )
        Spacer(Modifier.height(10.dp))
        SecondaryButton(
            label = "Cancel",
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun VideoResultCard(
    job: VideoJobState.Status,
    slider: Float,
    onSlider: (Float) -> Unit
) {
    val context = LocalContext.current
    FlatCard(Modifier.fillMaxWidth()) {
        SectionLabel(
            when (job.phase) {
                VideoJobState.Phase.DONE -> "Result"
                VideoJobState.Phase.INTERRUPTED -> "Interrupted"
                else -> "Last video job"
            }
        )
        Spacer(Modifier.height(6.dp))
        Text(job.message, fontSize = 14.sp, color = TextPrimary)
        if (job.phase == VideoJobState.Phase.DONE) {
            Text(
                "${job.outWidth}×${job.outHeight} · ${job.frames} frames",
                fontSize = 12.sp,
                color = TextSecondary
            )
            val before = VideoPreviewHolder.before
            val after = VideoPreviewHolder.after
            if (before != null && after != null) {
                Spacer(Modifier.height(10.dp))
                CompareCanvas(
                    before = before,
                    after = after,
                    sliderPosition = slider,
                    onSliderChange = onSlider,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val uri = job.resultUri?.let { Uri.parse(it) }
            if (uri != null) {
                Spacer(Modifier.height(10.dp))
                PrimaryButton(
                    label = "Play Video",
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "video/mp4")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        runCatching { context.startActivity(intent) }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

private fun shortMime(mime: String): String = when {
    mime.contains("avc", true) -> "H.264"
    mime.contains("hevc", true) -> "H.265"
    mime.contains("vp9", true) -> "VP9"
    mime.contains("av01", true) -> "AV1"
    mime.contains("mp4a", true) -> "AAC"
    mime.contains("mpeg", true) -> "MP3"
    mime.contains("opus", true) -> "Opus"
    mime.contains("amr", true) -> "AMR"
    else -> mime.substringAfter('/').uppercase()
}
