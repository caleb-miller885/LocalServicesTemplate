package com.atakmap.android.localsvctemplate.plugin.links;

import android.graphics.Color;

import com.atakmap.android.localsvctemplate.plugin.model.NodeDto;
import com.atakmap.android.localsvctemplate.plugin.model.Registry;
import com.atakmap.android.maps.MapGroup;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.maps.PointMapItem;
import com.atakmap.android.maps.Polyline;
import com.atakmap.android.maps.Shape;
import com.atakmap.coremap.maps.coords.GeoPoint;
import com.example.links.proto.LatLon;
import com.example.links.proto.Link;
import com.example.links.proto.LinksRequest;
import com.example.links.proto.LinksResponse;
import com.example.links.proto.Node;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Links between nodes, on the map.
 *
 * <pre>
 * LinkService links = new LinkService(mapView, registry);   // plugin start
 * links.calculate();         // one shot: clears the links, calculates them for the ticked nodes, renders
 * links.render(someLinks);   // draws any links (links.proto), wherever they came from
 * links.setAuto(true);       // calculate again whenever a ticked node moves more than 30 m
 * links.setVisible(false);   // hide the "Links" map group
 * links.dispose();           // plugin stop
 * </pre>
 *
 * {@link #render} doesn't care where links come from: anything that produces {@link Link}s can
 * draw them. {@link #calculate} is one source: the Links gRPC service, for the ticked nodes.
 * Everything here runs on the UI thread.
 */
public final class LinkService {

    /** Auto: a ticked node that moves further than this from where it was at the last calculation calculates again. */
    public static final double AUTO_MOVE_M = 30;
    private static final String GROUP = "Links";

    private final MapView mapView;
    private final Registry registry;
    private final MapGroup group;
    private boolean visible = true;

    private boolean auto;
    /** Auto: the ticked nodes' markers we listen to, and where each was at the last calculation. */
    private final Map<PointMapItem, GeoPoint> calculatedAt = new LinkedHashMap<>();

    public LinkService(MapView mapView, Registry registry) {
        this.mapView = mapView;
        this.registry = registry;
        group = mapView.getRootGroup().addGroup(GROUP);
        // auto follows the ticks: a tick or untick calculates again
        registry.setOnSelectionChanged(() -> mapView.post(() -> {
            if (auto)
                calculate();
        }));
    }

    // ---- calculate ------------------------------------------------------------------------------

    /**
     * One shot: clears the links, calculates them between the ticked nodes and renders them.
     *
     * STAND-IN: the Links endpoint doesn't exist yet, so {@link #standIn} makes the answer up. The
     * request is built for real; to use the service, replace the standIn line with
     * {@code LinksGrpc.newStub(channel).calculate(request, observer)} and call render from the
     * observer's onNext (replies arrive on the UI thread, see GrpcChannels).
     */
    public void calculate() {
        group.clearItems();
        List<NodeDto> nodes = registry.selectedNodes();
        watch(nodes);
        if (nodes.size() < 2)
            return;
        LinksRequest.Builder request = LinksRequest.newBuilder();
        for (NodeDto n : nodes) {
            GeoPoint p = n.marker.getPoint();
            request.addNodes(Node.newBuilder().setUid(n.uid()).setPosition(
                    LatLon.newBuilder().setLat(p.getLatitude()).setLon(p.getLongitude())));
        }
        render(standIn(request.build()).getLinksList());
    }

    /** Made-up links: every pair within 8 km, better the closer they are. */
    private static LinksResponse standIn(LinksRequest request) {
        LinksResponse.Builder response = LinksResponse.newBuilder();
        List<Node> nodes = request.getNodesList();
        for (int i = 0; i < nodes.size(); i++) {
            for (int j = i + 1; j < nodes.size(); j++) {
                Node a = nodes.get(i), b = nodes.get(j);
                double m = point(a).distanceTo(point(b));
                if (m > 8000)
                    continue;
                response.addLinks(Link.newBuilder()
                        .setFromUid(a.getUid()).setToUid(b.getUid())
                        .setQuality(m < 2000 ? Link.Quality.GOOD
                                : m < 4000 ? Link.Quality.MARGINAL : Link.Quality.POOR)
                        .setLabel(String.format(Locale.US, "%.1f km", m / 1000)));
            }
        }
        return response.build();
    }

    private static GeoPoint point(Node n) {
        return new GeoPoint(n.getPosition().getLat(), n.getPosition().getLon());
    }

    // ---- render ---------------------------------------------------------------------------------

    /**
     * Replaces the lines on the map with these links: one plain line each, coloured by quality,
     * that can't be tapped, edited or sent. A link to a node we don't know is skipped.
     */
    public void render(List<Link> links) {
        group.clearItems();
        for (Link l : links) {
            NodeDto a = registry.node(l.getFromUid()), b = registry.node(l.getToUid());
            if (a == null || b == null)
                continue;
            Polyline line = new Polyline("localsvctemplate.link." + l.getFromUid() + "." + l.getToUid());
            line.setPoints(new GeoPoint[] { a.marker.getPoint(), b.marker.getPoint() });
            line.setStyle(Shape.STYLE_STROKE_MASK);   // open line, no fill
            line.setStrokeColor(colour(l.getQuality()));
            line.setStrokeWeight(3);
            line.setTitle(l.getLabel());
            line.setClickable(false);
            line.setEditable(false);
            line.setMovable(false);
            line.setMetaBoolean("nevercot", true);       // never sent or saved
            line.setMetaBoolean("addToObjList", false);  // not listed one by one in Overlay Manager
            line.setVisible(visible);
            group.addItem(line);
        }
    }

    private static int colour(Link.Quality q) {
        switch (q) {
            case GOOD:
                return Color.GREEN;
            case MARGINAL:
                return Color.YELLOW;
            case POOR:
                return Color.RED;
            default:
                return Color.LTGRAY;
        }
    }

    public boolean isVisible() {
        return visible;
    }

    public void setVisible(boolean on) {
        visible = on;
        group.setVisible(on);
    }

    // ---- auto -----------------------------------------------------------------------------------

    public boolean isAuto() {
        return auto;
    }

    /** On: calculates now, then again on every move over {@link #AUTO_MOVE_M}. Off: stops listening. */
    public void setAuto(boolean on) {
        auto = on;
        if (on)
            calculate();
        else
            watch(new ArrayList<>());
    }

    /** In auto, listens to these nodes' markers (and no others) and notes where they are now. */
    private void watch(List<NodeDto> nodes) {
        for (PointMapItem m : calculatedAt.keySet())
            m.removeOnPointChangedListener(moved);
        calculatedAt.clear();
        if (!auto)
            return;
        for (NodeDto n : nodes) {
            calculatedAt.put(n.marker, n.marker.getPoint());
            n.marker.addOnPointChangedListener(moved);
        }
    }

    private final PointMapItem.OnPointChangedListener moved = this::moved;

    // ATAK calls this on whichever thread moved the marker
    private void moved(PointMapItem item) {
        mapView.post(() -> {
            GeoPoint was = calculatedAt.get(item);
            if (auto && was != null && item.getPoint().distanceTo(was) > AUTO_MOVE_M)
                calculate();
        });
    }

    public void dispose() {
        registry.setOnSelectionChanged(null);
        auto = false;
        watch(new ArrayList<>());
        mapView.getRootGroup().removeGroup(group);
    }
}
