package com.markobl.calllogsync;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import java.util.ArrayList;
import java.util.List;

import androidx.appcompat.app.AppCompatActivity;

import androidx.navigation.NavController;
import androidx.navigation.Navigation;
import androidx.navigation.ui.AppBarConfiguration;
import androidx.navigation.ui.NavigationUI;

import com.markobl.calllogsync.databinding.ActivityMainBinding;

import android.view.Menu;
import android.view.MenuItem;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_PERMS = 21;
    private AppBarConfiguration appBarConfiguration;
    private ActivityMainBinding binding;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        setSupportActionBar(binding.toolbar);

        NavController navController = Navigation.findNavController(this, R.id.nav_host_fragment_content_main);
        appBarConfiguration = new AppBarConfiguration.Builder(navController.getGraph()).build();
        NavigationUI.setupActionBarWithNavController(this, navController, appBarConfiguration);

        /* Hourly incremental sync (watermarks keep empty hours free). */
        DailySyncScheduler.scheduleDaily(this);

        /* One-tap setup link: designwala://setup?url=...&token=...&name=... */
        applySetup(getIntent() == null ? null : getIntent().getData());
        ensurePermissionsAndBattery();

        /*
        final Config config = Config.load(this);
        try {
            config.endpoint = new java.net.URL("https://my.domain/androidcalllogsync");
            config.save(this);
        }
        catch (Exception ex)
        {
        }
        */
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applySetup(intent == null ? null : intent.getData());
        ensurePermissionsAndBattery();
    }

    private List<String> missingPermissions() {
        List<String> missing = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG)
                != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.READ_CALL_LOG);
        String audio = Build.VERSION.SDK_INT >= 33
            ? "android.permission.READ_MEDIA_AUDIO" : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (ContextCompat.checkSelfPermission(this, audio) != PackageManager.PERMISSION_GRANTED)
            missing.add(audio);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.READ_PHONE_STATE);
        return missing;
    }

    /** Fresh installs get the system prompts straight away (no hidden Settings trip). */
    private void ensurePermissionsAndBattery() {
        List<String> missing = missingPermissions();
        if (!missing.isEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), REQ_PERMS);
        } else {
            askBatteryExemptionOnce();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS && missingPermissions().isEmpty()) {
            askBatteryExemptionOnce();
        }
    }

    /** One system dialog after setup; afterwards never nag again. */
    private void askBatteryExemptionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        SharedPreferences sp = Config.getSharedPreferences(this);
        if (sp.getBoolean("batteryPrompted", false)) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        sp.edit().putBoolean("batteryPrompted", true).apply();
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName())));
        } catch (Exception ex) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {}
        }
    }

    /** One-tap onboarding: everything the app needs comes from the link. */
    private void applySetup(Uri u) {
        if (u == null || !"designwala".equals(u.getScheme()) || !"setup".equals(u.getHost())) return;
        try {
            Config config = Config.load(this);
            String url = u.getQueryParameter("url");
            if (url != null && !url.isEmpty()) config.endpoint = new java.net.URL(url);
            String token = u.getQueryParameter("token");
            if (token != null) config.recToken = token;
            String name = u.getQueryParameter("name");
            if (name != null) config.deviceName = name;
            String number = u.getQueryParameter("number");
            if (number != null) config.deviceNumber = number;
            String sim = u.getQueryParameter("sim");
            if (sim != null) {
                try { config.simSlot = Integer.parseInt(sim); } catch (Exception ignored) {}
            }
            config.save(this);
            Sync.setEnabled(this, true);

            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);
            sp.edit()
                .putString("endpoint", config.endpoint == null ? "" : config.endpoint.toString())
                .putString("name", config.deviceName)
                .putString("number", config.deviceNumber)
                .putString("rec_token", config.recToken)
                .putString("sim", String.valueOf(config.simSlot))
                .putBoolean("sync", true)
                .apply();

            Toast.makeText(this, "Setup saved — allow the permissions, then Sync", Toast.LENGTH_LONG).show();
            DailySyncScheduler.scheduleDaily(this);
        } catch (Exception e) {
            Toast.makeText(this, "Setup link was not valid", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {

        getMenuInflater().inflate(R.menu.menu_main, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {

        if(item.getItemId() == R.id.About) {
            Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/MarkoBL/AndroidCallLogSync"));
            startActivity(browserIntent);
            return true;
        }

        NavController navController = Navigation.findNavController(this, R.id.nav_host_fragment_content_main);
        return NavigationUI.onNavDestinationSelected(item, navController);
    }

    @Override
    public boolean onSupportNavigateUp() {
        NavController navController = Navigation.findNavController(this, R.id.nav_host_fragment_content_main);
        return NavigationUI.navigateUp(navController, appBarConfiguration)
                || super.onSupportNavigateUp();
    }
}