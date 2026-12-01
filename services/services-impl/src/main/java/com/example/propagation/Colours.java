package com.example.propagation;

/**
 * The coverage colour scale: dark purple (weakest) through magenta and orange to yellow
 * (strongest), the "plasma" scale. Even steps in dBm look like even steps in colour, and it
 * reads on both dark imagery and light maps. Below the weakest level, the pixel is transparent.
 *
 * The plugin's legend draws the same stops (CoverageLegend.COLOURS): change both together.
 */
final class Colours {

    /** Weakest to strongest, as 0xRRGGBB. */
    static final int[] STOPS = {0x0D0887, 0x6A00A8, 0xB12A90, 0xE16462, 0xFCA636, 0xF0F921};

    private Colours() {
    }

    /** Writes one RGBA pixel: transparent for NaN or below weakest, else the scale's colour. */
    static void paint(double dbm, double weakest, double strongest, byte[] rgba, int at) {
        if (Double.isNaN(dbm) || dbm < weakest) {
            rgba[at] = rgba[at + 1] = rgba[at + 2] = rgba[at + 3] = 0;
            return;
        }
        double v = Math.min(1, (dbm - weakest) / (strongest - weakest)) * (STOPS.length - 1);
        int i = Math.min(STOPS.length - 2, (int) v);
        double f = v - i;
        int a = STOPS[i], b = STOPS[i + 1];
        rgba[at] = (byte) mix(a >> 16, b >> 16, f);
        rgba[at + 1] = (byte) mix(a >> 8, b >> 8, f);
        rgba[at + 2] = (byte) mix(a, b, f);
        rgba[at + 3] = (byte) 255;
    }

    private static int mix(int a, int b, double f) {
        return (int) Math.round((a & 0xFF) * (1 - f) + (b & 0xFF) * f);
    }
}
