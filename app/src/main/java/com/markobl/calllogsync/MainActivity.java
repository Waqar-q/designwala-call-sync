package com.markobl.calllogsync;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import androidx.preference.PreferenceManager;

import androidx.appcompat.app.AppCompatActivity;

import androidx.navigation.NavController;
import androidx.navigation.Navigation;
import androidx.navigation.ui.AppBarConfiguration;
import androidx.navigation.ui.NavigationUI;

import com.markobl.calllogsync.databinding.ActivityMainBinding;

import android.view.Menu;
import android.view.MenuItem;

public class MainActivity extends AppCompatActivity {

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