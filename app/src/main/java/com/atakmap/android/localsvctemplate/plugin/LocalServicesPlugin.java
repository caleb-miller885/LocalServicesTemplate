
package com.atakmap.android.localsvctemplate.plugin;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.atak.plugins.impl.PluginContextProvider;
import com.atak.plugins.impl.PluginLayoutInflater;
import com.atakmap.android.localsvctemplate.plugin.coverage.CoverageDialog;
import com.atakmap.android.localsvctemplate.plugin.coverage.CoverageMap;
import com.atakmap.android.localsvctemplate.plugin.equipment.EquipmentDialog;
import com.atakmap.android.localsvctemplate.plugin.landing.LandingPane;
import com.atakmap.android.localsvctemplate.plugin.terrain.TakElevation;
import com.atakmap.android.localsvctemplate.plugin.terrain.TerrainLink;
import com.atakmap.android.localsvctemplate.plugin.terrain.TerrainService;
import com.atakmap.android.localsvctemplate.plugin.model.DetailsProvider;
import com.atakmap.android.localsvctemplate.plugin.model.NodeDto;
import com.atakmap.android.localsvctemplate.plugin.model.Registry;
import com.atakmap.android.localsvctemplate.plugin.model.WaypointDto;
import com.atakmap.android.localsvctemplate.plugin.model.ZoneDto;
import com.atakmap.android.localsvctemplate.plugin.zones.ZoneTool;
import com.atakmap.android.localsvctemplate.plugin.zones.ZoneToolbar;
import com.atakmap.android.maps.MapEvent;
import com.atakmap.android.maps.MapEventDispatcher;
import com.atakmap.android.maps.MapGroup;
import com.atakmap.android.maps.MapItem;
import com.atakmap.android.maps.MapView;
import com.atakmap.android.maps.Marker;
import com.atakmap.android.preference.AtakPreferences;
import com.atakmap.app.SettingsActivity;
import com.atakmap.app.preferences.ToolsPreferenceFragment;
import com.atakmap.coremap.maps.coords.GeoBounds;
import com.atakmap.coremap.maps.coords.GeoPoint;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.propagation.proto.CoverageRequest;
import com.example.propagation.proto.CoverageResult;
import com.example.propagation.proto.CoverageUpdate;
import com.example.propagation.proto.Progress;
import com.example.propagation.proto.PropagationGrpc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import gov.tak.api.plugin.IPlugin;
import gov.tak.api.plugin.IServiceController;
import gov.tak.api.ui.IHostUIService;
import gov.tak.api.ui.Pane;
import gov.tak.api.ui.PaneBuilder;
import gov.tak.api.ui.ToolbarItem;
import gov.tak.api.ui.ToolbarItemAdapter;
import gov.tak.platform.marshal.MarshalManager;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.StreamObserver;

public class LocalServicesPlugin implements IPlugin {

    IServiceController serviceController;
    Context pluginContext;
    IHostUIService uiService;
    ToolbarItem toolbarItem;
    Pane templatePane;

    // The two zone tools and the toolbar that holds them (zones/).
    private ZoneTool exclusionTool;
    private ZoneTool aoTool;
    private ZoneToolbar zoneToolbar;

    // Every node, waypoint and zone (model/), the details-page section that shows them, and the
    // map group the demo nodes live in.
    private final Registry registry = new Registry();
    private DetailsProvider detailsProvider;
    private MapGroup nodeGroup;

