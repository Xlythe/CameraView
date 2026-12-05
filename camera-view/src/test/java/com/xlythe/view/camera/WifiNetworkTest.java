package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.net.wifi.WifiNetworkSuggestion;
import android.provider.Settings;

import com.xlythe.view.camera.text.RecognizedText;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Reading a Wi-Fi network from printed text, and offering to join it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class WifiNetworkTest {
    @Test
    public void aStickersLabelledLinesNameTheNetworkAndItsPassword() {
        WifiNetwork network = WifiNetwork.find(Arrays.asList(
                "Model AX-1800", "Wi-Fi Network: CameraView-Lab", "Password: framing-2026"));

        assertNotNull(network);
        assertEquals("CameraView-Lab", network.getSsid());
        assertEquals("framing-2026", network.getPassword());
    }

    @Test
    public void labelsPrintedInAColumnBesideTheirValuesGoTogetherInOrder() {
        WifiNetwork network = WifiNetwork.find(Arrays.asList(
                "SSID", "Password", "CameraView-Lab", "framing-2026"));

        assertEquals(new WifiNetwork("CameraView-Lab", "framing-2026"), network);
    }

    @Test
    public void aLabelOnALineOfItsOwnTakesTheNextLine() {
        WifiNetwork network = WifiNetwork.find(Arrays.asList(
                "Network name:", "CameraView-Lab", "Network key:", "framing-2026"));

        assertEquals(new WifiNetwork("CameraView-Lab", "framing-2026"), network);
    }

    @Test
    public void aNetworkWithNoPasswordIsOpen() {
        WifiNetwork network = WifiNetwork.find(Collections.singletonList("WiFi: CafeGuest"));

        assertNotNull(network);
        assertEquals("CafeGuest", network.getSsid());
        assertNull(network.getPassword());
    }

    @Test
    public void wordsThatCouldStartAnyLineNameNoNetworkWithoutAColonOrAPassword() {
        assertNull(WifiNetwork.find(Arrays.asList(
                "Network effects grow with every user", "Name the date and the place")));
        assertNull("a card's name is a person's",
                WifiNetwork.find(Arrays.asList("Name: Ada Example", "+1 650 555 0100")));
    }

    @Test
    public void aBareNameIsANetworksBesideAPassword() {
        WifiNetwork network = WifiNetwork.find(Arrays.asList("Name: HomeNet", "PW: 12345678"));

        assertEquals(new WifiNetwork("HomeNet", "12345678"), network);
    }

    @Test
    public void aSentenceIsNoNetworksName() {
        assertNull(WifiNetwork.find(Collections.singletonList(
                "Network: what follows here is far too long to be any network's name")));
    }

    @Test
    public void aBandAndQuotesAreLeftOutOfTheName() {
        WifiNetwork network = WifiNetwork.find(Arrays.asList(
                "SSID (5 GHz): “Lab-5G”", "WPA2 key = abcdefgh"));

        assertEquals(new WifiNetwork("Lab-5G", "abcdefgh"), network);
    }

    @Test
    public void theFirstNetworkNamedIsTheOneTaken() {
        WifiNetwork network = WifiNetwork.find(Arrays.asList(
                "SSID: Lab-2G", "Password: aaaaaaaa", "SSID: Lab-5G", "Password: bbbbbbbb"));

        assertEquals(new WifiNetwork("Lab-2G", "aaaaaaaa"), network);
    }

    @Test
    public void recognisedTextIsReadLineByLineAcrossItsBlocks() {
        RecognizedText text = new RecognizedText(Arrays.asList(
                block("SSID", "Password"), block("CameraView-Lab", "framing-2026")));

        assertEquals(new WifiNetwork("CameraView-Lab", "framing-2026"), WifiNetwork.find(text));
    }

    @Test
    @Config(sdk = 37)
    public void joiningOffersTheNetworkToTheSystemFilledIn() {
        Intent intent = new WifiNetwork("CameraView-Lab", "framing-2026").createJoinIntent();

        assertEquals(Settings.ACTION_WIFI_ADD_NETWORKS, intent.getAction());
        List<WifiNetworkSuggestion> networks =
                intent.getParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST);
        assertNotNull(networks);
        assertEquals(1, networks.size());
        assertEquals("CameraView-Lab", networks.get(0).getSsid());
        assertEquals("framing-2026", networks.get(0).getPassphrase());
    }

    @Test
    @Config(sdk = 37)
    public void anOpenNetworkIsOfferedWithoutAPassword() {
        Intent intent = new WifiNetwork("CafeGuest", null).createJoinIntent();

        assertEquals(Settings.ACTION_WIFI_ADD_NETWORKS, intent.getAction());
        ArrayList<WifiNetworkSuggestion> networks =
                intent.getParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST);
        assertNotNull(networks);
        assertNull(networks.get(0).getPassphrase());
    }

    @Test
    @Config(sdk = 37)
    public void aPasswordWpa2CannotTakeOpensWifiSettings() {
        assertEquals(Settings.ACTION_WIFI_SETTINGS,
                new WifiNetwork("Old", "abc").createJoinIntent().getAction());
    }

    @Test
    @Config(sdk = 29)
    public void belowApi30JoiningOpensWifiSettings() {
        Intent intent = new WifiNetwork("CameraView-Lab", "framing-2026").createJoinIntent();

        assertEquals(Settings.ACTION_WIFI_SETTINGS, intent.getAction());
        assertFalse(intent.hasExtra(Settings.EXTRA_WIFI_NETWORK_LIST));
    }

    @Test
    public void itsDescriptionLeavesThePasswordOut() {
        String described = new WifiNetwork("CameraView-Lab", "framing-2026").toString();

        assertTrue(described, described.contains("CameraView-Lab"));
        assertFalse(described, described.contains("framing-2026"));
    }

    /** A block of lines, its corners anywhere: they don't matter here. */
    private static RecognizedText.Block block(String... lines) {
        float[] corners = {0, 0, 100, 0, 100, 20, 0, 20};
        List<RecognizedText.Line> read = new ArrayList<>();
        for (String line : lines) {
            read.add(new RecognizedText.Line(line, corners, 0.9f, "en",
                    Collections.<RecognizedText.Word>emptyList()));
        }
        return new RecognizedText.Block(String.join("\n", lines), corners, 0.9f, "en", read);
    }
}
