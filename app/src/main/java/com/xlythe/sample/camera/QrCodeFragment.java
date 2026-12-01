package com.xlythe.sample.camera;

import static com.xlythe.sample.camera.MainActivity.TAG;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.CameraView;

import java.util.List;

/**
 * QrCodeFragment demonstrates integrated barcode and QR code scanning using CameraView.
 * The library abstracts ML Kit barcode scanning directly into the camera lifecycle.
 */
public class QrCodeFragment extends CameraFragment {
    private CameraView mCameraView;
    private View mSuggestionCard;
    private TextView mSuggestionText;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_qr_code, container, false);
        mCameraView = view.findViewById(R.id.camera);
        mSuggestionCard = view.findViewById(R.id.suggestion_card);
        mSuggestionText = view.findViewById(R.id.suggestion_text);
        view.findViewById(R.id.suggestion_close).setOnClickListener(v -> closeSuggestion());
        return view;
    }

    /**
     * Triggered when the camera successfully opens.
     * We start the barcode scanner. The highlight follows every code it finds, and chooses one
     * once it holds still or is tapped; that's when the suggestion card shows. The card goes
     * when the code is put back.
     */
    @SuppressLint("MissingPermission")
    @Override
    public void onCameraOpened() {
        if (Build.VERSION.SDK_INT >= 19) {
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
                public void onBarcodeDismissed(@NonNull Barcode barcode) {
                    // Put back by a tap beside it, or by the card closing.
                    mSuggestionCard.setVisibility(View.GONE);
                }
            }, Barcode.Format.ALL_FORMATS);
        }
    }

    /** Offers what can be done with the chosen code. */
    private void showSuggestion(@NonNull Barcode barcode) {
        Barcode.UrlBookmark url = barcode.getUrl();
        Barcode.WiFi wifi = barcode.getWifi();
        Barcode.Phone phone = barcode.getPhone();
        Barcode.Email email = barcode.getEmail();
        Barcode.Sms sms = barcode.getSms();
        Barcode.GeoPoint geo = barcode.getGeoPoint();
        String text = barcode.getDisplayValue() != null ? barcode.getDisplayValue() : barcode.getRawValue();

        Runnable action = null;
        if (url != null && url.getUrl() != null) {
            mSuggestionText.setText("Open URL: " + url.getUrl());
            action = () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(url.getUrl())));
        } else if (wifi != null && wifi.getSsid() != null) {
            mSuggestionText.setText("Connect Wi-Fi: " + wifi.getSsid());
            action = () -> Toast.makeText(requireContext(), "Connecting to Wi-Fi: " + wifi.getSsid(), Toast.LENGTH_SHORT).show();
        } else if (phone != null && phone.getNumber() != null) {
            mSuggestionText.setText("Call: " + phone.getNumber());
            action = () -> open(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + phone.getNumber())));
        } else if (email != null && email.getAddress() != null) {
            mSuggestionText.setText("Email: " + email.getAddress());
            action = () -> open(new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + email.getAddress())));
        } else if (sms != null && sms.getPhoneNumber() != null) {
            mSuggestionText.setText("SMS: " + sms.getPhoneNumber());
            action = () -> open(new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + sms.getPhoneNumber())));
        } else if (geo != null) {
            mSuggestionText.setText("Location: " + geo.getLat() + ", " + geo.getLng());
            action = () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + geo.getLat() + "," + geo.getLng())));
        } else if (text != null) {
            mSuggestionText.setText("Search: " + text);
            action = () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(text))));
        } else {
            mSuggestionText.setText("Barcode detected");
        }

        Runnable chosen = action;
        mSuggestionCard.setOnClickListener(chosen == null ? null : v -> {
            chosen.run();
            closeSuggestion();
        });
        mSuggestionCard.setVisibility(View.VISIBLE);
    }

    /** Puts the lifted code back into the viewfinder, which closes the card. */
    private void closeSuggestion() {
        mCameraView.dismissBarcode();
    }

    private void open(@NonNull Intent intent) {
        try {
            startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Nothing can open " + intent, e);
        }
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
