package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.when;

import android.content.Intent;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.IntentCompat;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.List;

/**
 * Joining a Wi-Fi network from a code: the system's panel that saves it, filled in, where there
 * is one, and Wi-Fi settings otherwise.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class BarcodeWifiTest {
    @Test
    public void aWpaNetworkIsOfferedFilledIn() {
        Intent intent = wifi("Cafe", "espresso42",
                Barcode.WiFi.EncryptionType.WPA).createJoinIntent();
        assertNotNull(intent);
        if (Build.VERSION.SDK_INT < 30) {
            assertEquals(Settings.ACTION_WIFI_SETTINGS, intent.getAction());
            return;
        }
        assertEquals(Settings.ACTION_WIFI_ADD_NETWORKS, intent.getAction());
        WifiNetworkSuggestion network = only(intent);
        assertEquals("Cafe", network.getSsid());
        assertEquals("espresso42", network.getPassphrase());
    }

    @Test
    @Config(sdk = 37)
    public void anOpenNetworkIsOfferedWithNoPassword() {
        Intent intent = wifi("Library", null, Barcode.WiFi.EncryptionType.OPEN)
                .createJoinIntent();
        assertNotNull(intent);
        assertEquals(Settings.ACTION_WIFI_ADD_NETWORKS, intent.getAction());
        WifiNetworkSuggestion network = only(intent);
        assertEquals("Library", network.getSsid());
        assertNull(network.getPassphrase());
    }

    /** The panel can't save a WEP network, so the user is taken to Wi-Fi settings instead. */
    @Test
    @Config(sdk = 37)
    public void aWepNetworkOpensWifiSettings() {
        Intent intent = wifi("Old router", "abcde", Barcode.WiFi.EncryptionType.WEP)
                .createJoinIntent();
        assertNotNull(intent);
        assertEquals(Settings.ACTION_WIFI_SETTINGS, intent.getAction());
    }

    /** A password the system refuses, too short for WPA, goes to Wi-Fi settings too. */
    @Test
    @Config(sdk = 37)
    public void aPasswordTheSystemRefusesOpensWifiSettings() {
        Intent tooShort = wifi("Cafe", "short", Barcode.WiFi.EncryptionType.WPA)
                .createJoinIntent();
        assertNotNull(tooShort);
        assertEquals(Settings.ACTION_WIFI_SETTINGS, tooShort.getAction());
        Intent missing = wifi("Cafe", null, Barcode.WiFi.EncryptionType.WPA).createJoinIntent();
        assertNotNull(missing);
        assertEquals(Settings.ACTION_WIFI_SETTINGS, missing.getAction());
    }

    @Test
    public void aNetworkWithNoNameHasNothingToJoin() {
        assertNull(wifi(null, "espresso42", Barcode.WiFi.EncryptionType.WPA).createJoinIntent());
        assertNull(wifi("", "espresso42", Barcode.WiFi.EncryptionType.WPA).createJoinIntent());
    }

    private static WifiNetworkSuggestion only(Intent intent) {
        List<WifiNetworkSuggestion> networks = IntentCompat.getParcelableArrayListExtra(intent,
                Settings.EXTRA_WIFI_NETWORK_LIST, WifiNetworkSuggestion.class);
        assertNotNull(networks);
        assertEquals(1, networks.size());
        return networks.get(0);
    }

    /** A code's network, as ML Kit reads it. */
    private static Barcode.WiFi wifi(String ssid, String password, int encryption) {
        com.google.mlkit.vision.barcode.common.Barcode code =
                Mockito.mock(com.google.mlkit.vision.barcode.common.Barcode.class);
        com.google.mlkit.vision.barcode.common.Barcode.WiFi network =
                Mockito.mock(com.google.mlkit.vision.barcode.common.Barcode.WiFi.class);
        when(network.getSsid()).thenReturn(ssid);
        when(network.getPassword()).thenReturn(password);
        when(network.getEncryptionType()).thenReturn(encryption);
        when(code.getWifi()).thenReturn(network);
        Barcode.WiFi wifi = new Barcode(code).getWifi();
        assertNotNull(wifi);
        return wifi;
    }
}