    // One listener feeds the registry. A node, waypoint or zone is recognised by its flag
    // (NodeDto.KEY_IS_NODE, WaypointDto.KEY_IS_WAYPOINT, ZoneDto.Kind's keys); anything else is
    // ignored. The zone tools tag a shape and then refresh it, so ITEM_REFRESH is what files a new
    // zone; a node feed that changes a marker's status refreshes it the same way.
    // This is the only thing that adds or removes Registry entries. Nodes from CoT (PLI, the self
    // marker, user-placed nodes) arrive here as tagged markers; a CoT handler sets the tags and
    // never calls the Registry. Only map events see removals (user delete, stale cleanup), and they
    // arrive on the UI thread, which keeps the Registry single-threaded. (README 2.7)
    private static final String[] ITEM_EVENTS = {
            MapEvent.ITEM_ADDED, MapEvent.ITEM_REFRESH, MapEvent.ITEM_REMOVED };
    private final MapEventDispatcher.MapEventDispatchListener itemListener = event -> {
        MapItem item = event.getItem();
        if (item == null)
            return;
        boolean ours = MapEvent.ITEM_REMOVED.equals(event.getType())
                ? registry.remove(item.getUID())
                : registry.onItem(item);
        if (ours && this.landing != null)   // "this.": the field is declared below
            this.landing.refresh();   // the registry tells nobody; whoever changes it redraws
    };

    private View statusStrip;   // under the action icons: output and progress
    private TextView output;
    private ProgressBar progressBar;
    private LandingPane landing;

    // The coverage map from the propagation service, drawn on the map.
    private CoverageMap coverage;   // the one coverage map on the map, with its dBm scale

    // The current connection, and which address it is for ("local" or "host:port").
    private ManagedChannel channel;
    private String channelAddress;
    // The TAK terrain service: the Elevation service on ATAK's data, running here in ATAK's
    // process, and its link to the local services app. Up from onStart to onStop.
    private TerrainService terrain;
    private TerrainLink terrainLink;
    // the tile cache switch (Tool Preferences), applied as soon as it changes
    private final SharedPreferences.OnSharedPreferenceChangeListener terrainPrefs = (sp, key) -> {
        if (LocalServicesPreferenceFragment.TILE_CACHE.equals(key) && terrain != null)
            terrain.setTileCache(sp.getBoolean(key, true));
    };

    // The long calculation in progress, so Cancel can stop it (null when none is running).
    private ClientCallStreamObserver<?> running;

    public LocalServicesPlugin(IServiceController serviceController) {
        this.serviceController = serviceController;
        final PluginContextProvider ctxProvider = serviceController
                .getService(PluginContextProvider.class);
        if (ctxProvider != null) {
            pluginContext = ctxProvider.getPluginContext();
            pluginContext.setTheme(R.style.ATAKPluginTheme);
        }

        // obtain the UI service
        uiService = serviceController.getService(IHostUIService.class);

        // initialize the toolbar button for the plugin

        // create the button and set the identifier to be well known
        // if you fail to do this, the toolbar configuration will never
        // be able to find it again after the user moves the icon.
        toolbarItem = new ToolbarItem.Builder(
                pluginContext.getString(R.string.app_name),
                MarshalManager.marshal(
                        pluginContext.getDrawable(R.drawable.ic_launcher),
                        android.graphics.drawable.Drawable.class,
                        gov.tak.api.commons.graphics.Bitmap.class))
                .setListener(new ToolbarItemAdapter() {
                    @Override
                    public void onClick(ToolbarItem item) {
                        showPane();
                    }
                }).setIdentifier(pluginContext.getPackageName())
                .build();
    }

