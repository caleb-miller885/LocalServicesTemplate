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

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The landing page: nodes, waypoints and zones, one list showing at a time, switched by the
 * segment strip or by swiping left/right.
 *
 * The registry is the source of truth. The pane writes the user's ticks straight into it, and
 * {@link #refresh} redraws from it: the plugin calls that when a map change puts something in the
 * registry or takes it out. An item's row is inflated the first time, then bound. Each type has its own layout and its own
 * pair of methods (inflateNodeRow / bindNode, and the same for waypoints and zones). Rows are kept
 * by UID, so ticks and open checklists survive switching lists; {@link #switchView} just moves one
 * list's rows into the list container.
 *
 * Tapping a row pans the map to it; a node row's gear opens its equipment settings. Call on the
 * UI thread.
 */
public class LandingPane {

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
    private final Consumer<NodeDto> onNodeSettings;

    // every item's row, by UID
    private final Map<String, View> nodeRows = new LinkedHashMap<>();
    private final Map<String, View> waypointRows = new LinkedHashMap<>();
    private final Map<String, View> zoneRows = new LinkedHashMap<>();
    private int showing = NODES;

    /** @param onNodeSettings what a node row's gear does: open that node's equipment settings */
    public LandingPane(Context pluginContext, View root, Registry registry,
            Consumer<NodeDto> onNodeSettings) {
        this.pluginContext = pluginContext;
        this.registry = registry;
        this.onNodeSettings = onNodeSettings;
        this.root = root;
        list = root.findViewById(R.id.landing_list);
        // Every row is inflated from the same layout, so its widgets share ids (every node row's
        // tick box is R.id.row_select). Android saves view state by id, so a save/restore of the
        // pane's hierarchy would write the last row's tick into every row. The rows are bound from
        // the registry anyway (which is why ticks survive closing the pane), so leave the whole
        // list out of view-state saving.
        list.setSaveFromParentEnabled(false);
        empty = root.findViewById(R.id.landing_empty);

        for (int i = 0; i < SEGMENT.length; i++) {
            final int which = i;
            root.findViewById(SEGMENT[i]).setOnClickListener(v -> switchView(which));
        }
        SwipeScrollView scroll = root.findViewById(R.id.landing_scroll);
        scroll.setOnSwipeListener(direction ->
                switchView(Math.max(NODES, Math.min(ZONES, showing + direction))));

        refresh();
        switchView(showing);
    }

    /**
     * Redraws everything from the registry: binds every item's row (inflating new ones) and drops
     * the rows of items that have gone. Call it after the registry changes.
     */
    public void refresh() {
        for (NodeDto n : registry.nodes())
            bindNode(n);
        for (WaypointDto w : registry.waypoints())
            bindWaypoint(w);
        for (ZoneDto z : registry.zones())
            bindZone(z);   // after the nodes: every zone lists all of them
        dropGone(nodeRows);
        dropGone(waypointRows);
        dropGone(zoneRows);
        updateCounts();
    }

    /** Removes the rows whose item is no longer in the registry. */
    private void dropGone(Map<String, View> rows) {
        Iterator<Map.Entry<String, View>> it = rows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, View> e = it.next();
            if (!registry.contains(e.getKey())) {
                list.removeView(e.getValue());
                it.remove();
            }
        }
    }

    // ---- nodes -----------------------------------------------------------------------------------

    private View inflateNodeRow(String uid) {
        View row = PluginLayoutInflater.inflate(pluginContext, R.layout.landing_row_node, null);
        nodeRows.put(uid, row);
        if (showing == NODES)
            list.addView(row);
        return row;
    }

    /**
     * Callsign, profile, status, the tick that selects the node (for coverage and the next area
     * drawn), and the gear for its equipment settings.
     */
    private void bindNode(NodeDto n) {
        View row = nodeRows.get(n.uid());
        if (row == null)
            row = inflateNodeRow(n.uid());

        setText(row, R.id.row_title, n.callsign());
        setText(row, R.id.row_detail, n.profile);
        setStatus(row, n.status, "OFFLINE".equals(n.status));
        row.setOnClickListener(v -> panTo(n.marker.getPoint()));

        // a click listener, not a checked-change one: it fires on a tap only, never on setChecked
        CheckBox select = row.findViewById(R.id.row_select);
        select.setChecked(registry.isSelected(n));
        select.setOnClickListener(v -> registry.select(n, select.isChecked()));

        View settings = row.findViewById(R.id.row_settings);
        settings.setVisibility(n.equipment.isEmpty() ? View.GONE : View.VISIBLE);
        settings.setOnClickListener(v -> onNodeSettings.accept(n));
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
        setZoneDetail(row, z);
        setStatus(row, noGo ? "NO-GO" : "AO", noGo);
        row.setOnClickListener(v -> panTo(z.shape.getCenter().get()));

        LinearLayout checks = row.findViewById(R.id.row_checks);
        checks.removeAllViews();
        for (NodeDto n : registry.nodes()) {
            CheckBox cb = (CheckBox) PluginLayoutInflater.inflate(pluginContext,
                    R.layout.landing_check, null);
            cb.setText(n.callsign());
            cb.setChecked(z.nodes.contains(n));
            final View zoneRow = row;
            cb.setOnClickListener(v -> {   // a tap only, as for the node tick box
                registry.assign(z, n, cb.isChecked());
                setZoneDetail(zoneRow, z);   // the "n of m nodes" count
            });
            checks.addView(cb);
        }
    }

    private void setZoneDetail(View row, ZoneDto z) {
        setText(row, R.id.row_detail, String.format(Locale.US, "%d of %d nodes  -  %s",
                z.nodes.size(), registry.nodes().size(),
                // ATAK's own area for the shape (m²), formatted in metric units
                AreaUtilities.formatArea(Area.METRIC, z.shape.getArea(), Area.METER2)));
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
