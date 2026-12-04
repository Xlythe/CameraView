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

/** The actions the camera screen offers on what the camera notices while framing. */
private const val ACTION_OPEN = 1
private const val ACTION_JOIN = 2
private const val ACTION_SCAN = 3

/**
 * Offers what phone cameras offer on what they notice: Open for a link's code, Join for a Wi-Fi
 * network's, and Scan for a document. The camera draws each beside the thing, with its icon; the
 * title is what a screen reader says.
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
    ACTION_JOIN -> {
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
    else -> false
}

private fun start(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Nothing here can open that", Toast.LENGTH_SHORT).show()
    }
}