    @Override
    public void onStart() {
        MapView mv = MapView.getMapView();
        exclusionTool = new ZoneTool(mv, ZoneDto.Kind.EXCLUSION);
        exclusionTool.register();
        aoTool = new ZoneTool(mv, ZoneDto.Kind.AO);
        aoTool.register();
        zoneToolbar = new ZoneToolbar(pluginContext, mv, exclusionTool, aoTool);
        for (String type : ITEM_EVENTS)
            mv.getMapEventDispatcher().addMapEventListener(type, itemListener);

        // nodes, waypoints and zones already on the map (e.g. zones saved from an earlier session,
        // or the self marker): they were added before the listener, so it missed their ITEM_ADDED
        for (String key : new String[] { NodeDto.KEY_IS_NODE, WaypointDto.KEY_IS_WAYPOINT,
                ZoneDto.Kind.EXCLUSION.key, ZoneDto.Kind.AO.key })
            for (MapItem item : mv.getRootGroup().deepFindItems(key, "true"))
                registry.onItem(item);
        detailsProvider = new DetailsProvider(mv.getContext(), registry);
        detailsProvider.register();
        // made now, not on the first render: it deletes coverage left on the map by an earlier
        // run that ended without onStop (restart, crash)
        coverage = new CoverageMap(mv);

        // The TAK terrain service, registered with the local services app now, not on first use:
        // the app may call it any time, for any service that needs elevation.
        terrain = new TerrainService(new TakElevation(),
                settings().getBoolean(LocalServicesPreferenceFragment.TILE_CACHE, true));
        settings().registerOnSharedPreferenceChangeListener(terrainPrefs);
        terrainLink = new TerrainLink(mv.getContext(), terrain);
        terrainLink.start();

        // the plugin is starting, add the buttons to the toolbar
        if (uiService == null)
            return;

        uiService.addToolbarItem(toolbarItem);

        // the plugin's settings under ATAK's Settings > Tool Preferences
        ToolsPreferenceFragment.register(new ToolsPreferenceFragment.ToolPreference(
                pluginContext.getString(R.string.app_name),
                pluginContext.getString(R.string.pref_tool_summary),
                LocalServicesPreferenceFragment.KEY, pluginContext.getDrawable(R.drawable.ic_launcher),
                new LocalServicesPreferenceFragment(pluginContext)));
    }

    @Override
    public void onStop() {
        ToolsPreferenceFragment.unregister(LocalServicesPreferenceFragment.KEY);
        // Closes the connections. For the local services this also lets Android stop the local
        // services app (the terrain registration is one of its bindings).
        cancelRunning();
        if (terrainLink != null) {
            settings().unregisterOnSharedPreferenceChangeListener(terrainPrefs);
            terrainLink.stop();
            terrainLink = null;
            terrain = null;
        }
        if (channel != null) {
            channel.shutdownNow();
            channel = null;
        }
        if (coverage != null) {
            coverage.dispose();
            coverage = null;
        }
        MapView mv = MapView.getMapView();
        for (String type : ITEM_EVENTS)
            mv.getMapEventDispatcher().removeMapEventListener(type, itemListener);
        detailsProvider.unregister();
        if (nodeGroup != null) {
            mv.getRootGroup().removeGroup(nodeGroup);
            nodeGroup = null;
        }
        registry.clear();
        zoneToolbar.dispose();
        exclusionTool.unregister();
        aoTool.unregister();

        // the plugin is stopping, remove the buttons from the toolbar
        if (uiService == null)
            return;

        uiService.removeToolbarItem(toolbarItem);
    }

