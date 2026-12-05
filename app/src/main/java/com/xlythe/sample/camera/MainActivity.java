package com.xlythe.sample.camera;

import android.content.res.Configuration;
import android.os.Bundle;
import android.os.StrictMode;
import android.view.View;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.navigation.NavController;
import androidx.navigation.NavDestination;
import androidx.navigation.fragment.NavHostFragment;
import androidx.navigation.ui.AppBarConfiguration;
import androidx.navigation.ui.NavigationUI;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.color.DynamicColors;

import java.util.Objects;

/**
 * Hosts the sample's screens: a home list of use cases, each a screen an app would really have.
 *
 * <p>The camera, the call and the scanner fill the whole window, under the system bars, as such
 * apps do, so the toolbar hides while they show. Every other screen keeps the toolbar, with a way
 * back home.</p>
 */
public class MainActivity extends AppCompatActivity {
    static final String TAG = "CameraSample";

    /** The toolbar's idea of the top level: only home, so every other screen gets an up arrow. */
    private AppBarConfiguration mAppBarConfiguration;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_main);

        StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .build());

        NavHostFragment host = (NavHostFragment) Objects.requireNonNull(
                getSupportFragmentManager().findFragmentById(R.id.nav_host_fragment));
        NavController navController = host.getNavController();
        mAppBarConfiguration = new AppBarConfiguration.Builder(R.id.home_fragment).build();
        // The toolbar is the action bar, so that screens can add actions to it, such as the
        // viewer's Edit and the editor's Undo, Redo and Save.
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        NavigationUI.setupActionBarWithNavController(this, navController, mAppBarConfiguration);

        View appBar = findViewById(R.id.app_bar);
        View content = findViewById(R.id.nav_host_fragment);
        // The toolbar keeps screens clear of the status bar; this keeps them clear of the
        // navigation bar. The camera lays its own controls out clear of both, and the chat keeps
        // clear of the navigation bar itself, since its camera reaches under it as a keyboard does.
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            NavDestination destination = navController.getCurrentDestination();
            boolean chat = destination != null && destination.getId() == R.id.chat_fragment;
            if (appBar.getVisibility() == View.GONE) {
                v.setPadding(0, 0, 0, 0);
            } else {
                v.setPadding(bars.left, 0, bars.right, chat ? 0 : bars.bottom);
            }
            return insets;
        });
        navController.addOnDestinationChangedListener((controller, destination, arguments) -> {
            boolean fullScreen = destination.getId() == R.id.main_fragment
                    || destination.getId() == R.id.call_fragment
                    || destination.getId() == R.id.qr_code_fragment;
            appBar.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
            ViewCompat.requestApplyInsets(content);
            // The full-screen ones are dark in either theme, so their status bar icons are light.
            boolean night = (getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView())
                    .setAppearanceLightStatusBars(!fullScreen && !night);
        });
    }

    @Override
    public boolean onSupportNavigateUp() {
        NavController navController = ((NavHostFragment) Objects.requireNonNull(
                getSupportFragmentManager().findFragmentById(R.id.nav_host_fragment)))
                .getNavController();
        return NavigationUI.navigateUp(navController, mAppBarConfiguration)
                || super.onSupportNavigateUp();
    }
}
