package com.xlythe.sample.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings
import com.xlythe.view.camera.Barcode

/** The action that suits what a code holds: open its link, call its number, and so on. */
private const val ACTION_PRIMARY = Menu.FIRST

/** Copies what a code says. */
private const val ACTION_COPY = Menu.FIRST + 1

/** Shares what a code says. */
private const val ACTION_SHARE = Menu.FIRST + 2

/** Behind the hint and the card, dark enough that white reads over a white scene. */
private val ControlFill = Color(0x8C000000)

/**
 * Scans codes, as a scanner app does: the library's barcode highlight follows each code it finds
 * and lifts the one that holds still, or is tapped, with round actions beside it. A card says what
 * the lifted code holds.
 */
@Composable
fun ScanScreen() {
    val context = LocalContext.current
    // Counts the user's answers, so the check below runs again after each.
    var answers by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { answers++ }
    LaunchedEffect(Unit) { launcher.launch(Manifest.permission.CAMERA) }
    key(answers) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED) {
            Scanner()
        }
    }
}

@RequiresPermission(Manifest.permission.CAMERA)
@Composable
private fun Scanner() {
    val context = LocalContext.current
    val settings = rememberCameraSettings { barcodeHighlightEnabled = true }
    val controller = rememberCameraController()
    // The code the highlight lifted, or null.
    var chosen by remember { mutableStateOf<Barcode?>(null) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Camera(
            settings = settings,
            controller = controller,
            modifier = Modifier.fillMaxSize(),
            onCameraOpened = {
                controller.enterBarcodeScanner(
                    listener = {},
                    onBarcodeChosen = { chosen = it },
                    onBarcodeDismissed = { chosen = null },
                    onCreateBarcodeActions = { barcode, menu -> addActions(barcode, menu) },
                    onBarcodeActionClicked = { barcode, item ->
                        onAction(context, barcode, item).also { controller.dismissBarcode() }
                    },
                    Barcode.Format.ALL_FORMATS,
                )
            },
            onCameraClosed = { chosen = null },
        )
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
            Text(
                "Point at a code",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.TopCenter).clip(RoundedCornerShape(16.dp))
                    .background(ControlFill).padding(horizontal = 16.dp, vertical = 8.dp),
            )
            chosen?.let { barcode ->
                Row(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp)).background(ControlFill)
                        .padding(start = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text(barcode).orEmpty(), color = Color.White, maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f).padding(vertical = 16.dp))
                    IconButton(onClick = { controller.dismissBarcode() }) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                    }
                }
            }
        }
    }
}

/** What a code says, as it reads. */
private fun text(barcode: Barcode): String? = barcode.displayValue ?: barcode.rawValue

/** Offers the action that suits what a code holds, then copying and sharing it. */
private fun addActions(barcode: Barcode, menu: Menu) {
    val url = barcode.url?.url
    val wifi = barcode.wifi?.ssid
    val phone = barcode.phone?.number
    val email = barcode.email?.address
    val sms = barcode.sms?.phoneNumber
    val geo = barcode.geoPoint
    val text = text(barcode)
    fun primary(title: String, @DrawableRes icon: Int, intent: Intent?) {
        menu.add(Menu.NONE, ACTION_PRIMARY, 0, title).setIcon(icon).setIntent(intent)
    }
    when {
        url != null -> primary("Open link", R.drawable.ic_open_in_new,
            Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        // Joining is the app's to do, in onAction.
        wifi != null -> primary("Join Wi-Fi network", R.drawable.ic_wifi, null)
        phone != null -> primary("Call", R.drawable.ic_call,
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")))
        email != null -> primary("Send email", R.drawable.ic_email,
            Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$email")))
        sms != null -> primary("Send a message", R.drawable.ic_sms,
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$sms")))
        geo != null -> primary("Show on a map", R.drawable.ic_place,
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:${geo.lat},${geo.lng}")))
        text != null -> primary("Search", R.drawable.ic_search,
            Intent(Intent.ACTION_VIEW,
                Uri.parse("https://www.google.com/search?q=${Uri.encode(text)}")))
    }
    if (text != null) {
        menu.add(Menu.NONE, ACTION_COPY, 1, "Copy").setIcon(R.drawable.ic_content_copy)
        menu.add(Menu.NONE, ACTION_SHARE, 2, "Share").setIcon(R.drawable.ic_share)
            .setIntent(Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
                null))
    }
}

/**
 * Takes an action on a code. Copying and joining a network are handled here; the rest open what
 * their intents name, which the library starts.
 */
private fun onAction(context: Context, barcode: Barcode, item: MenuItem): Boolean {
    if (item.itemId == ACTION_COPY) {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(null, text(barcode)))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
        return true
    }
    val wifi = barcode.wifi?.ssid
    if (item.itemId == ACTION_PRIMARY && item.intent == null && wifi != null) {
        Toast.makeText(context, "Joining $wifi", Toast.LENGTH_SHORT).show()
        return true
    }
    return false
}
