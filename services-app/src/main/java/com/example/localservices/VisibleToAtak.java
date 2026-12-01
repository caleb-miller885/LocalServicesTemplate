package com.example.localservices;

import android.app.Activity;
import android.os.Bundle;

/**
 * Never meant to be opened: it exists for its intent filter, which makes this app visible to
 * ATAK (see AndroidManifest.xml). If something does open it, it closes straight away.
 */
public class VisibleToAtak extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        finish();
    }
}
