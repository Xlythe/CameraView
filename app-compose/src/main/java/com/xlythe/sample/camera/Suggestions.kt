package com.xlythe.sample.camera

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContactPage
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xlythe.view.camera.Barcode
import com.xlythe.view.camera.Suggestion

/**
 * What the camera noticed while framing, shown as phone cameras show it: an outline on each
 * code or page, and a chip offering the first code's action, or the first page's. [onScan]
 * takes a picture for a document, which the viewer can then crop square.
 */
@Composable
fun SuggestionOverlay(suggestions: List<Suggestion>, onScan: () -> Unit,
        modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val outline = MaterialTheme.colorScheme.primary
    Box(modifier = modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            for (suggestion in suggestions) {
                val corners = suggestion.corners
                val path = Path().apply {
                    moveTo(corners[0].x, corners[0].y)
                    for (i in 1 until corners.size) lineTo(corners[i].x, corners[i].y)
                    close()
                }
                drawPath(path, outline, style = Stroke(width = 3.dp.toPx()))
            }
        }
        // The chip offers the first code, whose action is the most specific, or else the first
        // page; it changes without flicker, since the stream only says something new when
        // something comes, goes or moves.
        val first = suggestions.firstOrNull { it.kind == Suggestion.BARCODE }
            ?: suggestions.firstOrNull()
        AnimatedContent(
            targetState = first?.let { actionFor(context, it, onScan) },
            transitionSpec = {
                (fadeIn() + slideInVertically { it / 2 }) togetherWith
                    (fadeOut() + slideOutVertically { it / 2 })
            },
            contentKey = { it?.label },
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            label = "suggestion"
        ) { action ->
            if (action != null) {
                AssistChip(
                    onClick = action.run,
                    label = {
                        Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 260.dp))
                    },
                    leadingIcon = { Icon(action.icon, contentDescription = null) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        labelColor = MaterialTheme.colorScheme.onSurface,
                        leadingIconContentColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        }
    }
}

/** What the chip says and does for one suggestion. */
data class SuggestedAction(val label: String, val icon: ImageVector, val run: () -> Unit)

/** The action a suggestion offers: open what a code holds, or scan a document. */
fun actionFor(context: Context, suggestion: Suggestion, onScan: () -> Unit): SuggestedAction {
    if (suggestion.kind == Suggestion.DOCUMENT) {
        return when (suggestion.documentType) {
            Suggestion.DOCUMENT_RECEIPT ->
                SuggestedAction("Scan receipt", Icons.Default.Receipt, onScan)
            Suggestion.DOCUMENT_CARD ->
                SuggestedAction("Scan card", Icons.Default.ContactPage, onScan)
            else -> SuggestedAction("Scan document", Icons.Default.Description, onScan)
        }
    }
    val barcode = suggestion.barcode ?: return copyAction(context, "")
    val url = barcode.url?.url
    val wifi = barcode.wifi
    val phone = barcode.phone?.number
    val email = barcode.email?.address
    val sms = barcode.sms
    val geo = barcode.geoPoint
    val contact = barcode.contactInfo
    return when {
        url != null -> SuggestedAction(Uri.parse(url).host ?: url, Icons.Default.Link) {
            start(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
        wifi?.ssid != null -> SuggestedAction("Join ${wifi.ssid}", Icons.Default.Wifi) {
            // The network's password is copied for the system's Wi-Fi panel to take.
            wifi.password?.let { copy(context, it) }
            start(context, Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI
                else Settings.ACTION_WIFI_SETTINGS))
        }
        phone != null -> SuggestedAction("Call $phone", Icons.Default.Phone) {
            start(context, Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")))
        }
        email != null -> SuggestedAction(email, Icons.Default.Email) {
            start(context, Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$email")))
        }
        sms?.phoneNumber != null -> SuggestedAction("Text ${sms.phoneNumber}", Icons.Default.Sms) {
            start(context, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${sms.phoneNumber}"))
                .putExtra("sms_body", sms.message))
        }
        geo != null -> SuggestedAction("Map ${geo.lat}, ${geo.lng}", Icons.Default.Place) {
            start(context, Intent(Intent.ACTION_VIEW, Uri.parse("geo:${geo.lat},${geo.lng}")))
        }
        contact != null -> SuggestedAction(contact.name?.formattedName ?: "Add contact",
            Icons.Default.ContactPage) {
            start(context, Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
                .putExtra(ContactsContract.Intents.Insert.NAME, contact.name?.formattedName)
                .putExtra(ContactsContract.Intents.Insert.COMPANY, contact.organization)
                .putExtra(ContactsContract.Intents.Insert.PHONE,
                    contact.phones.firstOrNull()?.number)
                .putExtra(ContactsContract.Intents.Insert.EMAIL,
                    contact.emails.firstOrNull()?.address))
        }
        else -> copyAction(context, barcode.displayValue ?: barcode.rawValue ?: "")
    }
}

private fun copyAction(context: Context, text: String) =
    SuggestedAction(text.ifEmpty { "Copy" }, Icons.Default.ContentCopy) {
        copy(context, text)
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

private fun copy(context: Context, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(ClipData.newPlainText("Scanned", text))
}

private fun start(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Nothing here can open that", Toast.LENGTH_SHORT).show()
    }
}
