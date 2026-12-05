package com.xlythe.sample.camera;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.CameraView;

import java.util.List;

/**
 * A scanner, as a scanner app has. CameraFragment opens the camera; the library's barcode
 * highlight follows each code it finds and lifts the one that holds still, or is tapped, with
 * round actions beside it, and the card says what the lifted code holds.
 */
public class QrCodeFragment extends CameraFragment {
    /** The action that suits what a code holds: open its link, call its number, and so on. */
    private static final int ACTION_PRIMARY = Menu.FIRST;
    /** Copies what a code says. */
    private static final int ACTION_COPY = Menu.FIRST + 1;
    /** Shares what a code says. */
    private static final int ACTION_SHARE = Menu.FIRST + 2;

    /** The camera, which scans and draws the highlight. */
    private CameraView mCameraView;

    /** Says what the lifted code holds. */
    private View mSuggestionCard;

    /** The card's text. */
    private TextView mSuggestionText;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_qr_code, container, false);
        mCameraView = view.findViewById(R.id.camera);
        mSuggestionCard = view.findViewById(R.id.suggestion_card);
        mSuggestionText = view.findViewById(R.id.suggestion_text);
        view.findViewById(R.id.suggestion_close).setOnClickListener(v -> closeSuggestion());
        // The preview runs under the system bars; the hint and the card stay clear of them.
        View controls = view.findViewById(R.id.scan_controls);
        int padding = controls.getPaddingLeft();
        ViewCompat.setOnApplyWindowInsetsListener(controls, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(padding + insets.left, padding + insets.top,
                    padding + insets.right, padding + insets.bottom);
            return windowInsets;
        });
        return view;
    }

    /**
     * Triggered when the camera successfully opens.
     * We start the barcode scanner. The highlight follows every code it finds, and chooses one
     * once it holds still or is tapped. That's when the card says what the code holds, and the
     * actions for it float beside the code itself. Both go when the code is put back.
     */
    @Override
    public void onCameraOpened() {
        // CameraFragment showed the camera once it was granted, but it can be revoked while the
        // app is in the background.
        if (Build.VERSION.SDK_INT >= 19 && ContextCompat.checkSelfPermission(requireContext(),
                Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            mCameraView.enterBarcodeScanner(new CameraView.BarcodeDetectorListener() {
                @Override
                public void onBarcodeFound(List<Barcode> barcodes) {
                    // The highlight draws what's found; the card waits for a code to be chosen.
                }

                @Override
                public void onBarcodeChosen(@NonNull Barcode barcode) {
                    showSuggestion(barcode);
                }

                @Override
                public void onCreateBarcodeActions(@NonNull Barcode barcode, @NonNull Menu menu) {
                    addActions(barcode, menu);
                }

                @Override
                public boolean onBarcodeActionClicked(@NonNull Barcode barcode, @NonNull MenuItem item) {
                    return onAction(barcode, item);
                }

                @Override
                public void onBarcodeDismissed(@NonNull Barcode barcode) {
                    // Put back by a tap beside it, by an action, or by the card closing.
                    mSuggestionCard.setVisibility(View.GONE);
                }
            }, Barcode.Format.ALL_FORMATS);
        }
    }

    /** Says what the chosen code holds. */
    private void showSuggestion(@NonNull Barcode barcode) {
        String text = text(barcode);
        mSuggestionText.setText(text != null ? text : "");
        mSuggestionCard.setVisibility(text != null ? View.VISIBLE : View.GONE);
    }

    /** Offers the action that suits what the code holds, then copying and sharing it. */
    private void addActions(@NonNull Barcode barcode, @NonNull Menu menu) {
        Barcode.UrlBookmark url = barcode.getUrl();
        Barcode.WiFi wifi = barcode.getWifi();
        Barcode.Phone phone = barcode.getPhone();
        Barcode.Email email = barcode.getEmail();
        Barcode.Sms sms = barcode.getSms();
        Barcode.GeoPoint geo = barcode.getGeoPoint();
        String text = text(barcode);

        if (url != null && url.getUrl() != null) {
            primary(menu, R.string.qr_action_open, R.drawable.ic_open_in_new,
                    new Intent(Intent.ACTION_VIEW, Uri.parse(url.getUrl())));
        } else if (wifi != null && wifi.getSsid() != null) {
            // Joining is the app's to do, in onAction.
            primary(menu, R.string.qr_action_wifi, R.drawable.ic_wifi, null);
        } else if (phone != null && phone.getNumber() != null) {
            primary(menu, R.string.qr_action_call, R.drawable.ic_call,
                    new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + phone.getNumber())));
        } else if (email != null && email.getAddress() != null) {
            primary(menu, R.string.qr_action_email, R.drawable.ic_email,
                    new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + email.getAddress())));
        } else if (sms != null && sms.getPhoneNumber() != null) {
            primary(menu, R.string.qr_action_sms, R.drawable.ic_sms,
                    new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + sms.getPhoneNumber())));
        } else if (geo != null) {
            primary(menu, R.string.qr_action_map, R.drawable.ic_place,
                    new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + geo.getLat() + "," + geo.getLng())));
        } else if (text != null) {
            primary(menu, R.string.qr_action_search, R.drawable.ic_search,
                    new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(text))));
        }

        if (text != null) {
            menu.add(Menu.NONE, ACTION_COPY, 1, R.string.qr_action_copy)
                    .setIcon(R.drawable.ic_content_copy);
            Intent share = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, text);
            menu.add(Menu.NONE, ACTION_SHARE, 2, R.string.qr_action_share)
                    .setIcon(R.drawable.ic_share)
                    .setIntent(Intent.createChooser(share, null));
        }
    }

    private static void primary(@NonNull Menu menu, @StringRes int title, @DrawableRes int icon, @Nullable Intent intent) {
        menu.add(Menu.NONE, ACTION_PRIMARY, 0, title).setIcon(icon).setIntent(intent);
    }

    /**
     * Takes an action on the chosen code, which then goes back. Copying and joining a network
     * are handled here; the rest open what their intents name, which the library starts.
     */
    private boolean onAction(@NonNull Barcode barcode, @NonNull MenuItem item) {
        closeSuggestion();
        if (item.getItemId() == ACTION_COPY) {
            ClipboardManager clipboard = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText(null, text(barcode)));
            Toast.makeText(requireContext(), R.string.qr_copied, Toast.LENGTH_SHORT).show();
            return true;
        }
        Barcode.WiFi wifi = barcode.getWifi();
        if (item.getItemId() == ACTION_PRIMARY && item.getIntent() == null && wifi != null) {
            Toast.makeText(requireContext(), getString(R.string.qr_joining_wifi, wifi.getSsid()), Toast.LENGTH_SHORT).show();
            return true;
        }
        return false;
    }

    /** What the code says, as it reads. */
    @Nullable
    private static String text(@NonNull Barcode barcode) {
        return barcode.getDisplayValue() != null ? barcode.getDisplayValue() : barcode.getRawValue();
    }

    /** Puts the lifted code back into the viewfinder, which closes the card. */
    private void closeSuggestion() {
        mCameraView.dismissBarcode();
    }

    /**
     * Triggered when the camera closes.
     * We cleanly exit the barcode scanner mode to unregister analyzer callbacks and free resources.
     */
    @Override
    public void onCameraClosed() {
        super.onCameraClosed();
        mSuggestionCard.setVisibility(View.GONE);

        if (Build.VERSION.SDK_INT >= 19) {
            mCameraView.exitBarcodeScanner();
        }
    }
}
