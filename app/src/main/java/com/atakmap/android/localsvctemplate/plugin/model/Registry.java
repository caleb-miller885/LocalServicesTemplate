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
 * {@link #remove}), and tells its listeners exactly what changed, so the landing pane updates just
 * that row.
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
 * <li>Listeners are told after the lock is released. A listener runs other code (redraws a row,
 *     maybe takes another lock); doing that while holding ours is how deadlocks start.</li>
 * </ul>
 */
public class Registry {

    public interface Listener {
        /** A node was added, or its details or tick changed. */
        void onNode(NodeDto node);

        /** A waypoint was added. */
        void onWaypoint(WaypointDto waypoint);

        /** A zone was added or edited, or the nodes assigned to it changed. */
        void onZone(ZoneDto zone);

        /** A node, waypoint or zone has gone. A removed node is already off every zone. */
        void onRemoved(String uid);
    }

    private final Map<String, NodeDto> nodes = new LinkedHashMap<>();
    private final Map<String, WaypointDto> waypoints = new LinkedHashMap<>();
    private final Map<String, ZoneDto> zones = new LinkedHashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    /** Nodes ticked in the node list. Lock: itself (see the class comment). */
    private final Set<NodeDto> selected = new LinkedHashSet<>();

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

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
     */
    public void onItem(MapItem item) {
        String uid = item.getUID();
        if (NodeDto.isNode(item)) {
            NodeDto node = nodes.get(uid);
            if (node != null)
                node.update();
            else
                nodes.put(uid, node = new NodeDto((Marker) item));
            for (Listener l : listeners())
                l.onNode(node);
        } else if (WaypointDto.isWaypoint(item)) {
            WaypointDto waypoint = waypoints.get(uid);
            if (waypoint == null)
                waypoints.put(uid, waypoint = new WaypointDto((Marker) item));
            for (Listener l : listeners())
                l.onWaypoint(waypoint);
        } else if (ZoneDto.kindOf(item) != null) {
            ZoneDto zone = zones.get(uid);
            if (zone == null) {
                zones.put(uid, zone = new ZoneDto((Shape) item, ZoneDto.kindOf(item)));
                zone.nodes.addAll(selectedNodes());
            }
            for (Listener l : listeners())
                l.onZone(zone);
        }
        // anything else isn't ours
    }

    /** Ticks or unticks a node in the node list (UI thread: it tells the listeners). */
    public void select(NodeDto node, boolean on) {
        boolean changed;
        synchronized (selected) {
            changed = on ? selected.add(node) : selected.remove(node);
        }
        // outside the lock: see the class comment
        if (changed)
            for (Listener l : listeners())
                l.onNode(node);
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
        if (assigned == zone.nodes.contains(node))
            return;
        if (assigned)
            zone.nodes.add(node);
        else
            zone.nodes.remove(node);
        for (Listener l : listeners())
            l.onZone(zone);
    }

    /** Removes a node, waypoint or zone by UID; does nothing if it isn't one of ours. */
    public void remove(String uid) {
        NodeDto node = nodes.remove(uid);
        if (node != null) {
            synchronized (selected) {
                selected.remove(node);
            }
            for (ZoneDto z : zones.values())
                z.nodes.remove(node);
        }
        if (node != null | waypoints.remove(uid) != null | zones.remove(uid) != null)
            for (Listener l : listeners())
                l.onRemoved(uid);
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

    /** A copy, so a listener can add or remove listeners while being told. */
    private List<Listener> listeners() {
        return new ArrayList<>(listeners);
    }
}
