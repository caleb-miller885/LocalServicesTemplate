// The TAK terrain service, implemented by the plugin (TerrainService, its ":terrain" process)
// and bound to directly by this app.
// Carries TerrainServiceIPC calls (services-proto) as bytes, encoded by TerrainIpc: the typed
// contract is that Java interface, so this file never changes when elevation.proto grows.
//
// The plugin keeps an identical copy (app/src/main/aidl/com/example/localservices/): keep the
// two the same.
package com.example.localservices;

import android.os.SharedMemory;

interface ITerrainServiceIPC {
    /**
     * One call: method = the rpc's name (e.g. "GetProfile"), request = the request message's
     * bytes, both ways as an int length then the bytes, in shared memory (replies can be several
     * MB, past Binder's 1 MB limit). The reply is TerrainIpc's: a status byte, then the response.
     */
    SharedMemory call(String method, in SharedMemory request);
}
