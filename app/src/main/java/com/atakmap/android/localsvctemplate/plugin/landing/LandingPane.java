package com.atakmap.android.localsvctemplate.plugin.landing;

import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.atak.plugins.impl.PluginLayoutInflater;
import com.atakmap.android.localsvctemplate.plugin.R;
import com.atakmap.android.localsvctemplate.plugin.model.NodeDto;
import com.atakmap.android.localsvctemplate.plugin.model.Registry;
import com.atakmap.android.localsvctemplate.plugin.model.WaypointDto;
import com.atakmap.android.localsvctemplate.plugin.model.ZoneDto;
import com.atakmap.android.maps.MapView;
import com.atakmap.coremap.conversions.Area;
import com.atakmap.coremap.conversions.AreaUtilities;
import com.atakmap.coremap.maps.coords.GeoPoint;
import com.atakmap.map.CameraController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The landing page: nodes, waypoints and zones, one list showing at a time, switched by the
 * segment strip or by swiping left/right.
 *
 * The registry is the source of truth and this class listens to it. When an item comes in, its
 * row is inflated if it's the first time, then bound. Each type has its own layout and its own
 * pair of methods (inflateNodeRow / bindNode, and the same for waypoints and zones). Rows are kept
 * by UID, so ticks and open checklists survive switching lists; {@link #switchView} just moves one
 * list's rows into the list container.
 *
 * Tapping a row pans the map to it. Call on the UI thread.
 */
public class LandingPane implements Registry.Listener {

    private static final int NODES = 0, WAYPOINTS = 1, ZONES = 2;
    private static final int[] SEGMENT = { R.id.seg_nodes, R.id.seg_waypoints, R.id.seg_zones };
    private static final int[] NAME = { R.string.seg_nodes, R.string.seg_waypoints, R.string.seg_zones };
    private static final int[] CAPTION = { R.string.caption_nodes, R.string.caption_waypoints, R.string.caption_zones };
    private static final int[] EMPTY = { R.string.empty_nodes, R.string.empty_waypoints, R.string.empty_zones };

    private final Context pluginContext;
    private final Registry registry;
    private final View root;
    private final LinearLayout list;   // the list container: holds the rows of the list showing
    private final TextView empty;

    // every item's row, by UID
    private final Map<String, View> nodeRows = new LinkedHashMap<>();
    private final Map<String, View> waypointRows = new LinkedHashMap<>();
    private final Map<String, View> zoneRows = new LinkedHashMap<>();
    private int showing = NODES;

    public LandingPane(Context pluginContext, View root, Registry registry) {
        this.pluginContext = pluginContext;
        this.registry = registry;
        this.root = root;
        list = root.findViewById(R.id.landing_list);
        // Every row is inflated from the same layout, so its widgets share ids (every node row's
        // tick box is R.id.row_select). Android saves view state by id, so on a save/restore of the
        // pane's hierarchy the last row's state is written to every row, and setChecked fires the
        // listeners, which writes it into the registry too. The rows are rebuilt from the registry
        // anyway, so leave the whole list out of view-state saving. Selections still survive closing
        // and reopening the pane: the registry holds them, and every bind sets each tick box from
        // the registry (listener off, setChecked, listener on).
        list.setSaveFromParentEnabled(false);
        empty = root.findViewById(R.id.landing_empty);

        for (int i = 0; i < SEGMENT.length; i++) {
            final int which = i;
            root.findViewById(SEGMENT[i]).setOnClickListener(v -> switchView(which));
        }
        SwipeScrollView scroll = root.findViewById(R.id.landing_scroll);
        scroll.setOnSwipeListener(direction ->
                switchView(Math.max(NODES, Math.min(ZONES, showing + direction))));

        // rows for what the registry already holds, then follow its changes
        for (NodeDto n : registry.nodes())
            bindNode(n);
        for (WaypointDto w : registry.waypoints())
            bindWaypoint(w);
        for (ZoneDto z : registry.zones())
            bindZone(z);
        registry.addListener(this);
        switchView(showing);
    }

    public void dispose() {
        registry.removeListener(this);
    }

    // ---- registry events --------------------------------------------------------------------------

    @Override
    public void onNode(NodeDto node) {
        bindNode(node);
        bindZones();   // every zone lists all the nodes
        updateCounts();
    }

    @Override
    public void onWaypoint(WaypointDto waypoint) {
        bindWaypoint(waypoint);
        updateCounts();
    }

    @Override
    public void onZone(ZoneDto zone) {
        bindZone(zone);
        updateCounts();
    }

    @Override
    public void onRemoved(String uid) {
        list.removeView(nodeRows.remove(uid));       // removeView(null) does nothing
        list.removeView(waypointRows.remove(uid));
        list.removeView(zoneRows.remove(uid));
        bindZones();   // if it was a node, it leaves every zone's checklist
        updateCounts();
    }

    // ---- nodes -----------------------------------------------------------------------------------

    private View inflateNodeRow(String uid) {
        View row = PluginLayoutInflater.inflate(pluginContext, R.layout.landing_row_node, null);
        nodeRows.put(uid, row);
        if (showing == NODES)
            list.addView(row);
        return row;
    }

    /** Callsign, profile, status, and the tick that selects the node for the next area drawn. */
    private void bindNode(NodeDto n) {
        View row = nodeRows.get(n.uid());
        if (row == null)
            row = inflateNodeRow(n.uid());

        setText(row, R.id.row_title, n.callsign());
        setText(row, R.id.row_detail, n.profile);
        setStatus(row, n.status, "OFFLINE".equals(n.status));
        row.setOnClickListener(v -> panTo(n.marker.getPoint()));

        CheckBox select = row.findViewById(R.id.row_select);
        select.setOnCheckedChangeListener(null);   // so setChecked doesn't fire it
        select.setChecked(registry.isSelected(n));
        select.setOnCheckedChangeListener((b, on) -> registry.select(n, on));
    }

    // ---- waypoints -------------------------------------------------------------------------------

    private View inflateWaypointRow(String uid) {
        View row = PluginLayoutInflater.inflate(pluginContext, R.layout.landing_row_waypoint, null);
        waypointRows.put(uid, row);
        if (showing == WAYPOINTS)
            list.addView(row);
        return row;
    }

    /** Name and position. */
    private void bindWaypoint(WaypointDto w) {
        View row = waypointRows.get(w.uid());
        if (row == null)
            row = inflateWaypointRow(w.uid());

        GeoPoint p = w.marker.getPoint();
        setText(row, R.id.row_title, w.marker.getTitle());
        setText(row, R.id.row_detail,
                String.format(Locale.US, "%.5f, %.5f", p.getLatitude(), p.getLongitude()));
        row.setOnClickListener(v -> panTo(w.marker.getPoint()));
    }

    // ---- zones -----------------------------------------------------------------------------------

    private View inflateZoneRow(String uid) {
        View row = PluginLayoutInflater.inflate(pluginContext, R.layout.landing_row_zone, null);
        zoneRows.put(uid, row);
        if (showing == ZONES)
            list.addView(row);

        // the chevron opens and closes the node checklist; it stays that way with the row
        View checks = row.findViewById(R.id.row_checks);
        TextView chevron = row.findViewById(R.id.row_expand);
        chevron.setOnClickListener(v -> {
            boolean open = checks.getVisibility() != View.VISIBLE;
            checks.setVisibility(open ? View.VISIBLE : View.GONE);
            chevron.setText(open ? "▴" : "▾");   // up / down triangle
        });
        return row;
    }

    /**
     * Name, summary and kind, plus the checklist: every node in the registry, ticked if it's in
     * the zone's assigned list. Ticking one changes the zone's assigned list.
     */
    private void bindZone(ZoneDto z) {
        View row = zoneRows.get(z.uid());
        if (row == null)
            row = inflateZoneRow(z.uid());

        boolean noGo = z.kind == ZoneDto.Kind.EXCLUSION;
        setText(row, R.id.row_title, z.shape.getTitle());
        setText(row, R.id.row_detail, String.format(Locale.US, "%d of %d nodes  -  %s",
                z.nodes.size(), registry.nodes().size(),
                // ATAK's own area for the shape (m²), formatted in metric units
                AreaUtilities.formatArea(Area.METRIC, z.shape.getArea(), Area.METER2)));
        setStatus(row, noGo ? "NO-GO" : "AO", noGo);
        row.setOnClickListener(v -> panTo(z.shape.getCenter().get()));

        LinearLayout checks = row.findViewById(R.id.row_checks);
        checks.removeAllViews();
        for (NodeDto n : registry.nodes()) {
            CheckBox cb = (CheckBox) PluginLayoutInflater.inflate(pluginContext,
                    R.layout.landing_check, null);
            cb.setText(n.callsign());
            cb.setChecked(z.nodes.contains(n));   // before the listener, so it doesn't fire
            // assigning rebinds this zone, which rebuilds the checklist: post it, so this tick box
            // isn't removed in the middle of its own click
            cb.setOnCheckedChangeListener((b, on) -> checks.post(() -> registry.assign(z, n, on)));
            checks.addView(cb);
        }
    }

    private void bindZones() {
        for (ZoneDto z : registry.zones())
            bindZone(z);
    }

    // ---- the list container -------------------------------------------------------------------------

    /** Shows one list: its rows go into the list container in place of the other list's. */
    public void switchView(int which) {
        showing = which;
        list.removeAllViews();
        for (View row : rows(which).values())
            list.addView(row);

        for (int i = 0; i < SEGMENT.length; i++)
            root.findViewById(SEGMENT[i]).setSelected(i == which);
        ((TextView) root.findViewById(R.id.list_caption)).setText(CAPTION[which]);
        root.findViewById(R.id.btn_draw_zones).setVisibility(which == ZONES ? View.VISIBLE : View.GONE);
        empty.setText(EMPTY[which]);
        updateCounts();
    }

    private Map<String, View> rows(int which) {
        return which == NODES ? nodeRows : which == WAYPOINTS ? waypointRows : zoneRows;
    }

    /** Each segment's name and count, and the empty message when the list showing has no rows. */
    private void updateCounts() {
        for (int i = 0; i < SEGMENT.length; i++)
            setText(root, SEGMENT[i], pluginContext.getString(NAME[i]) + "\n" + rows(i).size());
        empty.setVisibility(rows(showing).isEmpty() ? View.VISIBLE : View.GONE);
    }

    // ---- small helpers ---------------------------------------------------------------------------

    private static void setText(View parent, int id, String text) {
        ((TextView) parent.findViewById(id)).setText(text);
    }

    /** The status word: bold white when the item needs attention (offline node, no-go zone). */
    private void setStatus(View row, String text, boolean attention) {
        TextView status = row.findViewById(R.id.row_status);
        status.setText(text);
        status.setTextColor(pluginContext.getColor(attention ? R.color.white : R.color.text_secondary));
        status.setTypeface(null, attention ? Typeface.BOLD : Typeface.NORMAL);
    }

    private static void panTo(GeoPoint point) {
        CameraController.Programmatic.panTo(MapView.getMapView().getRenderer3(), point, true);
    }
}
