package com.atakmap.android.localsvctemplate.plugin.zones;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.atakmap.android.drawing.mapItems.DrawingShape;
import com.atakmap.android.drawing.tools.ShapeCreationTool;
import com.atakmap.android.ipc.AtakBroadcast;
import com.atakmap.android.localsvctemplate.plugin.model.ZoneDto;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.toolbar.ToolManagerBroadcastReceiver;
import com.atakmap.coremap.log.Log;

/**
 * Draws one kind of zone (an AO or an exclusion zone). Starts ATAK's own polygon tool; the
 * callback tags the finished shape (the kind's flag, colour and title) and refreshes it, which
 * tells anything listening for MapEvent.ITEM_REFRESH (the plugin's map listener) about it.
 */
public class ZoneTool extends BroadcastReceiver {

    private static final String TAG = "ZoneTool";

    private final MapView mapView;
    private final ZoneDto.Kind kind;
    private final String action;   // the polygon tool's callback for this kind

    public ZoneTool(MapView mapView, ZoneDto.Kind kind) {
        this.mapView = mapView;
        this.kind = kind;
        this.action = "com.atakmap.android.localsvctemplate.ZONE_CREATED." + kind;
    }

    public void register() {
        AtakBroadcast.getInstance().registerReceiver(this, new AtakBroadcast.DocumentedIntentFilter(action));
    }

    public void unregister() {
        AtakBroadcast.getInstance().unregisterReceiver(this);
    }

    public void start() {
        Intent intent = new Intent(ToolManagerBroadcastReceiver.BEGIN_TOOL);
        intent.putExtra("tool", ShapeCreationTool.TOOL_IDENTIFIER);
        intent.putExtra("callback", new Intent(action));
        AtakBroadcast.getInstance().sendBroadcast(intent);
    }

    /** The tool's callback: fires however the tool ends; no "uid" if nothing was kept. */
    @Override
    public void onReceive(Context context, Intent intent) {
        String uid = intent.getStringExtra("uid");
        MapItem item = uid == null ? null : mapView.getRootGroup().deepFindUID(uid);
        if (!(item instanceof DrawingShape)) {
            Log.w(TAG, "no shape for uid " + uid);
            return;
        }
        DrawingShape shape = (DrawingShape) item;

        // Done (rather than tapping the first point again) leaves an open line
        if (shape.getPoints().length >= 3)
            shape.setClosed(true);
        int n = mapView.getRootGroup().deepFindItems(kind.key, "true").size() + 1;
        shape.setMetaString(kind.key, "true");
        shape.setTitle(kind.title + " " + n);
        shape.setStrokeColor(kind.colour);
        shape.setStrokeWeight(4);
        shape.setFillColor(kind.colour);
        shape.setFillAlpha(64);

        shape.persist(mapView.getMapEventDispatcher(), null, getClass());   // save the new look
        shape.refresh(mapView.getMapEventDispatcher(), null, getClass());   // tell the plugin
    }
}
