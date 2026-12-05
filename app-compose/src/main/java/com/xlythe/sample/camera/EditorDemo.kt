package com.xlythe.sample.camera

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.CropRotate
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.FlipToFront
import androidx.compose.material.icons.filled.HighlightAlt
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.xlythe.compose.camera.BrushPanel
import com.xlythe.compose.camera.Crop
import com.xlythe.compose.camera.DrawingSurface
import com.xlythe.compose.camera.FilterStrip
import com.xlythe.compose.camera.ObjectSelection
import com.xlythe.compose.camera.Overlays
import com.xlythe.compose.camera.editPicture
import com.xlythe.view.camera.edit.Brush
import com.xlythe.view.camera.edit.CropView
import com.xlythe.view.camera.edit.Drawing
import com.xlythe.view.camera.edit.DrawingView
import com.xlythe.view.camera.edit.EditHistory
import com.xlythe.view.camera.edit.FilterStripView
import com.xlythe.view.camera.edit.ObjectSelector
import com.xlythe.view.camera.edit.Overlay
import com.xlythe.view.camera.edit.OverlayView
import com.xlythe.view.camera.edit.PictureEditor
import com.xlythe.view.camera.edit.PictureEdits
import com.xlythe.view.camera.edit.Selection
import com.xlythe.view.camera.gl.ColorMatrix
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The editor's tools, in the order of their tabs. */
private enum class Tool(val label: String, val icon: ImageVector) {
    CROP("Crop", Icons.Default.CropRotate),
    FILTER("Filter", Icons.Default.Tune),
    DRAW("Draw", Icons.Default.Brush),
    STICKERS("Stickers", Icons.Default.EmojiEmotions),
    SELECT("Select", Icons.Default.HighlightAlt),
}

/** The proportions a crop can be held to, by name: 0 is free, and -1 the picture's own. */
private val PROPORTIONS = listOf(
    "Free" to (0 to 0),
    "Original" to (-1 to -1),
    "Square" to (1 to 1),
    "4:3" to (4 to 3),
    "16:9" to (16 to 9),
    "Card" to (856 to 540),
    "A4" to (210 to 297),
)

/** The sample's own stickers, our art: a heart, and a spinning star that animates. */
private val STICKERS = listOf(
    R.raw.sticker_heart to "image/png",
    R.raw.sticker_star to "image/gif",
)

/** The longest side of the picture shown while editing. */
private const val MAX_PREVIEW_SIDE = 1600

/** The longest side the drawing and stickers are drawn at to save. */
private const val MAX_OVERLAY_SIDE = 2048

