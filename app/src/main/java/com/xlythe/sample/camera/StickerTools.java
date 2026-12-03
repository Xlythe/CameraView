package com.xlythe.sample.camera;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Color;
import android.net.Uri;
import android.widget.EditText;
import android.widget.ImageButton;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RawRes;
import androidx.appcompat.app.AlertDialog;

import com.xlythe.view.camera.edit.Overlay;
import com.xlythe.view.camera.edit.OverlayView;

/**
 * The sticker row the picture and video editors share: the sample's own stickers, our art, each
 * added with a tap or dragged on with a long press, and text to add or to change.
 */
final class StickerTools {
    private StickerTools() {}

    /** A sticker on the row: a tap adds it, and a long press drags it onto the picture. */
    @MainThread
    static void setUpSticker(@NonNull ImageButton button, @RawRes int raw,
            @NonNull String mimeType, @NonNull OverlayView overlays) {
        Resources resources = button.getResources();
        Uri uri = new Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(button.getContext().getPackageName())
                .appendPath(resources.getResourceTypeName(raw))
                .appendPath(resources.getResourceEntryName(raw))
                .build();
        button.setImageURI(uri);
        button.setImageTintList(null);
        button.setOnClickListener(v -> overlays.addImage(uri, mimeType, null));
        button.setOnLongClickListener(v -> OverlayView.startDrag(v, uri, mimeType));
    }

    /** Asks for text to add, or to put in place of the chosen text. */
    @MainThread
    static void editText(@NonNull Context context, @NonNull OverlayView overlays) {
        Overlay chosen = null;
        for (Overlay overlay : overlays.getOverlays()) {
            if (overlay.getId().equals(overlays.getSelectedId())
                    && overlay.getKind() == Overlay.KIND_TEXT) {
                chosen = overlay;
            }
        }
        Overlay editing = chosen;
        EditText input = new EditText(context);
        input.setHint(R.string.editor_text_hint);
        input.setSingleLine(true);
        if (editing != null && editing.getText() != null) {
            input.setText(editing.getText());
        }
        new AlertDialog.Builder(context)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    String text = input.getText().toString().trim();
                    if (text.isEmpty() || !overlays.isAttachedToWindow()) {
                        return;
                    }
                    if (editing != null) {
                        overlays.updateOverlay(new Overlay.Builder(editing).setText(text)
                                .build());
                    } else {
                        overlays.addText(text, Color.WHITE);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
