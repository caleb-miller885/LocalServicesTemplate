package com.atakmap.android.localsvctemplate.plugin.coverage;

import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.atakmap.android.drawing.DrawingToolsMapComponent;
import com.atakmap.android.ipc.AtakBroadcast;
import com.atakmap.android.layers.RegionShapeTool;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.maps.Polyline;
import com.atakmap.android.maps.Shape;
import com.atakmap.android.toolbar.ToolManagerBroadcastReceiver;
import com.atakmap.android.util.ATAKUtilities;
import com.atakmap.android.util.AfterTextChangedWatcher;
import com.atakmap.coremap.maps.coords.GeoBounds;
import com.atakmap.coremap.maps.coords.GeoPoint;
import com.example.propagation.proto.CoverageRequest;
import com.example.propagation.proto.LatLon;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The coverage dialog: the radio, the model settings and the area, for one or more transmitters.
 * Generate hands a ready CoverageRequest (propagation.proto) to {@link Generate}, which sends it.
 * <p>
 * The values are remembered (for this ATAK session), so repeated runs over different areas only
 * need the area changed. The area starts as the box around the transmitters, widened by the range.
 * It is drawn on the map as a dashed outline behind the dialog and follows the range as it is
 * typed. "Change area" opens ATAK's own Select Area tool (the one map downloads use: rectangle,
 * free-form, lasso, or tap an existing shape such as an AO), then the dialog comes back with that
 * area.
 */
public class CoverageDialog {

    private static final String ACTION_AREA_PICKED = "com.atakmap.android.localsvctemplate.COVERAGE_AREA";
    private static final double MARGIN = 1.1;   // 10% beyond the range so edges aren't cut off

    // Remembered between runs. 0 for a field = the service's default.
    private static double freqMhz = 433, txPowerDbm = 37, txHeightM = 10, rxHeightM = 2;
    private static double rangeM = 10_000, cellM = 30, reliabilityPct = 50;
    private static double weakestDbm = -100, strongestDbm = -50;

    private final MapView mapView;
    private final String title;
    private final List<GeoPoint> sites;
    private final Generate onGenerate;
    private GeoBounds customArea;   // null: fit to the transmitters
    private Polyline preview;

    /** What Generate does with the request: send it. */
    public interface Generate {
        void generate(CoverageRequest request);
    }

    /**
     * @param title what the transmitters are ("RF-01 hill 212", "3 nodes", "map centre")
     * @param sites the transmitters
     */
    public static void show(MapView mapView, String title, List<GeoPoint> sites, Generate onGenerate) {
        if (sites.isEmpty()) {
            Toast.makeText(mapView.getContext(), "Tick at least one node in the node list",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        new CoverageDialog(mapView, title, sites, onGenerate).open();
    }

    private CoverageDialog(MapView mapView, String title, List<GeoPoint> sites, Generate onGenerate) {
        this.mapView = mapView;
        this.title = title;
        this.sites = sites;
        this.onGenerate = onGenerate;
    }

    private void open() {
        Context ctx = mapView.getContext();
        EditText freq = number(ctx, freqMhz), power = number(ctx, txPowerDbm);
        EditText txH = number(ctx, txHeightM), rxH = number(ctx, rxHeightM);
        EditText range = number(ctx, rangeM), cell = number(ctx, cellM);
        EditText rel = number(ctx, reliabilityPct);
        EditText weak = number(ctx, weakestDbm), strong = number(ctx, strongestDbm);
        weak.setInputType(weak.getInputType() | InputType.TYPE_NUMBER_FLAG_SIGNED);
        strong.setInputType(strong.getInputType() | InputType.TYPE_NUMBER_FLAG_SIGNED);
        TextView areaText = new TextView(ctx);

        range.addTextChangedListener(new AfterTextChangedWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                rangeM = parse(range, rangeM);
                updatePreview(areaText);
            }
        });
        updatePreview(areaText);
        zoomTo(area());

        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * ctx.getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad / 2, pad, 0);
        layout.addView(row(ctx, "Frequency (MHz)", freq, "Tx power (dBm)", power));
        layout.addView(row(ctx, "Tx antenna (m above ground)", txH, "Rx antenna (m)", rxH));
        layout.addView(row(ctx, sites.size() == 1 ? "Range (m)" : "Range per Tx (m)", range,
                "Cell size (m)", cell));
        layout.addView(row(ctx, "Reliability (%)", rel, null, null));
        layout.addView(row(ctx, "Scale: weakest (dBm)", weak, "strongest (dBm)", strong));
        layout.addView(label(ctx, "Area"));
        layout.addView(areaText);
        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(layout);

