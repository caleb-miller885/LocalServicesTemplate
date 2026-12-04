// Implemented by this app (LocalServiceHost, bound with TakTerrain.ACTION_TERRAIN). Nothing can
// bind into ATAK's process, so the plugin binds here and registers its terrain service.
//
// The plugin keeps an identical copy (app/src/main/aidl/com/example/localservices/): keep the
// two the same.
package com.example.localservices;

import com.example.localservices.ITerrainServiceIPC;

interface ITerrainHost {
    /** Replaces any earlier registration. This app notices if the registering process dies. */
    void registerTerrain(ITerrainServiceIPC terrain);
}