/**
 * Edits a picture the viewer opened, with the library's pieces laid out as an app would: [Crop]
 * to crop, turn and square up, [FilterStrip] for filters, [DrawingSurface] and [BrushPanel] to
 * draw, [Overlays] for stickers and text, [ObjectSelection] and [ObjectSelector] to pick an object
 * out and lift it onto a sticker, and one [EditHistory] to undo across them. [editPicture] writes
 * the result, which is filed in the gallery and handed to [onSaved].
 *
 * The drawing and the stickers lie over the whole picture, as [PictureEdits] lays an overlay,
 * so cropping crops them with it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorDemoScreen(uri: Uri, onSaved: (Uri) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var saving by remember { mutableStateOf(false) }
    var tool by remember { mutableStateOf(Tool.DRAW) }
    var perspective by remember { mutableStateOf(false) }
    var straighten by remember { mutableFloatStateOf(0f) }
    var choosingProportions by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<FloatArray?>(null) }
    var drawing by remember(uri) { mutableStateOf<Drawing?>(null) }
    var brush by remember { mutableStateOf(Brush.PEN) }
    var chosen by remember { mutableStateOf<Overlay?>(null) }
    var askingText by remember { mutableStateOf(false) }
    var cropView by remember { mutableStateOf<CropView?>(null) }
    var filterView by remember { mutableStateOf<FilterStripView?>(null) }
    var drawingView by remember { mutableStateOf<DrawingView?>(null) }
    var overlayView by remember { mutableStateOf<OverlayView?>(null) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var selection by remember(uri) { mutableStateOf<Selection?>(null) }
    // The selector blocks, so it runs on a thread of its own, one selection at a time, and is
    // made there on the first one.
    val selectingThread = remember { Executors.newSingleThreadExecutor() }
    val selecting = remember { selectingThread.asCoroutineDispatcher() }
    val selector = remember { AtomicReference<ObjectSelector?>() }
    DisposableEffect(Unit) {
        onDispose {
            selectingThread.execute { selector.getAndSet(null)?.close() }
            selectingThread.shutdown()
        }
    }
    // One undo across every tool, in the order things were done.
    val history = remember {
        EditHistory().apply {
            setOnHistoryChangedListener {
                canUndo = canUndo()
                canRedo = canRedo()
            }
        }
    }
    val stickers = remember {
        STICKERS.map { (id, mimeType) ->
            val sticker = Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(context.packageName)
                .appendPath(context.resources.getResourceTypeName(id))
                .appendPath(context.resources.getResourceEntryName(id))
                .build()
            Triple(sticker, mimeType, BitmapFactory.decodeResource(context.resources, id))
        }
    }

    BackHandler(onBack = onClose)
    LaunchedEffect(uri) {
        // The picture upright and small; the drawing and stickers are kept in its pixels.
        val file = File(context.cacheDir, "editor-preview.png")
        try {
            editPicture(context, uri, file, PictureEdits.Builder().build(),
                format = PictureEditor.FORMAT_PNG,
                maxOutputPixels = MAX_PREVIEW_SIDE.toLong() * MAX_PREVIEW_SIDE)
            val bitmap = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.path) }
                ?: throw IOException("Could not decode $file")
            preview = bitmap
            drawing = Drawing(bitmap.width.toFloat(), bitmap.height.toFloat())
        } catch (e: IOException) {
            Log.w("CameraSample", "Could not open $uri to edit", e)
            Toast.makeText(context, "This picture could not be edited", Toast.LENGTH_LONG).show()
            onClose()
        }
    }
    // Each view keeps its own steps to undo, so every tool's view stays, and only the chosen
    // tool's shows and takes touches.
    SideEffect {
        val cropping = tool == Tool.CROP
        cropView?.visibility = if (cropping) View.VISIBLE else View.GONE
        drawingView?.visibility = if (cropping) View.GONE else View.VISIBLE
        overlayView?.visibility = if (cropping) View.GONE else View.VISIBLE
        overlayView?.isEnabled = tool == Tool.DRAW || tool == Tool.STICKERS
        filterView?.visibility = if (tool == Tool.FILTER) View.VISIBLE else View.GONE
    }

    /**
     * The edits as they stand: the crop's geometry, the filter, and the drawing with the stickers
     * over it, drawn at a size.
     */
    fun edits(crop: CropView, overlayWidth: Int, overlayHeight: Int): PictureEdits =
        PictureEdits.Builder(crop.edits)
            .setColorMatrix(filter)
            .setOverlay(overlayView!!.toBitmap(overlayWidth, overlayHeight, 0, drawing))
            .build()

    /**
     * Picks something out off the main thread, and shows it: any object where the app has
     * MediaPipe's interactive segmenter and its model, every subject where it has ML Kit's
     * subject segmentation, and people otherwise.
     */
    fun select(pick: (ObjectSelector) -> Selection?) {
        val picture = preview ?: return
        scope.launch {
            val picked = withContext(selecting) {
                val each = selector.get() ?: ObjectSelector(context, picture).also {
                    selector.set(it)
                }
                pick(each)
            }
            selection = picked
            if (picked == null) {
                Toast.makeText(context, "Nothing to select there", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Lifts what was picked onto a sticker where it lies, and moves to the stickers to place it.
     * What it leaves behind stays in the picture: filling that is a job for the app's own tools.
     */
    fun lift() {
        val picked = selection ?: return
        val overlays = overlayView ?: return
        scope.launch {
            val file = withContext(Dispatchers.IO) {
                File(context.cacheDir, "lifted-${System.currentTimeMillis()}.png").also { file ->
                    file.outputStream().use {
                        picked.cutout.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
            }
            val bounds = picked.bounds
            val sticker = overlays.addImage(Uri.fromFile(file), "image/png",
                PointF(bounds.exactCenterX(), bounds.exactCenterY()))
            overlays.updateOverlay(Overlay.Builder(sticker)
                .setSize(bounds.width().toFloat(), bounds.height().toFloat()).build())
            overlays.select(sticker.id)
            selection = null
            tool = Tool.STICKERS
        }
    }

    /** Writes the edited picture, files it in the gallery, and hands it on. */
    fun save() {
        val picture = preview ?: return
        val crop = cropView ?: return
        saving = true
        val scale = MAX_OVERLAY_SIDE / maxOf(picture.width, picture.height).toFloat()
        val edits = edits(crop, Math.round(picture.width * scale),
            Math.round(picture.height * scale))
        val output = File(context.cacheDir, "edited-${System.currentTimeMillis()}.jpg")
        scope.launch {
            val saved = try {
                val file = editPicture(context, uri, output, edits, PictureEditor.FORMAT_JPEG)
                withContext(Dispatchers.IO) { fileInGallery(context, file) }
            } catch (e: IOException) {
                Log.w("CameraSample", "Could not edit $uri", e)
                null
            }
            saving = false
            if (saved == null) {
                Toast.makeText(context, "This picture could not be edited", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, "Saved to the gallery", Toast.LENGTH_SHORT).show()
                onSaved(saved)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Edit") },
            navigationIcon = {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            },
            actions = {
                IconButton(enabled = canUndo, onClick = { history.undo() }) {
                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
                }
                IconButton(enabled = canRedo, onClick = { history.redo() }) {
                    Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo")
                }
                IconButton(enabled = preview != null && !saving, onClick = { save() }) {
                    Icon(Icons.Default.Check, contentDescription = "Save")
                }
            },
            // MainActivity's Scaffold already keeps the screen clear of the status bar.
            windowInsets = WindowInsets(0),
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1E1E1E)),
        )
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            val shown = preview
            if (shown != null) {
                if (tool != Tool.CROP) {
                    Image(
                        bitmap = shown.asImageBitmap(),
                        contentDescription = "The picture being edited",
                        contentScale = ContentScale.Fit,
                        colorFilter = filter?.let {
                            ColorMatrix.toColorFilter(it).asComposeColorFilter()
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                DrawingSurface(
                    modifier = Modifier.fillMaxSize(),
                    drawing = drawing,
                    brush = brush,
                    // A finger draws only with the drawing tool.
                    fingerDrawing = tool == Tool.DRAW,
                    onDrawingChanged = { drawing = it },
                    onView = {
                        drawingView = it
                        history.attach(it)
                    },
                )
                // Stickers and text over the ink; a touch that misses them draws.
                Overlays(
                    modifier = Modifier.fillMaxSize(),
                    canvasWidth = shown.width.toFloat(),
                    canvasHeight = shown.height.toFloat(),
                    dropTarget = true,
                    onSelectionChanged = { chosen = it },
                    onView = {
                        overlayView = it
                        history.attach(it)
                    },
                )
                Crop(
                    modifier = Modifier.fillMaxSize(),
                    picture = shown,
                    perspective = perspective,
                    onEditsChanged = { straighten = it.straightenDegrees },
                    onView = {
                        cropView = it
                        history.attach(it)
                    },
                )
                if (tool == Tool.SELECT) {
                    ObjectSelection(
                        modifier = Modifier.fillMaxSize(),
                        canvasWidth = shown.width.toFloat(),
                        canvasHeight = shown.height.toFloat(),
                        selection = selection,
                        onTap = { x, y -> select { it.selectAt(x, y) } },
                        onLoop = { loop -> select { it.selectWithin(loop) } },
                    )
                }
            }
            if (shown == null || saving) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
            contentAlignment = Alignment.Center,
        ) {
            // Stays while other tools show, as it holds the filter chosen and its steps to undo.
            FilterStrip(
                modifier = Modifier.fillMaxWidth(),
                picture = preview,
                onFilterSelected = { _, _, matrix -> filter = matrix },
                onView = {
                    filterView = it
                    history.attach(it)
                },
            )
            when (tool) {
                Tool.CROP -> Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { cropView?.rotate90(true) }) {
                        Icon(Icons.Default.RotateRight, contentDescription = "Turn")
                    }
                    IconButton(onClick = { cropView?.flipHorizontal() }) {
                        Icon(Icons.Default.Flip, contentDescription = "Flip")
                    }
                    Box {
                        IconButton(onClick = { choosingProportions = true }) {
                            Icon(Icons.Default.AspectRatio, contentDescription = "Proportions")
                        }
                        DropdownMenu(
                            expanded = choosingProportions,
                            onDismissRequest = { choosingProportions = false },
                        ) {
                            PROPORTIONS.forEach { (name, ratio) ->
                                DropdownMenuItem(text = { Text(name) }, onClick = {
                                    choosingProportions = false
                                    val view = cropView ?: return@DropdownMenuItem
                                    when (ratio.first) {
                                        0 -> view.setFreeAspectRatio()
                                        -1 -> view.setOriginalAspectRatio()
                                        else -> view.setAspectRatio(ratio.first, ratio.second)
                                    }
                                })
                            }
                        }
                    }
                    IconButton(onClick = {
                        if (cropView?.fitDocument() != true) {
                            Toast.makeText(context, "No page found", Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Icon(Icons.Default.DocumentScanner, contentDescription = "Square up the page")
                    }
                    IconToggleButton(checked = perspective, onCheckedChange = { perspective = it }) {
                        Icon(Icons.Default.CropFree, contentDescription = "Drag the corners")
                    }
                    Slider(
                        modifier = Modifier.weight(1f),
                        value = straighten,
                        valueRange = -45f..45f,
                        onValueChange = {
                            straighten = it
                            cropView?.straightenDegrees = it
                        },
                    )
                }
                Tool.FILTER -> {}
                Tool.DRAW -> BrushPanel(
                    modifier = Modifier.fillMaxWidth(),
                    brush = brush,
                    onBrushChange = { brush = it },
                )
                Tool.STICKERS -> Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    stickers.forEach { (sticker, mimeType, thumbnail) ->
                        Image(
                            bitmap = thumbnail.asImageBitmap(),
                            contentDescription = "Add a sticker",
                            modifier = Modifier.size(48.dp).padding(4.dp)
                                .clickable { overlayView?.addImage(sticker, mimeType, null) },
                        )
                    }
                    IconButton(onClick = { askingText = true }) {
                        Icon(Icons.Default.TextFields, contentDescription = "Add text")
                    }
                }
                Tool.SELECT -> Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { select { it.selectSubjects() } }) {
                        Icon(Icons.Default.AutoAwesome, contentDescription = "Select every subject")
                    }
                    IconButton(enabled = selection != null, onClick = { lift() }) {
                        Icon(Icons.Default.FlipToFront, contentDescription = "Lift onto a sticker")
                    }
                }
            }
        }
        TabRow(selectedTabIndex = tool.ordinal, containerColor = Color(0xFF1E1E1E)) {
            Tool.entries.forEach { each ->
                Tab(
                    selected = tool == each,
                    onClick = {
                        val picture = preview
                        val crop = cropView
                        if (each == Tool.CROP && picture != null && crop != null
                            && overlayView != null) {
                            // The frame crops what will be saved: the view draws the filter and
                            // the drawing and stickers over the picture, keeping its steps to
                            // undo, and finds a page beneath them.
                            crop.edits = edits(crop, picture.width, picture.height)
                        }
                        if (each != Tool.SELECT) {
                            selection = null
                        }
                        tool = each
                    },
                    icon = { Icon(each.icon, contentDescription = null) },
                    text = { Text(each.label) },
                )
            }
        }
    }

    if (askingText) {
        val editing = chosen?.takeIf { it.kind == Overlay.KIND_TEXT }
        var text by remember { mutableStateOf(editing?.text?.toString() ?: "") }
        AlertDialog(
            onDismissRequest = { askingText = false },
            text = {
                TextField(value = text, onValueChange = { text = it }, singleLine = true,
                    placeholder = { Text("Words to add") })
            },
            confirmButton = {
                TextButton(onClick = {
                    askingText = false
                    val words = text.trim()
                    if (words.isNotEmpty()) {
                        if (editing != null) {
                            overlayView?.updateOverlay(Overlay.Builder(editing).setText(words).build())
                        } else {
                            overlayView?.addText(words, Color.White.toArgb())
                        }
                    }
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { askingText = false }) { Text("Cancel") } },
        )
    }
}

/** Copies a picture into the gallery's Pictures, returning where it went, or null. */
private fun fileInGallery(context: Context, file: File): Uri? {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        if (Build.VERSION.SDK_INT >= 29) {
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
        } else {
            val pictures = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES)
            put(MediaStore.Images.Media.DATA, File(pictures, file.name).absolutePath)
        }
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
    return try {
        val out = resolver.openOutputStream(uri) ?: throw IOException("No stream for $uri")
        out.use { file.inputStream().use { input -> input.copyTo(it) } }
        uri
    } catch (e: IOException) {
        Log.w("CameraSample", "Could not file $file in the gallery", e)
        resolver.delete(uri, null, null)
        null
    } finally {
        file.delete()
    }
}