    private void showPane() {
        // instantiate the plugin view if necessary
        if (templatePane == null) {
            View view = PluginLayoutInflater.inflate(pluginContext, R.layout.main_layout, null);
            bindViews(view);

            templatePane = new PaneBuilder(view)
                    // relative location is set to default; pane will switch location dependent on
                    // current orientation of device screen
                    .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                    // pane will take up 50% of screen width in landscape mode
                    .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.5D)
                    // pane will take up 50% of screen height in portrait mode
                    .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.5D)
                    .build();
        }


        // if the plugin pane is not visible, show it!
        if (!uiService.isPaneVisible(templatePane)) {
            uiService.showPane(templatePane, null);
        }
    }

    // ---- the pane: action icons along the top, the status strip, the lists ----------------------

    /**
     * One pane. Each icon along the top opens something and leaves the pane as it is: a toolbar
     * on the map (like ATAK's drawing button) or a dialog. A new action is one more ImageButton in
     * main_layout.xml and one line here.
     */
    private void bindViews(View view) {
        MapView mv = MapView.getMapView();
        view.findViewById(R.id.action_zones).setOnClickListener(v -> ZoneToolbar.toggle());
        view.findViewById(R.id.action_coverage).setOnClickListener(v -> {
            List<NodeDto> nodes = registry.selectedNodes();
            List<GeoPoint> sites = new ArrayList<>();
            for (NodeDto n : nodes)
                sites.add(n.marker.getPoint());
            CoverageDialog.show(mv, nodes.size() == 1 ? nodes.get(0).callsign() : nodes.size() + " nodes",
                    sites, this::coverage);
        });
        view.findViewById(R.id.action_examples).setOnClickListener(v -> showExamples());
        view.findViewById(R.id.action_settings).setOnClickListener(v ->
                SettingsActivity.start(LocalServicesPreferenceFragment.KEY, null));

        statusStrip = view.findViewById(R.id.status_strip);
        output = view.findViewById(R.id.output);
        progressBar = view.findViewById(R.id.progress);
        // the cross: cancel the call running, or (when none is) put the strip away
        view.findViewById(R.id.status_close).setOnClickListener(v -> {
            if (running != null)
                cancelRunning();
            else
                statusStrip.setVisibility(View.GONE);
        });

        landing = new LandingPane(pluginContext, view.findViewById(R.id.picture_page), registry,
                node -> EquipmentDialog.show(mv.getContext(), pluginContext, node));
        addSampleNodes();   // the map listener files them, which updates the landing pane
    }

    /** The examples, as a list to pick from. */
    private void showExamples() {
        String[] names = { pluginContext.getString(R.string.coverage_centre),
                pluginContext.getString(R.string.line_of_sight) };
        MapView mv = MapView.getMapView();
        new AlertDialog.Builder(mv.getContext())
                .setTitle(pluginContext.getString(R.string.examples))
                .setItems(names, (d, which) -> {
                    if (which == 0)
                        CoverageDialog.show(mv, "map centre",
                                Collections.singletonList(mv.getCenterPoint().get()), this::coverage);
                    else
                        lineOfSight();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** Puts a line in the status strip, showing the strip if it's put away. */
    private void show(String text) {
        output.setText(text);
        statusStrip.setVisibility(View.VISIBLE);
    }

    // ---- landing page lists ----------------------------------------------------------------

    /**
     * Made-up nodes near the map centre, as real markers so each has an ATAK details page. A real
     * node feed does the same: flag the marker as a node, set its profile and status, add it to a
     * map group. The map listener puts it in the registry; there's nothing else to call.
     */
    private void addSampleNodes() {
        MapView mv = MapView.getMapView();
        nodeGroup = mv.getRootGroup().addGroup("Nodes");
        GeoPoint c = mv.getCenterPoint().get();
        addNode("RF-03 ridge", offset(c, 0.020, -0.015), "OFFLINE", "Relay kit A",
                "rf03-vhf-radio", "rf03-mesh-radio", "rf03-gps");
        addNode("AC-02 culvert", offset(c, -0.012, 0.008), "SILENT", "Acoustic picket",
                "ac02-mesh-radio", "ac02-geophone", "ac02-battery");
        addNode("RF-01 hill 212", offset(c, 0.005, 0.010), "ONLINE", "Relay kit B",
                "rf01-vhf-radio-a", "rf01-vhf-radio-b", "rf01-mesh-radio");
        addNode("EO-01 tower", offset(c, -0.004, -0.006), "ONLINE", "EO mast");   // no equipment
    }

    /** @param equipment the ids of what's fitted; the equipment service says which are radios */
    private void addNode(String name, GeoPoint point, String status, String profile,
            String... equipment) {
        Marker m = new Marker(point, "localsvctemplate.node." + name.replace(' ', '-'));
        m.setType("a-f-G-U-C");
        m.setTitle(name);
        m.setMetaString("callsign", name);
        // the flag and details go on before the marker is added, so ITEM_ADDED sees them
        m.setMetaString(NodeDto.KEY_IS_NODE, "true");
        m.setMetaString(NodeDto.KEY_PROFILE, profile);
        m.setMetaString(NodeDto.KEY_STATUS, status);
        m.setMetaStringArrayList(NodeDto.KEY_EQUIPMENT, new ArrayList<>(Arrays.asList(equipment)));
        nodeGroup.addItem(m);
    }

    private static GeoPoint offset(GeoPoint c, double dLat, double dLon) {
        return new GeoPoint(c.getLatitude() + dLat, c.getLongitude() + dLon);
    }

    /**
     * The connection to the services: on this device, or the remote server. It's reused until
     * the address changes, and one channel carries every service on that server.
     */
    /**
     * The plugin's settings (Tool Preferences). ATAK inflates a plugin's preference screen with
     * the plugin's context, so they're saved in the plugin context's default SharedPreferences -
     * not ATAK's (AtakPreferences never sees them).
     */
    private SharedPreferences settings() {
        return android.preference.PreferenceManager.getDefaultSharedPreferences(pluginContext);
    }

    private ManagedChannel channel() {
        // from the plugin's settings (LocalServicesPreferenceFragment), read on every call
        SharedPreferences prefs = settings();
        String address = prefs.getBoolean(LocalServicesPreferenceFragment.LOCAL, true) ? "local"
                : prefs.getString(LocalServicesPreferenceFragment.REMOTE,
                        pluginContext.getString(R.string.remote_address_default)).trim();
        if (!address.equals(channelAddress)) {
            cancelRunning();
            if (channel != null)
                channel.shutdownNow();
            channel = address.equals("local")
                    ? GrpcChannels.local(MapView.getMapView().getContext())
                    : GrpcChannels.remote(address);
            channelAddress = address;
        }
        return channel;
    }

    /** The client for the Propagation service. The only difference between local and remote is
     *  the channel it uses. Another service on the same server: XxxGrpc.newStub(channel()). */
    private PropagationGrpc.PropagationStub propagation() {
        return PropagationGrpc.newStub(channel());
    }

    // Each call: build the request, then pass a StreamObserver that receives the reply - the gRPC
    // equivalent of Retrofit's Callback. Replies arrive on the UI thread (see GrpcChannels).
    //
    // withWaitForReady() = if the service isn't reachable yet (e.g. the local one is still
    // starting), wait for it instead of failing straight away. withDeadlineAfter() caps the wait.

    /**
     * Line of sight, self -> map centre (elevation.proto), from the TAK terrain service: on this
     * device, from ATAK's elevation data, whatever the local/remote setting. It runs in this
     * process, so it's called directly - off the UI thread, as it may wait on ATAK's data.
     */
    private void lineOfSight() {
        MapView mapView = MapView.getMapView();
        Marker self = mapView.getSelfMarker();
        GeoPoint from = self != null && self.getPoint().isValid() ? self.getPoint()
                : mapView.getCenterPoint().get();
        GeoPoint to = mapView.getCenterPoint().get();
        LosRequest request = LosRequest.newBuilder()
                .setFrom(com.example.elevation.proto.LatLon.newBuilder()
                        .setLat(from.getLatitude()).setLon(from.getLongitude()))
                .setTo(com.example.elevation.proto.LatLon.newBuilder()
                        .setLat(to.getLatitude()).setLon(to.getLongitude()))
                .setFromHeightM(2)      // eye height, above the ground (AGL, the default)
                .setToHeightM(2)
                .build();

        show("line of sight self -> map centre...");
        TerrainService service = terrain;
        new Thread(() -> {
            try {
                LosResponse r = service.getLineOfSight(request);
                String text;
                switch (r.getResult()) {
                    case VISIBLE:
                        text = String.format(Locale.US,
                                "line of sight -> clear over %.0f m (lowest %.1f m above ground)",
                                r.getDistanceM(), r.getMinClearanceM());
                        break;
                    case BLOCKED:
                        text = String.format(Locale.US, "line of sight -> blocked %.0f m along %.0f m",
                                r.getIntersectionDistanceM(), r.getDistanceM());
                        break;
                    default:
                        text = "line of sight -> no elevation data at one end";
                }
                if (r.getNoDataCount() > 0)
                    text += String.format(Locale.US, " (%d of %d samples had no elevation data)",
                            r.getNoDataCount(), r.getSamples());
                String shown = text;
                mapView.post(() -> show(shown));
            } catch (Exception e) {
                mapView.post(() -> showError("line of sight", e));
            }
        }, "line-of-sight").start();
    }

    /**
     * A coverage map (propagation.proto): one streaming call. Progress arrives while the service
     * fetches terrain and runs Longley-Rice, then the image and what it took. Cancel = cancel the
     * call, which stops the service's work too.
     */
    private void coverage(CoverageRequest request) {
        startLong("coverage...");
        propagation().withWaitForReady().withDeadlineAfter(10, TimeUnit.MINUTES)
                .coverage(request, new LongCall<CoverageRequest, CoverageUpdate>("coverage") {
                    @Override
                    public void onNext(CoverageUpdate update) {
                        if (update.hasProgress()) {
                            showProgress(update.getProgress());
                        } else if (update.hasResult()) {
                            CoverageResult r = update.getResult();
                            showCoverage(r);
                            show(String.format(Locale.US,
                                    "coverage -> %d%% covered, %dx%d px, %.1f s\n"
                                            + "%,d profiles (%,d pts), terrain %.1f s, %,d ITM %.1f s (%d workers)%s",
                                    r.getCoveredPct(), r.getWidth(), r.getHeight(), r.getTotalMs() / 1000,
                                    r.getProfiles(), r.getProfilePoints(), r.getTerrainMs() / 1000,
                                    r.getItmCalls(), r.getItmMs() / 1000, r.getWorkers(),
                                    r.getNoDataPoints() > 0 ? String.format(Locale.US,
                                            ", %,d pts no data", r.getNoDataPoints()) : ""));
                        }
                    }
                });
    }

    // ---- the coverage map on the map (coverage/) ----------------------------------------------

    /**
     * Puts the image on the map as an ATAK image overlay, replacing the previous one. Tap its
     * outline for ATAK's radial (delete, show/hide, transparency...); send it from Overlay Manager.
     */
    private void showCoverage(CoverageResult r) {
        if (coverage == null)
            return;   // stopped
        com.example.propagation.proto.GeoBounds b = r.getBounds();
        try {
            coverage.setScale(r.getStrongestDbm(), r.getWeakestDbm());
            coverage.show(r.getData().toByteArray(),
                    new GeoBounds(b.getNorth(), b.getWest(), b.getSouth(), b.getEast()));
        } catch (IOException e) {
            show("coverage map failed: " + e.getMessage());
        }
    }

    /**
     * The observer for the long calls. ClientResponseObserver adds beforeStart(), which hands us
     * the call so Cancel can stop it; cancelling reaches the service, which stops working.
     */
    private abstract class LongCall<Req, Resp> implements ClientResponseObserver<Req, Resp> {
        private final String label;
        private ClientCallStreamObserver<Req> call;

        LongCall(String label) {
            this.label = label;
        }

        @Override
        public void beforeStart(ClientCallStreamObserver<Req> call) {
            this.call = call;
            running = call;
        }

        @Override
        public void onError(Throwable t) {
            if (finished())
                showError(label, t);   // CANCELLED if the user pressed Cancel
        }

        @Override
        public void onCompleted() {
            finished();
        }

        /** False if a newer calculation has replaced this one: then leave the pane alone. */
        private boolean finished() {
            if (running != call)
                return false;
            running = null;
            progressBar.setVisibility(View.GONE);
            return true;
        }
    }

    private void startLong(String label) {
        cancelRunning();   // one long calculation at a time in this demo
        show(label);
        progressBar.setProgress(0);
        progressBar.setVisibility(View.VISIBLE);
    }

    private void showProgress(Progress p) {
        progressBar.setProgress((int) Math.round(p.getFraction() * 100));
        show(String.format(Locale.US, "%.0f%%  %s", p.getFraction() * 100, p.getMessage()));
    }

    /** Cancels the call; its observer then gets onError(CANCELLED). */
    private void cancelRunning() {
        if (running != null)
            running.cancel("cancelled by user", null);
    }

    /** gRPC errors carry a Status: a code (NOT_FOUND, UNAVAILABLE, DEADLINE_EXCEEDED, ...) and a
     *  description. */
    private void showError(String label, Throwable t) {
        Status status = Status.fromThrowable(t);
        show(label + " failed: " + status.getCode()
                + (status.getDescription() == null ? "" : " - " + status.getDescription()));
    }
}
