// ATAK's elevation data, implemented in ATAK's process by TakElevation and called by the terrain
// service (TerrainService, in the plugin's own ":terrain" process, which has no ATAK) to fill
// its tiles. One tile (64 KB) per call, well under Binder's 1 MB.
package com.atakmap.android.localsvctemplate.plugin.terrain;

interface ITakElevation {
    /**
     * Heights (HAE, NaN = no data) at rows x cols points evenly spaced over the area, edges
     * included, row by row from the north-west corner.
     */
    float[] getElevation(double north, double south, double east, double west, int rows, int cols);

    /** The EGM96 geoid height (HAE - MSL) at each point. */
    float[] getGeoids(in double[] lat, in double[] lon);
}
