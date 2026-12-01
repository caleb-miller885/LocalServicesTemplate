package com.atakmap.android.localsvctemplate.plugin.terrain;

/**
 * A grid of heights to fetch: rows x cols posts, evenly spaced in lat/lon, edges inclusive, row 0
 * north, column 0 west. Longitudes may run past 180 (a tile across the antimeridian).
 */
public final class Grid {
    /** Kinds, the same values as ITakElevationProvider's constants. */
    public static final int ELEVATION = 0, GEOID = 1;

    public final int kind;
    public final double north, south, east, west;
    public final int rows, cols;

    public Grid(int kind, double north, double south, double east, double west, int rows, int cols) {
        this.kind = kind;
        this.north = north;
        this.south = south;
        this.east = east;
        this.west = west;
        this.rows = rows;
        this.cols = cols;
    }
}
