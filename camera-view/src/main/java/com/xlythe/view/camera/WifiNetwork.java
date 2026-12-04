package com.xlythe.view.camera;

import android.content.Intent;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.text.RecognizedText;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Wi-Fi network printed as text, as on a router's sticker or a café's sign: its name and, where
 * it has one, its password. {@link Suggestion#getWifiNetwork()} gives the one read while a shot
 * is framed, and {@link #createJoinIntent()} offers to join it.
 */
public final class WifiNetwork {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.TAG;

    /** The shortest WPA passphrase a network can have. */
    private static final int MIN_PASSPHRASE = 8;

    /** The longest WPA passphrase a network can have. */
    private static final int MAX_PASSPHRASE = 63;

    /** The most bytes a network's name can have. */
    private static final int MAX_SSID_BYTES = 32;

    /** What a network's name is counted in. StandardCharsets would need API 19. */
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    /**
     * What may follow a label before its value: a band in brackets, as in "SSID (5 GHz)", then a
     * colon, an equals sign or a dash, which is captured, or nothing but a space; then the value,
     * captured too.
     */
    private static final String AFTER_LABEL =
            "(?:\\s*\\([^)]*\\))?\\s*([:=\\-\u2013])?\\s*(.*)$";

    /**
     * A password's label, tried before a network's, since "Network key" starts like
     * "Network".
     */
    private static final Pattern PASSWORD = Pattern.compile("^\\s*(?:"
            + "(?:wi-?fi|wlan|wpa2?|wpa2?-psk|network|security|wireless)\\s+(?:key|password)"
            + "|passwort|passphrase|password|pass|pwd|pw|key|psk"
            + ")\\b" + AFTER_LABEL, Pattern.CASE_INSENSITIVE);

    /** A label that can only be a network's name. */
    private static final Pattern SSID = Pattern.compile("^\\s*(?:"
            + "(?:wi-?fi|wlan|wireless)\\s+(?:network\\s+)?(?:name|ssid)"
            + "|(?:wi-?fi|wlan|wireless)\\s+network|network\\s+name|ssid"
            + ")\\b" + AFTER_LABEL, Pattern.CASE_INSENSITIVE);

    /**
     * A label that could start any line, such as "Network": a network's name only where a colon
     * or the like follows it, or a password is labelled too.
     */
    private static final Pattern MAYBE_SSID = Pattern.compile(
            "^\\s*(?:network|wi-?fi|wlan)\\b" + AFTER_LABEL, Pattern.CASE_INSENSITIVE);

    /**
     * "Name", which a business card or a form labels a person's with: a network's only where a
     * password is labelled too.
     */
    private static final Pattern NAME = Pattern.compile("^\\s*name\\b" + AFTER_LABEL,
            Pattern.CASE_INSENSITIVE);

    /** What a line labels, if anything. */
    @IntDef({NONE, NETWORK_LABEL, PASSWORD_LABEL})
    @Retention(RetentionPolicy.SOURCE)
    private @interface Label {}

    /** Not a label. */
    private static final int NONE = 0;

    /** A network name's label. */
    private static final int NETWORK_LABEL = 1;

    /** A password's label. */
    private static final int PASSWORD_LABEL = 2;

    /** The network's name. */
    @NonNull
    private final String mSsid;

    /** Its password, or null for an open network. */
    @Nullable
    private final String mPassword;

    WifiNetwork(@NonNull String ssid, @Nullable String password) {
        mSsid = ssid;
        mPassword = password == null || password.isEmpty() ? null : password;
    }

    /** The network's name, as printed. */
    @AnyThread
    @NonNull
    public String getSsid() {
        return mSsid;
    }

    /** Its password, as printed, or null where none is: an open network. */
    @AnyThread
    @Nullable
    public String getPassword() {
        return mPassword;
    }

    /**
     * An intent that offers to join this network, for {@code startActivity}.
     *
     * <p>From API 30 it opens the system's own panel that asks to save the network, with its name
     * and password filled in, and the device joins it once saved. The app needs no Wi-Fi
     * permission, and the user decides. A printed password is taken as WPA2's, as a router's
     * sticker gives it. Below API 30, and for a password WPA2 can't take, it opens Wi-Fi
     * settings, where the user picks the network and types the password.</p>
     */
    @AnyThread
    @NonNull
    public Intent createJoinIntent() {
        if (Build.VERSION.SDK_INT >= 30) {
            WifiNetworkSuggestion suggestion = suggestion(mSsid, mPassword);
            if (suggestion != null) {
                ArrayList<WifiNetworkSuggestion> networks = new ArrayList<>();
                networks.add(suggestion);
                return new Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                        .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, networks);
            }
        }
        return new Intent(Settings.ACTION_WIFI_SETTINGS);
    }

    /**
     * A network to offer the system, or null for a password it can't save: a WPA passphrase is
     * 8 to 63 characters, and some releases' builders don't check.
     */
    @RequiresApi(30)
    @VisibleForTesting
    @Nullable
    static WifiNetworkSuggestion suggestion(@NonNull String ssid, @Nullable String password) {
        WifiNetworkSuggestion.Builder builder = new WifiNetworkSuggestion.Builder().setSsid(ssid);
        try {
            if (password != null) {
                if (password.length() < MIN_PASSPHRASE || password.length() > MAX_PASSPHRASE) {
                    return null;
                }
                builder.setWpa2Passphrase(password);
            }
            return builder.build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            Log.w(TAG, "The system can't save the network " + ssid, e);
            return null;
        }
    }

    /**
     * The network that text names, or null if it names none.
     *
     * <p>A network's name is the line labelled "SSID", "Network name" or "Wi-Fi name"; or
     * "Network", "Wi-Fi" or "WLAN", which could start any line, when a colon follows the label
     * or a password is labelled too; or "Name", a person's on a business card, only when a
     * password is labelled too. Its password is the line labelled "Password",
     * "Key", "PW" or the like. A value follows its label on the same line or, where a label
     * stands alone, on the next line that isn't one: a sticker printed in two columns is read as
     * a column of labels and then a column of values, which go together in order. The first
     * network named is the one taken, and a name longer than a network's 32 bytes is no
     * name.</p>
     */
    @AnyThread
    @Nullable
    static WifiNetwork find(@NonNull RecognizedText text) {
        List<String> lines = new ArrayList<>();
        for (RecognizedText.Block block : text.getBlocks()) {
            for (RecognizedText.Line line : block.getLines()) {
                lines.add(line.getText());
            }
        }
        return find(lines);
    }

    /** The network these lines, in reading order, name, or null if they name none. */
    @VisibleForTesting
    @Nullable
    static WifiNetwork find(@NonNull List<String> lines) {
        boolean passwordLabelled = false;
        for (String line : lines) {
            if (PASSWORD.matcher(line).matches()) {
                passwordLabelled = true;
                break;
            }
        }
        String ssid = null;
        String password = null;
        // Labels standing alone, waiting for the lines after them to give their values.
        Deque<Integer> waiting = new ArrayDeque<>();
        for (String line : lines) {
            @Label int label = NONE;
            Matcher matcher = PASSWORD.matcher(line);
            if (matcher.matches()) {
                label = PASSWORD_LABEL;
            } else if ((matcher = SSID.matcher(line)).matches()) {
                label = NETWORK_LABEL;
            } else if ((matcher = MAYBE_SSID.matcher(line)).matches()
                    && (passwordLabelled || matcher.group(1) != null)) {
                label = NETWORK_LABEL;
            } else if (passwordLabelled && (matcher = NAME.matcher(line)).matches()) {
                label = NETWORK_LABEL;
            }
            String value;
            if (label == NONE) {
                if (waiting.isEmpty()) {
                    continue;
                }
                label = waiting.removeFirst();
                value = value(line);
            } else {
                value = value(matcher.group(2));
                if (value.isEmpty()) {
                    waiting.addLast(label);
                    continue;
                }
            }
            if (label == NETWORK_LABEL && ssid == null && isSsid(value)) {
                ssid = value;
            } else if (label == PASSWORD_LABEL && password == null
                    && value.length() <= MAX_PASSPHRASE) {
                password = value;
            }
        }
        return ssid == null ? null : new WifiNetwork(ssid, password);
    }

    /** Whether a value could be a network's name: 1 to 32 bytes, so not a sentence. */
    private static boolean isSsid(@NonNull String value) {
        int bytes = value.getBytes(UTF_8).length;
        return bytes > 0 && bytes <= MAX_SSID_BYTES;
    }

    /** A line read as a label's value: trimmed, and out of any quotes it is printed in. */
    @NonNull
    private static String value(@NonNull String text) {
        String value = text.trim();
        if (value.length() >= 2 && (value.charAt(0) == '"' || value.charAt(0) == '\u201c')
                && (value.endsWith("\"") || value.endsWith("\u201d"))) {
            value = value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (!(other instanceof WifiNetwork)) {
            return false;
        }
        WifiNetwork that = (WifiNetwork) other;
        return mSsid.equals(that.mSsid)
                && (mPassword == null ? that.mPassword == null : mPassword.equals(that.mPassword));
    }

    @Override
    public int hashCode() {
        return 31 * mSsid.hashCode() + (mPassword == null ? 0 : mPassword.hashCode());
    }

    /** Names the network, and leaves its password out of logs. */
    @NonNull
    @Override
    public String toString() {
        return String.format(Locale.US, "WifiNetwork{ssid=%s, %s}", mSsid,
                mPassword == null ? "open" : "password of " + mPassword.length() + " characters");
    }
}
