package com.atakmap.android.localsvctemplate.plugin.model;

import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.Marker;
import com.atakmap.android.maps.Shape;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every node, waypoint and zone the plugin knows, by map item UID: the source of truth. It's fed
 * by one map listener (ITEM_ADDED / ITEM_REFRESH / ITEM_REMOVED → {@link #onItem} /
 * {@link #remove}). It tells nobody when it changes (except the selection, see
 * {@link #setOnSelectionChanged}): it's plain shared data. Whoever changes it and
 * has something on screen redraws that itself, and everyone else reads it when they need it.
 *
 * Assignment: a new zone starts with the nodes ticked in the node list; after that only
 * {@link #assign} changes it (the zone's tick boxes). A node that appears later starts unassigned
 * in every zone; a node that goes is taken off every zone.
 *
 * <h3>Shared by the pane and the services</h3>
 * The plugin makes one Registry and hands the same object to the landing pane, the zone tools and
 * any service that needs it. Nobody holds a reference to its maps or sets: the pane writes through
 * methods ({@link #select}, {@link #assign}) and everyone reads through methods
 * ({@link #isSelected}, {@link #selectedNodes}). So the rules live in one place, and saving the
 * selection, or telling someone it changed, is a change to one method.
 *
 * <h3>Threads</h3>
 * Everything is called on the UI thread except the selection reads ({@link #isSelected},
 * {@link #selectedNodes}), which are safe from any thread. Map events, the pane's tick boxes and
 * gRPC callbacks all arrive on the UI thread, so the maps need no locking. The selection is the
 * one thing a background worker is likely to want ("which nodes do I send this to?"), so it's
 * guarded:
 * <ul>
 * <li>Every read and write of {@link #selected} is inside {@code synchronized (selected)}. Only one
 *     thread at a time can be inside a block on the same object, so a reader never sees the set
 *     half-way through a change, and a plain {@link java.util.HashSet} isn't corrupted by two
 *     writers. Leaving out the lock on any one access breaks this: all of them need it.</li>
 * <li>{@link #selectedNodes} returns a copy made inside the lock. The caller can loop over it
 *     as long as it likes, with no lock held, while the user keeps ticking; looping over the live
 *     set while the pane changes it would throw ConcurrentModificationException.</li>
 *  * </ul>
 */
public class Registry {


    private final Map<String, NodeDto> nodes = new LinkedHashMap<>();
    private final Map<String, WaypointDto> waypoints = new LinkedHashMap<>();
    private final Map<String, ZoneDto> zones = new LinkedHashMap<>();
    /** Nodes ticked in the node list. Lock: itself (see the class comment). */
    private final Set<NodeDto> selected = new LinkedHashSet<>();
    /** Told after the selection changes; null for nobody. */
    private volatile Runnable onSelectionChanged;

    public Collection<NodeDto> nodes() {
        return nodes.values();
    }

    /** In visiting order. */
    public List<WaypointDto> waypoints() {
        List<WaypointDto> l = new ArrayList<>(waypoints.values());
        l.sort(Comparator.comparingInt(WaypointDto::order));
        return l;
    }

    public Collection<ZoneDto> zones() {
        return zones.values();
    }

    public NodeDto node(String uid) {
        return nodes.get(uid);
    }

    public ZoneDto zone(String uid) {
        return zones.get(uid);
    }

    /** True if the UID is a node, waypoint or zone here. */
    public boolean contains(String uid) {
        return nodes.containsKey(uid) || waypoints.containsKey(uid) || zones.containsKey(uid);
    }

    /**
     * A map item was added or refreshed: files it as a node, waypoint or zone by its flags, or
     * ignores it. A refresh of a known item keeps its state (a node's tick, a zone's nodes).
     *
     * @return true if it's ours (a node, waypoint or zone), so the caller knows to redraw
     */
    public boolean onItem(MapItem item) {
        String uid = item.getUID();
        if (NodeDto.isNode(item)) {
            NodeDto node = nodes.get(uid);
            if (node != null)
                node.update();
            else
                nodes.put(uid, node = new NodeDto((Marker) item));
            return true;
        } else if (WaypointDto.isWaypoint(item)) {
            WaypointDto waypoint = waypoints.get(uid);
            if (waypoint == null)
                waypoints.put(uid, waypoint = new WaypointDto((Marker) item));
            return true;
        } else if (ZoneDto.kindOf(item) != null) {
            ZoneDto zone = zones.get(uid);
            if (zone == null) {
                zones.put(uid, zone = new ZoneDto((Shape) item, ZoneDto.kindOf(item)));
                zone.nodes.addAll(selectedNodes());
            }
            return true;
        }
        return false;   // anything else isn't ours
    }

    /** Ticks or unticks a node in the node list. Any thread. */
    public void select(NodeDto node, boolean on) {
        boolean changed;
        synchronized (selected) {
            changed = on ? selected.add(node) : selected.remove(node);
        }
        if (changed)
            selectionChanged();
    }

    /**
     * The one exception to "tells nobody": whoever follows the selection (the link service) is
     * told after a tick, an untick, or a ticked node going away, on the thread that changed it.
     * One listener; null to stop.
     */
    public void setOnSelectionChanged(Runnable listener) {
        onSelectionChanged = listener;
    }

    private void selectionChanged() {
        Runnable r = onSelectionChanged;
        if (r != null)
            r.run();
    }

    /** Whether a node is ticked in the node list. Any thread. */
    public boolean isSelected(NodeDto node) {
        synchronized (selected) {
            return selected.contains(node);
        }
    }

    /**
     * The nodes ticked in the node list, in the order they were ticked. Any thread. It's a copy:
     * later ticks don't change it, and the caller may loop over it or keep it.
     */
    public List<NodeDto> selectedNodes() {
        synchronized (selected) {
            return new ArrayList<>(selected);
        }
    }

    /** Assigns a node to a zone, or takes it off. */
    public void assign(ZoneDto zone, NodeDto node, boolean assigned) {
        if (assigned) {
            if (!zone.nodes.contains(node))   // a list: don't add it twice
                zone.nodes.add(node);
        } else {
            zone.nodes.remove(node);
        }
    }

    /**
     * Removes a node, waypoint or zone by UID; does nothing if it isn't one of ours.
     *
     * @return true if it was ours, so the caller knows to redraw
     */
    public boolean remove(String uid) {
        NodeDto node = nodes.remove(uid);
        if (node != null) {
            boolean wasSelected;
            synchronized (selected) {
                wasSelected = selected.remove(node);
            }
            for (ZoneDto z : zones.values())
                z.nodes.remove(node);
            if (wasSelected)
                selectionChanged();
        }
        // | not ||: all three removes must run
        return node != null | waypoints.remove(uid) != null | zones.remove(uid) != null;
    }

    public void clear() {
        for (String uid : allUids())
            remove(uid);
    }

    private List<String> allUids() {
        List<String> uids = new ArrayList<>(nodes.keySet());
        uids.addAll(waypoints.keySet());
        uids.addAll(zones.keySet());
        return uids;
    }

}
