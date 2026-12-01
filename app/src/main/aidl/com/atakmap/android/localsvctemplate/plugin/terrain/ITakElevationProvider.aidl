// Implemented in ATAK's process by TakElevationProvider; called by the terrain service (":terrain")
// when its cache is missing a tile.
package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.os.SharedMemory;

interface ITakElevationProvider {
    const int ELEVATION = 0; // metres HAE, from ATAK's elevation data (createHeightmap)
    const int GEOID = 1;     // EGM96 geoid height, metres

    /**
     * Heights for a grid of rows x cols posts, evenly spaced in lat/lon, edges inclusive, row 0
     * north, column 0 west. Returned as rows * cols floats (native byte order) in shared memory,
     * NaN where ATAK has no data. Blocks while ATAK computes (~0.1 s for 512 x 512).
     * Throws IllegalStateException if ATAK can't produce it.
     */
    SharedMemory fillTile(int kind, double north, double south, double east, double west,
            int rows, int cols);
}
