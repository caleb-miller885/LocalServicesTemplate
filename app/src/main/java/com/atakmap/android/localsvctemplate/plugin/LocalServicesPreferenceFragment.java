package com.atakmap.android.localsvctemplate.plugin;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Bundle;
import android.preference.CheckBoxPreference;
import android.preference.Preference;

import com.atakmap.android.preference.PluginPreferenceFragment;

/**
 * The plugin's settings, under ATAK's Settings > Tool Preferences: where the services run (on
 * this device, or a remote host:port), and the terrain service's tile cache. The coverage settings are in the coverage dialog.
 */
public class LocalServicesPreferenceFragment extends PluginPreferenceFragment {

    /** The Tool Preferences key. */
    public static final String KEY = "localsvc_preferences";
    public static final String LOCAL = "localsvc_local";
    public static final String REMOTE = "localsvc_remote";
    /** The terrain service's tile cache: on (default), or straight to ATAK's getElevation. */
    public static final String TILE_CACHE = "localsvc_terrain_tile_cache";

    // ATAK makes this fragment again with the no-argument constructor (e.g. after rotation), so
    // what it needs is kept statically, set by the plugin when it registers the screen.
    private static Context pluginContext;

    public LocalServicesPreferenceFragment() {
        super(pluginContext, R.xml.preferences);
    }

    @SuppressLint("ValidFragment")
    public LocalServicesPreferenceFragment(Context context) {
        super(context, R.xml.preferences);
        pluginContext = context;
    }

    @Override
    public String getSubTitle() {
        return getSubTitle("Tool Preferences", pluginContext.getString(R.string.app_name));
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);   // the static XML

        // "Run services on device" on: the remote address isn't used, so grey it out. Done here,
        // not with android:dependency in the XML, which ATAK's plugin screens can't resolve.
        CheckBoxPreference local = (CheckBoxPreference) findPreference(LOCAL);
        Preference remote = findPreference(REMOTE);
        remote.setEnabled(!local.isChecked());
        local.setOnPreferenceChangeListener((p, on) -> {
            remote.setEnabled(!(Boolean) on);
            return true;
        });
    }
}
