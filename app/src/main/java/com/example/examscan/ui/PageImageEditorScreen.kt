package com.example.examscan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material.icons.automirrored.filled.RotateLeft
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import com.example.examscan.R
import com.example.examscan.data.FloatRect
import com.example.examscan.data.ImageProcessor
import com.example.examscan.data.PageEditParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

private enum class EditorTab(val title: String) {
    CROP("Crop"),
    ROTATE("Rotate"),
    ADJUST("Adjust")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PageImageEditorScreen(vm: AppViewModel, nav: NavHostController, pageId: Long) {
    val busy by vm.busy.collectAsStateWithLifecycle()
    val density = LocalDensity.current

    var file by remember { mutableStateOf<File?>(null) }
    var imageDims by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var edits by remember { mutableStateOf(PageEditParams()) }
    var initialized by remember { mutableStateOf(false) }
    var showOriginal by remember { mutableStateOf(false) }
    var activeTab by remember { mutableStateOf(EditorTab.CROP) }
    var error by remember { mutableStateOf<String?>(null) }

    // Smooth zoom & pan state
    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(pageId) {
        val loaded = vm.getPage(pageId)
        if (loaded != null) {
            val loadedFile = File(loaded.originalPath)
            file = loadedFile
            // Preserve persisted edits faithfully when opening an existing page.
            edits = loaded.editParams()
            imageDims = withContext(Dispatchers.IO) { ImageProcessor.readImageDimensions(loadedFile) }
            initialized = true
        }
    }

    val previewColorFilter = remember(edits, showOriginal) {
        if (showOriginal) null
        else {
            val androidMatrix = ImageProcessor.buildColorMatrix(edits)
            androidMatrix?.let { ColorFilter.colorMatrix(ColorMatrix(it.array)) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.editor_title), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { showOriginal = !showOriginal }
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.CompareArrows,
                            contentDescription = "Compare before and after",
                            tint = if (showOriginal) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(
                        onClick = {
                            edits = PageEditParams()
                            zoom = 1f
                            panOffset = Offset.Zero
                        }
                    ) {
                        Icon(Icons.Default.Restore, contentDescription = "Reset edits")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TabRow(selectedTabIndex = activeTab.ordinal) {
                        EditorTab.entries.forEach { tab ->
                            Tab(
                                selected = activeTab == tab,
                                onClick = {
                                    activeTab = tab
                                    if (tab == EditorTab.CROP) {
                                        zoom = 1f
                                        panOffset = Offset.Zero
                                    }
                                },
                                text = { Text(tab.title) },
                                icon = {
                                    Icon(
                                        when (tab) {
                                            EditorTab.CROP -> Icons.Default.Crop
                                            EditorTab.ROTATE -> Icons.AutoMirrored.Filled.RotateRight
                                            EditorTab.ADJUST -> Icons.Default.Tune
                                        },
                                        contentDescription = null
                                    )
                                }
                            )
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when (activeTab) {
                            EditorTab.CROP -> {
                                Text(
                                    "Drag edges on the preview to crop (L:${(edits.cropLeft * 100).toInt()}% T:${(edits.cropTop * 100).toInt()}% R:${(edits.cropRight * 100).toInt()}% B:${(edits.cropBottom * 100).toInt()}%)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = {
                                        edits = edits.copy(cropLeft = 0f, cropTop = 0f, cropRight = 0f, cropBottom = 0f)
                                    }) { Text("Clear crop") }
                                    OutlinedButton(onClick = {
                                        edits = edits.copy(cropLeft = 0.05f, cropTop = 0.05f, cropRight = 0.05f, cropBottom = 0.05f)
                                    }) { Text("5% trim") }
                                }
                            }

                            EditorTab.ROTATE -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { edits = edits.copy(rotation = (edits.rotation + 270) % 360) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.RotateLeft, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Left 90°")
                                    }
                                    OutlinedButton(
                                        onClick = { edits = edits.copy(rotation = (edits.rotation + 90) % 360) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Right 90°")
                                    }
                                }
                                Text(
                                    "Straighten: ${"%.1f".format(edits.straighten)}°",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Slider(
                                    value = edits.straighten,
                                    onValueChange = { edits = edits.copy(straighten = it) },
                                    valueRange = -15f..15f
                                )
                            }

                            EditorTab.ADJUST -> {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = edits.filter == "ORIGINAL",
                                        onClick = { edits = edits.copy(filter = "ORIGINAL") },
                                        label = { Text(stringResource(R.string.filter_original)) }
                                    )
                                    FilterChip(
                                        selected = edits.filter == "GRAYSCALE",
                                        onClick = { edits = edits.copy(filter = "GRAYSCALE") },
                                        label = { Text(stringResource(R.string.filter_grayscale)) }
                                    )
                                    FilterChip(
                                        selected = edits.filter == "HIGH_CONTRAST",
                                        onClick = { edits = edits.copy(filter = "HIGH_CONTRAST") },
                                        label = { Text(stringResource(R.string.filter_high_contrast)) }
                                    )
                                }
                                Text(
                                    "Contrast: ${"%.2f".format(edits.contrast)}x",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Slider(
                                    value = edits.contrast,
                                    onValueChange = { edits = edits.copy(contrast = it) },
                                    valueRange = 0.5f..2.0f
                                )
                                Text(
                                    "Brightness: ${edits.brightness.toInt()}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Slider(
                                    value = edits.brightness,
                                    onValueChange = { edits = edits.copy(brightness = it) },
                                    valueRange = -60f..60f
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    vm.resetEdits(
                                        pageId = pageId,
                                        done = { nav.popBackStack() },
                                        failed = { error = it.message ?: "Reset failed" }
                                    )
                                },
                                enabled = busy == null && initialized,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Revert")
                            }
                            Button(
                                onClick = {
                                    vm.applyEdits(
                                        pageId = pageId,
                                        edits = edits,
                                        done = { nav.popBackStack() },
                                        failed = { error = it.message ?: "Edit failed" }
                                    )
                                },
                                enabled = busy == null && file != null && initialized,
                                modifier = Modifier.weight(2f)
                            ) {
                                Text(stringResource(R.string.editor_apply))
                            }
                        }
                    }
                }
            }
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .clipToBounds()
        ) {
            val previewRotation = if (showOriginal) 0f else (edits.rotation + edits.straighten)
            val gestureModifier = if (activeTab != EditorTab.CROP) {
                Modifier
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (zoom > 1.2f) {
                                    zoom = 1f
                                    panOffset = Offset.Zero
                                } else {
                                    zoom = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, gestureZoom, _ ->
                            val nextZoom = (zoom * gestureZoom).coerceIn(1f, 5f)
                            zoom = nextZoom
                            panOffset = if (nextZoom <= 1.01f) {
                                Offset.Zero
                            } else {
                                val maxX = (size.width * (nextZoom - 1f)) / 2f
                                val maxY = (size.height * (nextZoom - 1f)) / 2f
                                Offset(
                                    (panOffset.x + pan.x).coerceIn(-maxX, maxX),
                                    (panOffset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                        }
                    }
            } else {
                Modifier
            }

            val srcW = imageDims?.first?.toFloat() ?: 0f
            val srcH = imageDims?.second?.toFloat() ?: 0f
            val effectiveRotation = if (showOriginal) 0 else edits.rotation
            val effectiveStraighten = if (showOriginal) 0f else edits.straighten
            val rotatedDims = remember(srcW, srcH, effectiveRotation, effectiveStraighten) {
                if (srcW > 0f && srcH > 0f) {
                    ImageProcessor.computeRotatedDimensions(srcW, srcH, effectiveRotation, effectiveStraighten)
                } else 0f to 0f
            }
            val fitRect = remember(viewportSize, rotatedDims) {
                if (viewportSize.width > 0 && viewportSize.height > 0 && rotatedDims.first > 0f && rotatedDims.second > 0f) {
                    ImageProcessor.computeFitRect(
                        viewportSize.width.toFloat(),
                        viewportSize.height.toFloat(),
                        rotatedDims.first,
                        rotatedDims.second
                    )
                } else {
                    FloatRect(0f, 0f, viewportSize.width.toFloat(), viewportSize.height.toFloat())
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
                    .onSizeChanged { viewportSize = it }
                    .then(gestureModifier),
                contentAlignment = Alignment.Center
            ) {
                val hasExactGeometry = srcW > 0f && srcH > 0f && rotatedDims.first > 0f && fitRect.width > 0f
                val imageModifier = if (hasExactGeometry) {
                    val scale = fitRect.width / rotatedDims.first
                    val unrotW = with(density) { (srcW * scale).toDp() }
                    val unrotH = with(density) { (srcH * scale).toDp() }
                    Modifier
                        .size(unrotW, unrotH)
                        .graphicsLayer { rotationZ = previewRotation }
                } else {
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { rotationZ = previewRotation }
                }

                val transformClipModifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = panOffset.x
                        translationY = panOffset.y
                    }
                    .drawWithContent {
                        if (!showOriginal && activeTab != EditorTab.CROP && hasExactGeometry) {
                            val cl = fitRect.left + fitRect.width * edits.cropLeft
                            val ct = fitRect.top + fitRect.height * edits.cropTop
                            val cr = fitRect.right - fitRect.width * edits.cropRight
                            val cb = fitRect.bottom - fitRect.height * edits.cropBottom
                            clipRect(left = cl, top = ct, right = cr.coerceAtLeast(cl + 1f), bottom = cb.coerceAtLeast(ct + 1f)) {
                                this@drawWithContent.drawContent()
                            }
                        } else {
                            drawContent()
                        }
                    }

                Box(
                    modifier = transformClipModifier,
                    contentAlignment = Alignment.Center
                ) {
                    AsyncImage(
                        model = file,
                        contentDescription = if (showOriginal) "Original page preview" else "Edited page preview",
                        modifier = imageModifier,
                        contentScale = if (hasExactGeometry) ContentScale.FillBounds else ContentScale.Fit,
                        colorFilter = previewColorFilter
                    )
                }

                if (activeTab == EditorTab.CROP && !showOriginal && fitRect.width > 1f && fitRect.height > 1f) {
                    InteractiveCropOverlay(
                        edits = edits,
                        imageBounds = fitRect,
                        onUpdate = { edits = it },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (showOriginal) {
                    Surface(
                        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.85f),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                    ) {
                        Text(
                            "Showing original",
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                } else if (zoom > 1.05f && activeTab != EditorTab.CROP) {
                    Surface(
                        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.8f),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                    ) {
                        Text(
                            "${"%.1f".format(zoom)}x • Double-tap to reset",
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }

    error?.let { msg ->
        AlertDialog(
            onDismissRequest = { error = null },
            confirmButton = {
                TextButton(onClick = { error = null }) { Text(stringResource(R.string.action_ok)) }
            },
            title = { Text(stringResource(R.string.editor_failed)) },
            text = { Text(msg) }
        )
    }

    busy?.let { BusyOverlay(it) }
}

@Composable
private fun InteractiveCropOverlay(
    edits: PageEditParams,
    imageBounds: FloatRect,
    onUpdate: (PageEditParams) -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = MaterialTheme.colorScheme.primary
    val currentEdits by rememberUpdatedState(edits)
    val currentBounds by rememberUpdatedState(imageBounds)
    val currentOnUpdate by rememberUpdatedState(onUpdate)
    var activeHandle by remember { mutableStateOf<String?>(null) }

    Canvas(
        modifier = modifier.pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { start ->
                    val b = currentBounds
                    val e = currentEdits
                    val bw = b.width.coerceAtLeast(1f)
                    val bh = b.height.coerceAtLeast(1f)
                    val left = b.left + bw * e.cropLeft
                    val right = b.right - bw * e.cropRight
                    val top = b.top + bh * e.cropTop
                    val bottom = b.bottom - bh * e.cropBottom
                    val cornerThreshold = 36.dp.toPx()

                    val corner = listOf(
                        "TL" to hypot(start.x - left, start.y - top),
                        "TR" to hypot(start.x - right, start.y - top),
                        "BL" to hypot(start.x - left, start.y - bottom),
                        "BR" to hypot(start.x - right, start.y - bottom)
                    ).minByOrNull { it.second }

                    activeHandle = if (corner != null && corner.second <= cornerThreshold) {
                        corner.first
                    } else {
                        listOf(
                            "L" to abs(start.x - left),
                            "R" to abs(start.x - right),
                            "T" to abs(start.y - top),
                            "B" to abs(start.y - bottom)
                        ).minByOrNull { it.second }?.first
                    }
                },
                onDragEnd = { activeHandle = null },
                onDragCancel = { activeHandle = null },
                onDrag = { change, dragAmount ->
                    change.consume()
                    val b = currentBounds
                    val e = currentEdits
                    val bw = b.width.coerceAtLeast(1f)
                    val bh = b.height.coerceAtLeast(1f)
                    val dx = dragAmount.x / bw
                    val dy = dragAmount.y / bh
                    val next = when (activeHandle) {
                        "TL" -> e.copy(
                            cropLeft = (e.cropLeft + dx).coerceIn(0f, 0.4f),
                            cropTop = (e.cropTop + dy).coerceIn(0f, 0.4f)
                        )
                        "TR" -> e.copy(
                            cropRight = (e.cropRight - dx).coerceIn(0f, 0.4f),
                            cropTop = (e.cropTop + dy).coerceIn(0f, 0.4f)
                        )
                        "BL" -> e.copy(
                            cropLeft = (e.cropLeft + dx).coerceIn(0f, 0.4f),
                            cropBottom = (e.cropBottom - dy).coerceIn(0f, 0.4f)
                        )
                        "BR" -> e.copy(
                            cropRight = (e.cropRight - dx).coerceIn(0f, 0.4f),
                            cropBottom = (e.cropBottom - dy).coerceIn(0f, 0.4f)
                        )
                        "L" -> e.copy(cropLeft = (e.cropLeft + dx).coerceIn(0f, 0.4f))
                        "R" -> e.copy(cropRight = (e.cropRight - dx).coerceIn(0f, 0.4f))
                        "T" -> e.copy(cropTop = (e.cropTop + dy).coerceIn(0f, 0.4f))
                        "B" -> e.copy(cropBottom = (e.cropBottom - dy).coerceIn(0f, 0.4f))
                        else -> e
                    }
                    currentOnUpdate(next.normalized())
                }
            )
        }
    ) {
        val left = imageBounds.left + imageBounds.width * edits.cropLeft
        val top = imageBounds.top + imageBounds.height * edits.cropTop
        val right = imageBounds.right - imageBounds.width * edits.cropRight
        val bottom = imageBounds.bottom - imageBounds.height * edits.cropBottom
        val shade = Color.Black.copy(alpha = 0.46f)

        // Dim excluded margins within the actual image bounds.
        drawRect(shade, Offset(imageBounds.left, imageBounds.top), Size(imageBounds.width, (top - imageBounds.top).coerceAtLeast(0f)))
        drawRect(shade, Offset(imageBounds.left, bottom), Size(imageBounds.width, (imageBounds.bottom - bottom).coerceAtLeast(0f)))
        drawRect(shade, Offset(imageBounds.left, top), Size((left - imageBounds.left).coerceAtLeast(0f), (bottom - top).coerceAtLeast(0f)))
        drawRect(shade, Offset(right, top), Size((imageBounds.right - right).coerceAtLeast(0f), (bottom - top).coerceAtLeast(0f)))

        // Crisp crop border
        drawRect(
            color = accent,
            topLeft = Offset(left, top),
            size = Size((right - left).coerceAtLeast(1f), (bottom - top).coerceAtLeast(1f)),
            style = Stroke(width = 3.dp.toPx())
        )

        // Edge handles
        val barLen = 28.dp.toPx()
        val barStroke = 5.dp.toPx()
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        drawLine(Color.White, Offset(cx - barLen / 2f, top), Offset(cx + barLen / 2f, top), barStroke)
        drawLine(Color.White, Offset(cx - barLen / 2f, bottom), Offset(cx + barLen / 2f, bottom), barStroke)
        drawLine(Color.White, Offset(left, cy - barLen / 2f), Offset(left, cy + barLen / 2f), barStroke)
        drawLine(Color.White, Offset(right, cy - barLen / 2f), Offset(right, cy + barLen / 2f), barStroke)

        // Corner dots
        val dotR = 6.dp.toPx()
        drawCircle(accent, radius = dotR, center = Offset(left, top))
        drawCircle(accent, radius = dotR, center = Offset(right, top))
        drawCircle(accent, radius = dotR, center = Offset(left, bottom))
        drawCircle(accent, radius = dotR, center = Offset(right, bottom))
    }
}
