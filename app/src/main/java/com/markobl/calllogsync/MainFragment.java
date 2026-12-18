package com.markobl.calllogsync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.markobl.calllogsync.databinding.FragmentMainBinding;

import java.text.DateFormat;

public class MainFragment extends Fragment implements View.OnClickListener {

    private final BroadcastReceiver mBroadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent.getAction().equals(SyncWorker.BROADCAST_SYNC_DONE)) {
                //final String param = intent.getStringExtra(EXTRA_PARAM_B);
                // do something
                updateView();
            }
        }
    };

    private FragmentMainBinding binding;
    private DateFormat dateFormat;
    private DateFormat timeFormat;

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState)
    {
        dateFormat = android.text.format.DateFormat.getDateFormat(getActivity());
        timeFormat = android.text.format.DateFormat.getTimeFormat(getActivity());

        binding = FragmentMainBinding.inflate(inflater, container, false);

        binding.syncNow.setOnClickListener(this);

        IntentFilter filter = new IntentFilter();
        filter.addAction(SyncWorker.BROADCAST_SYNC_DONE);
        LocalBroadcastManager bm = LocalBroadcastManager.getInstance(getContext());
        bm.registerReceiver(mBroadcastReceiver, filter);

        return binding.getRoot();
    }


    public void onViewCreated(@NonNull View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
    }

    @Override
    public void onClick(View v) {
        if(v.getId() == R.id.sync_now)
        {
            SyncWorker.syncNow(getContext());
            final android.content.Context app = getContext().getApplicationContext();
            new Thread(() -> {
                try { RecordingSync.sync(app); RecordingSync.diag(app); }
                catch (Exception ignored) {}
                if (getActivity() != null) {
                    getActivity().runOnUiThread(() -> { if (isAdded()) updateView(); });
                }
            }).start();
        }
    }

    void updateView()
    {
        if(Sync.isEnabled(getActivity()))
        {
            binding.syncInfo.setVisibility(View.GONE);
            binding.syncNow.setVisibility(View.VISIBLE);
            LogItem lastItem = LogItem.getLastLogItem(getActivity());
            if(lastItem != null)
            {
                binding.syncLast.setText(getResources().getString(R.string.last_sync, dateFormat.format(lastItem.date), timeFormat.format(lastItem.date) ));
                binding.syncLast.setVisibility(View.VISIBLE);
            }
            else
            {
                binding.syncLast.setVisibility(View.GONE);
            }
        }
        else
        {
            binding.syncActive.setVisibility(View.GONE);
            binding.syncInfo.setVisibility(View.VISIBLE);
            binding.syncLast.setVisibility(View.GONE);
            binding.syncNow.setVisibility(View.GONE);
        }
        updateSetup();
    }

    private String mark(String label, boolean ok) {
        return label + ": " + (ok ? "OK" : "MISSING");
    }

    private void updateSetup() {
        if (getActivity() == null || binding == null) return;
        android.content.Context c = getActivity();
        boolean callPerm = ContextCompat.checkSelfPermission(c, android.Manifest.permission.READ_CALL_LOG)
            == PackageManager.PERMISSION_GRANTED;
        String audioPerm = Build.VERSION.SDK_INT >= 33
            ? "android.permission.READ_MEDIA_AUDIO" : android.Manifest.permission.READ_EXTERNAL_STORAGE;
        boolean audioOk = ContextCompat.checkSelfPermission(c, audioPerm) == PackageManager.PERMISSION_GRANTED;
        String token = Config.load(c).recToken;
        boolean tokenOk = token != null && !token.isEmpty();
        String folder = RecordingSync.getTree(c);
        boolean folderOk = false;
        if (folder != null && !folder.isEmpty()) {
            for (android.content.UriPermission p : c.getContentResolver().getPersistedUriPermissions()) {
                if (p.getUri().toString().equals(folder) && p.isReadPermission()) { folderOk = true; break; }
            }
        }

        boolean online = false;
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
            online = nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception ignored) {}

        binding.setupCall.setText(mark("Call Logs permission", callPerm));
        binding.setupAudio.setText(mark("Audio/Media permission", audioOk));
        boolean simOk = ContextCompat.checkSelfPermission(c, android.Manifest.permission.READ_PHONE_STATE)
            == PackageManager.PERMISSION_GRANTED;
        binding.setupSim.setText(mark("SIM info permission", simOk));
        binding.setupToken.setText(mark("Upload token", tokenOk));
        binding.setupFolder.setText(mark("Recording folder", folderOk));
        binding.setupWifi.setText(mark("Internet (Wi-Fi/mobile data)", online));
        long last = RecordingSync.getLastSyncAt(c);
        binding.setupLast.setText(last == 0 ? "Last recording sync: never"
            : "Last recording sync: " + new java.text.SimpleDateFormat("dd MMM, HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(last)));
    }

    @Override
    public void onStart() {
        super.onStart();

        updateView();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();

        LocalBroadcastManager bm = LocalBroadcastManager.getInstance(getContext());
        bm.unregisterReceiver(mBroadcastReceiver);

        binding = null;
    }
}