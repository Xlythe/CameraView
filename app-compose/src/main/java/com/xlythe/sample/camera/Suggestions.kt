package com.xlythe.sample.camera

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import com.xlythe.view.camera.Suggestion
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextEntities
import com.xlythe.view.camera.text.TextEntity
import com.xlythe.view.camera.text.TextIntents

/** The actions the camera screen offers on what the camera notices while framing. */
private const val ACTION_OPEN = 1
private const val ACTION_JOIN = 2
private const val ACTION_SCAN = 3
private const val ACTION_ADD_CONTACT = 4

/**
 * Offers what phone cameras offer on what they notice: Open for a link's code, Join for a Wi-Fi
 * network's or a sticker's, Add contact for a business card, and Scan for a document. Text comes
 * with the system's own actions on its phone numbers, addresses and the like already in the menu,
 * after these. The camera draws each beside the thing, with its icon; the title is what a screen
 * reader says.
 */
fun addSuggestionActions(suggestion: Suggestion, menu: Menu) {
    when (suggestion.kind) {
        Suggestion.BARCODE -> {
            val barcode = suggestion.barcode ?: return
            val url = barcode.url?.url
            if (url != null) {
                // An item's intent is started when it's pressed, unless the app handles it first.
                menu.add(Menu.NONE, ACTION_OPEN, 0, R.string.suggestion_open)
                    .setIcon(R.drawable.ic_open_in_new)
                    .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } else if (barcode.wifi?.ssid != null) {
                menu.add(Menu.NONE, ACTION_JOIN, 0, R.string.suggestion_join)
                    .setIcon(R.drawable.ic_wifi)
            }
        }
        Suggestion.TEXT -> {
            val wifi = suggestion.wifiNetwork
            if (wifi != null) {
                menu.add(Menu.NONE, ACTION_JOIN, 0, R.string.suggestion_join)
                    .setIcon(R.drawable.ic_wifi)
                    .setIntent(wifi.createJoinIntent())
            } else if (suggestion.documentType == Suggestion.DOCUMENT_CARD) {
                menu.add(Menu.NONE, ACTION_ADD_CONTACT, 0, R.string.suggestion_add_contact)
                    .setIcon(R.drawable.ic_person_add)
            }
        }
        Suggestion.DOCUMENT -> menu.add(Menu.NONE, ACTION_SCAN, 0, R.string.suggestion_scan)
            .setIcon(R.drawable.ic_document_scanner)
    }
}

/**
 * Handles the actions [addSuggestionActions] offers that have no intent of their own. [onScan]
 * takes a picture of a document, which the viewer can then crop square.
 *
 * @return whether the action was handled here
 */
fun onSuggestionAction(context: Context, suggestion: Suggestion, item: MenuItem,
        onScan: () -> Unit): Boolean = when (item.itemId) {
    // A sticker's network is joined by the item's own intent.
    ACTION_JOIN -> if (suggestion.kind != Suggestion.BARCODE) false else {
        val wifi = suggestion.barcode?.wifi
        // The network's password is copied for the system's Wi-Fi panel to take.
        wifi?.password?.let { password ->
            context.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(wifi.ssid, password))
        }
        start(context, Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI
            else Settings.ACTION_WIFI_SETTINGS))
        true
    }
    ACTION_SCAN -> {
        onScan()
        true
    }
    ACTION_ADD_CONTACT -> {
        suggestion.text?.let { card -> addContact(context, card) }
        true
    }
    else -> false
}

/**
 * Opens a new contact filled in from a business card: its phone numbers and email addresses as the
 * system's text classifier finds them, which needs no download, and the rest of its lines.
 */
private fun addContact(context: Context, card: RecognizedText) {
    TextEntities.extract(context, card.text, object : TextEntities.Callback {
        override fun onEntitiesFound(entities: List<TextEntity>) =
            start(context, TextIntents.newContact(card, entities, null))

        override fun onFailure() = start(context, TextIntents.newContact(card, emptyList(), null))
    })
}

private fun start(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Nothing here can open that", Toast.LENGTH_SHORT).show()
    }
}
