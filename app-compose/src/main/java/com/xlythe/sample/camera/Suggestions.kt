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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContactPage
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PersonAdd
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
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextEntities
import com.xlythe.view.camera.text.TextEntity
import com.xlythe.view.camera.text.TextIntents

/**
 * What the camera noticed while framing, shown as phone cameras show it: an outline on each
 * code, page or text, and chips offering the two most useful actions: a code's, then joining
 * the Wi-Fi network a sticker names or adding a business card as a contact, then scanning a page,
 * then copying text. [onScan] takes a picture for a document, which the viewer can then crop
 * square.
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
        // The chips change without flicker, since the stream only says something new when
        // something comes, goes or moves.
        AnimatedContent(
            targetState = actionsFor(context, suggestions, onScan).take(2),
            transitionSpec = {
                (fadeIn() + slideInVertically { it / 2 }) togetherWith
                    (fadeOut() + slideOutVertically { it / 2 })
            },
            contentKey = { actions -> actions.map { it.label } },
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            label = "suggestion"
        ) { actions ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (action in actions) {
                    AssistChip(
                        onClick = action.run,
                        label = {
                            Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 200.dp))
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
}

/** What the chip says and does for one suggestion. */
data class SuggestedAction(val label: String, val icon: ImageVector, val run: () -> Unit)

/**
 * The actions what's in view offers, the most useful first: a code's, whose is the most
 * specific; a Wi-Fi network's or a business card's; a page's; then text to copy. Two that say the
 * same are one.
 */
fun actionsFor(context: Context, suggestions: List<Suggestion>,
        onScan: () -> Unit): List<SuggestedAction> =
    suggestions.sortedBy { rank(it) }.map { actionFor(context, it, onScan) }.distinctBy { it.label }

/** Where a suggestion's action goes among the chips, lowest first. */
private fun rank(suggestion: Suggestion): Int = when (suggestion.kind) {
    Suggestion.BARCODE -> 0
    Suggestion.TEXT -> if (suggestion.wifiNetwork != null ||
        suggestion.documentType == Suggestion.DOCUMENT_CARD) 1 else 3
    else -> 2
}

/**
 * The action a suggestion offers: open what a code holds, scan a document, or join the network
 * text names, add the card it's on as a contact, or copy it.
 */
fun actionFor(context: Context, suggestion: Suggestion, onScan: () -> Unit): SuggestedAction {
    if (suggestion.kind == Suggestion.TEXT) {
        val text = suggestion.text ?: return copyAction(context, "")
        val wifi = suggestion.wifiNetwork
        return when {
            wifi != null -> SuggestedAction("Join ${wifi.ssid}", Icons.Default.Wifi) {
                start(context, wifi.createJoinIntent())
            }
            suggestion.documentType == Suggestion.DOCUMENT_CARD ->
                SuggestedAction("Add contact", Icons.Default.PersonAdd) {
                    addContact(context, text)
                }
            else -> SuggestedAction("Copy text", Icons.Default.ContentCopy) {
                copy(context, text.text)
                Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
    }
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

/**
 * Opens a new contact filled in from a business card. Where the app adds ML Kit's entity
 * extraction, it finds the card's numbers and addresses, the first time downloading its model
 * for the language. Without it, the card's lines still give the name and the notes.
 */
private fun addContact(context: Context, card: RecognizedText) {
    TextEntities.extract(card.text, object : TextEntities.Callback {
        override fun onEntitiesFound(entities: List<TextEntity>) {
            start(context, TextIntents.newContact(card, entities, null))
        }

        override fun onFailure() {
            start(context, TextIntents.newContact(card, emptyList(), null))
        }
    })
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