        Runnable read = () -> {
            freqMhz = parse(freq, freqMhz);
            txPowerDbm = parseAny(power, txPowerDbm);
            txHeightM = parse(txH, txHeightM);
            rxHeightM = parse(rxH, rxHeightM);
            cellM = parse(cell, cellM);
            reliabilityPct = parse(rel, reliabilityPct);
            weakestDbm = parseAny(weak, weakestDbm);
            strongestDbm = parseAny(strong, strongestDbm);
        };

        new AlertDialog.Builder(ctx)
                .setTitle("Coverage: " + title)
                .setView(scroll)
                .setPositiveButton("Generate", (d, w) -> {
                    read.run();
                    removePreview();
                    onGenerate.generate(request());
                })
                .setNeutralButton("Change area", (d, w) -> {
                    read.run();
                    pickArea();   // the dialog reopens when the tool ends
                })
                .setNegativeButton("Cancel", (d, w) -> removePreview())
                .setOnCancelListener(d -> removePreview())
                .show();
    }

    /** The dialog's values as a request. Unset values (ground, climate...) take the service's defaults. */
    private CoverageRequest request() {
        GeoBounds a = area();
        CoverageRequest.Builder r = CoverageRequest.newBuilder()
                .setBounds(com.example.propagation.proto.GeoBounds.newBuilder()
                        .setNorth(a.getNorth()).setSouth(a.getSouth())
                        .setEast(a.getEast()).setWest(a.getWest()))
                .setRangeM(rangeM).setCellM(cellM)
                .setFrequencyMhz(freqMhz).setTxPowerDbm(txPowerDbm)
                .setTxHeightM(txHeightM).setRxHeightM(rxHeightM)
                .setReliabilityPct(reliabilityPct).setConfidencePct(50)
                .setWeakestDbm(weakestDbm).setStrongestDbm(strongestDbm);
        for (GeoPoint p : sites)
            r.addTransmitters(LatLon.newBuilder().setLat(p.getLatitude()).setLon(p.getLongitude()));
        return r.build();
    }

    // ---- the area ------------------------------------------------------------------------------

    /** The area to send: the one picked on the map, or the transmitters' box widened by the range. */
    private GeoBounds area() {
        if (customArea != null)
            return customArea;
        double n = -90, s = 90, e = -180, w = 180;
        for (GeoPoint p : sites) {
            n = Math.max(n, p.getLatitude());
            s = Math.min(s, p.getLatitude());
            e = Math.max(e, p.getLongitude());
            w = Math.min(w, p.getLongitude());
        }
        return widen(new GeoBounds(n, w, s, e), rangeM * MARGIN);
    }

    /** Widen a box by a distance on every side. */
    private static GeoBounds widen(GeoBounds b, double metres) {
        double dLat = metres / 111_320.0;
        double maxLat = Math.min(89, Math.max(Math.abs(b.getNorth()), Math.abs(b.getSouth())));
        double dLon = dLat / Math.cos(Math.toRadians(maxLat));
        return new GeoBounds(
                Math.min(90, b.getNorth() + dLat), b.getWest() - dLon,
                Math.max(-90, b.getSouth() - dLat), b.getEast() + dLon);
    }

    /** Start ATAK's Select Area tool; it broadcasts ACTION_AREA_PICKED when it ends. */
    private void pickArea() {
        AtakBroadcast.getInstance().registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                AtakBroadcast.getInstance().unregisterReceiver(this);
                onAreaPicked(intent);
            }
        }, new AtakBroadcast.DocumentedIntentFilter(ACTION_AREA_PICKED));

        Bundle extras = new Bundle();
        extras.putParcelable("callback", new Intent(ACTION_AREA_PICKED));
        ToolManagerBroadcastReceiver.getInstance().startTool(RegionShapeTool.TOOL_ID, extras);
    }

    private void onAreaPicked(Intent intent) {
        String uid = intent.getStringExtra("uid");   // none if the user backed out
        MapItem item = uid == null ? null : mapView.getRootGroup().deepFindUID(uid);
        if (item instanceof Shape) {
            Shape shape = (Shape) item;
            GeoBounds b = shape.getBounds(null);
            // an open line or route comes with the distance to widen it by
            double expand = intent.getDoubleExtra("expandDistance", 0);
            customArea = expand > 0 ? widen(b, expand) : b;
            // shapes the tool drew are throwaway; a shape the user tapped (e.g. an AO) stays
            if (shape.getMetaBoolean("layerDownload", false))
                shape.removeFromGroup();
        }
        open();
    }

    // ---- the outline on the map ----------------------------------------------------------------

    private void updatePreview(TextView areaText) {
        GeoBounds b = area();
        GeoPoint[] corners = {
                new GeoPoint(b.getNorth(), b.getWest()), new GeoPoint(b.getNorth(), b.getEast()),
                new GeoPoint(b.getSouth(), b.getEast()), new GeoPoint(b.getSouth(), b.getWest()),
        };
        if (preview == null) {
            preview = new Polyline(UUID.randomUUID().toString());
            preview.setStyle(Polyline.STYLE_CLOSED_MASK | Shape.STYLE_STROKE_MASK);
            preview.setStrokeColor(Color.YELLOW);
            preview.setStrokeWeight(3);
            preview.setBasicLineStyle(Shape.BASIC_LINE_STYLE_DASHED);
            preview.setClickable(false);
            preview.setMetaBoolean("addToObjList", false);   // not in Overlay Manager
            preview.setMetaBoolean("nevercot", true);        // never sent to others
            DrawingToolsMapComponent.getGroup().addItem(preview);
        }
        preview.setPoints(corners);

        double widthKm = corners[0].distanceTo(corners[1]) / 1000;
        double heightKm = corners[1].distanceTo(corners[2]) / 1000;
        areaText.setText(String.format(Locale.US, "%s, %.1f x %.1f km",
                customArea == null ? "Fit to range" : "Picked on map", widthKm, heightKm));
    }

    private void removePreview() {
        if (preview != null) {
            preview.removeFromGroup();
            preview = null;
        }
    }

    private void zoomTo(GeoBounds b) {
        GeoPoint[] pts = {
                new GeoPoint(b.getNorth(), b.getWest()), new GeoPoint(b.getSouth(), b.getEast()) };
        ATAKUtilities.scaleToFit(mapView, pts, mapView.getWidth(), mapView.getHeight());
    }

    // ---- small view helpers --------------------------------------------------------------------

    private static EditText number(Context ctx, double value) {
        EditText et = new EditText(ctx);
        et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        et.setText(value % 1 == 0 ? String.valueOf((long) value) : String.valueOf(value));
        return et;
    }

    /** Two labelled fields side by side (the second may be null). */
    private static LinearLayout row(Context ctx, String l1, EditText e1, String l2, EditText e2) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(column(ctx, l1, e1), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        View right = l2 == null ? new View(ctx) : column(ctx, l2, e2);
        row.addView(right, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private static LinearLayout column(Context ctx, String label, EditText field) {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.addView(label(ctx, label));
        c.addView(field);
        return c;
    }

    private static TextView label(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        return tv;
    }

    /** Any number, negative or zero included (dBm). */
    private static double parseAny(EditText et, double fallback) {
        try {
            return Double.parseDouble(et.getText().toString());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** A positive number. */
    private static double parse(EditText et, double fallback) {
        try {
            double v = Double.parseDouble(et.getText().toString());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
