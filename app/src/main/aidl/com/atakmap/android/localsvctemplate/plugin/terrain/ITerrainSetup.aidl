// What ATAK (the plugin's TakElevation) binds the terrain service with: hand it ATAK's elevation.
package com.atakmap.android.localsvctemplate.plugin.terrain;

import com.atakmap.android.localsvctemplate.plugin.terrain.ITakElevation;
import com.example.localservices.ITerrainServiceIPC;

interface ITerrainSetup {
    /** Use this elevation (replacing any earlier). Returns the terrain service, for the plugin's own calls. */
    ITerrainServiceIPC attach(ITakElevation tak);
}
