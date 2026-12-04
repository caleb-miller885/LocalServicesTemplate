package com.atakmap.android.localsvctemplate.plugin.terrain;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SharedMemory;
import android.system.ErrnoException;

import com.atakmap.android.localsvctemplate.plugin.BuildConfig;
import com.atakmap.android.localsvctemplate.plugin.GrpcChannels;
import com.atakmap.android.localsvctemplate.plugin.localsvc.AllowPackages;
import com.example.elevation.TerrainIpc;
import com.example.elevation.TerrainServiceIPC;
import com.example.localservices.ITerrainServiceIPC;
import com.example.elevation.proto.BulkElevationRequest;
import com.example.elevation.proto.BulkElevationResponse;
import com.example.elevation.proto.BulkGeoidRequest;
import com.example.elevation.proto.BulkGeoidResponse;
import com.example.elevation.proto.BulkLosRequest;
import com.example.elevation.proto.BulkLosResponse;
import com.example.elevation.proto.BulkProfileRequest;
import com.example.elevation.proto.ElevationResponse;
import com.example.elevation.proto.GeoidRequest;
import com.example.elevation.proto.GeoidResponse;
import com.example.elevation.proto.LatLon;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.elevation.proto.ProfilePoint;
import com.example.elevation.proto.ProfileRequest;
import com.example.elevation.proto.ProfileResponse;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.grpc.Status;
import io.grpc.StatusException;

/**
 * The TAK terrain service: elevation.proto's Elevation service (as {@link TerrainServiceIPC}) on
 * ATAK's elevation data. An Android service in the plugin's own ":terrain" process (manifest), so
 * other apps can bind to it; ATAK's elevation is only in ATAK's process, so it gets it from there:
 *
 *   ATAK (TakElevation)  --bind, ITerrainSetup.attach(ITakElevation)-->  here
 *   services app         --bind ACTION_TERRAIN, ITerrainServiceIPC---->  here --tiles--> ATAK
 *
 * Calls made before ATAK attaches, or after it has gone, fail with UNAVAILABLE.
 *
 * Every height is sampled from {@link TileCache}'s tiles of ATAK's data. Profiles are sampled
 * once at the points asked for (the waypoints, or max_points along the path) and those heights
 * are what's returned - nothing is resampled after. Line of sight is a profile from `from` to
 * `to`, a point every ~30 m (the tiles' spacing), then geometry.
 *
 * Every call checks its whole request first (INVALID_ARGUMENT, naming the bad item), then
 * computes on the calling (Binder) thread.
 */
public class TerrainService extends Service implements TerrainServiceIPC {

    /** What the local services app binds with. Anything else (ATAK) gets ITerrainSetup. */
    public static final String ACTION_TERRAIN = "com.example.localservices.TERRAIN";

    static final int MAX_PROFILE_WAYPOINTS = 100_000;
    static final int MAX_PROFILE_POINTS = 100_000;
    static final int MAX_BULK_PROFILES = 1_000;
    static final int MAX_BULK_POINTS = 100_000;
    static final int MAX_BULK_LOS = 10_000;
    static final int MAX_LOS_SAMPLES = 100_000;

    private final TileCache cache = new TileCache();
    private volatile ITakElevation tak; // null: ATAK hasn't attached

    private AllowPackages atak, atakAndServices; // who may call; set in onCreate
    // a reply's sender gets its own handle when it's sent; ours is closed after
    private final ScheduledExecutorService closer = Executors.newSingleThreadScheduledExecutor();

    // ---- the Android service ------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        atak = new AllowPackages(this, BuildConfig.ATAK_PACKAGE_NAME);
        atakAndServices = new AllowPackages(this, BuildConfig.ATAK_PACKAGE_NAME, GrpcChannels.SERVICES_PACKAGE);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return ACTION_TERRAIN.equals(intent.getAction()) ? ipc : setup;
    }

    @Override
    public void onDestroy() {
        closer.shutdown();
        super.onDestroy();
    }

    private static void check(AllowPackages callers) {
        int uid = Binder.getCallingUid();
        if (!callers.checkAuthorization(uid).isOk())
            throw new SecurityException("uid " + uid + " may not use the terrain service");
    }

    /** ATAK hands over its elevation; gets the terrain service back for the plugin's own calls. */
    private final ITerrainSetup.Stub setup = new ITerrainSetup.Stub() {
        @Override
        public ITerrainServiceIPC attach(ITakElevation tak) {
            check(atak);
            TerrainService.this.tak = tak;
            return ipc;
        }
    };

    /** The terrain service over Binder: requests and replies in shared memory, see {@link #client}. */
    private final ITerrainServiceIPC.Stub ipc = new ITerrainServiceIPC.Stub() {
        @Override
        public SharedMemory call(String method, SharedMemory request) {
            check(atakAndServices);
            try {
                SharedMemory reply = write(TerrainIpc.serve(TerrainService.this, method, read(request)));
                closer.schedule(reply::close, 10, TimeUnit.SECONDS);
                return reply;
            } catch (ErrnoException e) {
                throw new IllegalStateException("terrain service: " + e); // carried to the caller
            } finally {
                request.close();
            }
        }
    };

    /** The terrain service bound with ITerrainServiceIPC, as typed calls. */
    static TerrainServiceIPC client(ITerrainServiceIPC binder) {
        return TerrainIpc.client((method, request) -> {
            try {
                SharedMemory in = write(request);
                try {
                    SharedMemory reply = binder.call(method, in);
                    try {
                        return read(reply);
                    } finally {
                        reply.close();
                    }
                } finally {
                    in.close();
                }
            } catch (RemoteException e) {
                throw Status.UNAVAILABLE.withDescription("the terrain service went away").withCause(e).asException();
            } catch (ErrnoException e) {
                throw Status.INTERNAL.withDescription("shared memory: " + e).asException();
            }
        });
    }

    /** Bytes in shared memory as an int length then the bytes: replies can be MBs, past Binder's 1 MB. */
    private static SharedMemory write(byte[] data) throws ErrnoException {
        SharedMemory mem = SharedMemory.create("terrain-ipc", 4 + data.length);
        ByteBuffer b = mem.mapReadWrite();
        try {
            b.putInt(data.length).put(data);
        } finally {
            SharedMemory.unmap(b);
        }
        return mem;
    }

    private static byte[] read(SharedMemory mem) throws ErrnoException {
        ByteBuffer b = mem.mapReadOnly();
        try {
            byte[] out = new byte[b.getInt()];
            b.get(out);
            return out;
        } finally {
            SharedMemory.unmap(b);
        }
    }

    // ---- heights: all from the tile cache ------------------------------------------------

    /** ATAK couldn't be reached (it closed): the call fails UNAVAILABLE. */
    static final class AtakGone extends RuntimeException {
        AtakGone(RemoteException e) {
            super(e);
        }
    }

    /** HAE (NaN = no data) and geoid height at each point. */
    private void heights(double[] lat, double[] lon, double[] hae, double[] geoid) throws StatusException {
        ITakElevation t = tak;
        if (t == null)
            throw Status.UNAVAILABLE.withDescription("no terrain: ATAK with the plugin is not running")
                    .asException();
        try {
            cache.sample(t, lat, lon, hae, geoid);
        } catch (AtakGone e) {
            throw Status.UNAVAILABLE.withDescription("ATAK went away").withCause(e).asException();
        }
    }

    /** A path's points with their heights. */
    private static final class Profile {
        final Geo.Path path;
        final double[] hae, geoid;

        Profile(Geo.Path path, double[] hae, double[] geoid) {
            this.path = path;
            this.hae = hae;
            this.geoid = geoid;
        }
    }

    /** The profile method: heights at exactly the path's points. Used by profiles and LOS alike. */
    private Profile profile(Geo.Path path) throws StatusException {
        double[] hae = new double[path.size()], geoid = new double[path.size()];
        heights(path.lat, path.lon, hae, geoid);
        return new Profile(path, hae, geoid);
    }

    // ---- calls ----------------------------------------------------------------------------------

    @Override
    public ProfileResponse getProfile(ProfileRequest request) throws StatusException {
        checkProfile(request, "");
        return profileResponse(request);
    }

    @Override
    public List<ProfileResponse> bulkProfile(BulkProfileRequest request) throws StatusException {
        int n = request.getRequestsCount();
        if (n > MAX_BULK_PROFILES)
            throw Geo.invalid(n + " requests, max " + MAX_BULK_PROFILES);
        for (int i = 0; i < n; i++) // all of them before computing any
            checkProfile(request.getRequests(i), "requests[" + i + "].");
        List<ProfileResponse> out = new ArrayList<>(n);
        for (ProfileRequest r : request.getRequestsList())
            out.add(profileResponse(r));
        return out;
    }

    @Override
    public LosResponse getLineOfSight(LosRequest request) throws StatusException {
        checkLos(request, "");
        return lineOfSight(request);
    }

    @Override
    public BulkLosResponse bulkLineOfSight(BulkLosRequest request) throws StatusException {
        int n = request.getRequestsCount();
        if (n > MAX_BULK_LOS)
            throw Geo.invalid(n + " requests, max " + MAX_BULK_LOS);
        for (int i = 0; i < n; i++)
            checkLos(request.getRequests(i), "requests[" + i + "].");
        BulkLosResponse.Builder out = BulkLosResponse.newBuilder();
        for (LosRequest r : request.getRequestsList())
            out.addResponses(lineOfSight(r));
        return out.build();
    }

    @Override
    public BulkElevationResponse bulkElevation(BulkElevationRequest request) throws StatusException {
        List<LatLon> points = request.getPointsList();
        if (points.size() > MAX_BULK_POINTS)
            throw Geo.invalid(points.size() + " points, max " + MAX_BULK_POINTS);
        for (int i = 0; i < points.size(); i++)
            Geo.check(points.get(i), "points[" + i + "]");
        double[] lat = new double[points.size()], lon = new double[points.size()];
        for (int i = 0; i < lat.length; i++) {
            lat[i] = points.get(i).getLat();
            lon[i] = points.get(i).getLon();
        }
        double[] hae = new double[lat.length], geoid = new double[lat.length];
        heights(lat, lon, hae, geoid);
        BulkElevationResponse.Builder out = BulkElevationResponse.newBuilder();
        for (int i = 0; i < lat.length; i++) {
            boolean has = !Double.isNaN(hae[i]);
            out.addResponses(ElevationResponse.newBuilder()
                    .setLat(lat[i]).setLon(lon[i])
                    .setHaeM(hae[i]).setMslM(has ? hae[i] - geoid[i] : Double.NaN)
                    .setHasData(has));
        }
        return out.build();
    }

    @Override
    public GeoidResponse getGeoid(GeoidRequest request) throws StatusException {
        Geo.check(request.getPoint(), "point");
        double lat = request.getPoint().getLat(), lon = request.getPoint().getLon();
        double[] hae = new double[1], geoid = new double[1];
        heights(new double[] { lat }, new double[] { lon }, hae, geoid);
        return GeoidResponse.newBuilder().setLat(lat).setLon(lon).setGeoidM(geoid[0]).build();
    }

    @Override
    public BulkGeoidResponse bulkGeoid(BulkGeoidRequest request) throws StatusException {
        List<LatLon> points = request.getPointsList();
        if (points.size() > MAX_BULK_POINTS)
            throw Geo.invalid(points.size() + " points, max " + MAX_BULK_POINTS);
        for (int i = 0; i < points.size(); i++)
            Geo.check(points.get(i), "points[" + i + "]");
        double[] lat = new double[points.size()], lon = new double[points.size()];
        for (int i = 0; i < lat.length; i++) {
            lat[i] = points.get(i).getLat();
            lon[i] = points.get(i).getLon();
        }
        double[] hae = new double[lat.length], g = new double[lat.length];
        heights(lat, lon, hae, g);
        BulkGeoidResponse.Builder out = BulkGeoidResponse.newBuilder();
        for (int i = 0; i < lat.length; i++)
            out.addResponses(GeoidResponse.newBuilder().setLat(lat[i]).setLon(lon[i]).setGeoidM(g[i]));
        return out.build();
    }

    // ---- checks -----------------------------------------------------------------------------

    private static void checkProfile(ProfileRequest r, String prefix) throws StatusException {
        int n = r.getWaypointsCount();
        if (n == 0)
            throw Geo.invalid(prefix + "waypoints: at least one is needed");
        if (n > MAX_PROFILE_WAYPOINTS)
            throw Geo.invalid(prefix + "waypoints: " + n + ", max " + MAX_PROFILE_WAYPOINTS);
        if (r.getMaxPoints() < 0 || r.getMaxPoints() > MAX_PROFILE_POINTS)
            throw Geo.invalid(prefix + "max_points: " + r.getMaxPoints() + " is not in 0.." + MAX_PROFILE_POINTS);
        for (int i = 0; i < n; i++)
            Geo.check(r.getWaypoints(i), prefix + "waypoints[" + i + "]");
    }

    private static void checkLos(LosRequest r, String prefix) throws StatusException {
        if (!r.hasFrom() || !r.hasTo())
            throw Geo.invalid(prefix + "from and to are both needed");
        Geo.check(r.getFrom(), prefix + "from");
        Geo.check(r.getTo(), prefix + "to");
        if (!Double.isFinite(r.getFromHeightM()) || !Double.isFinite(r.getToHeightM()))
            throw Geo.invalid(prefix + "from_height_m and to_height_m must be numbers");
        if (!(r.getKFactor() >= 0) || Double.isInfinite(r.getKFactor()))
            throw Geo.invalid(prefix + "k_factor: " + r.getKFactor() + " must be >= 0");
        if (r.getHeightReference() == LosRequest.HeightReference.UNRECOGNIZED)
            throw Geo.invalid(prefix + "height_reference: unknown value");
    }

    // ---- computations -----------------------------------------------------------------------

    private ProfileResponse profileResponse(ProfileRequest r) throws StatusException {
        Geo.Path path = r.getMaxPoints() == 0
                ? Geo.polyline(r.getWaypointsList())
                : Geo.resample(r.getWaypointsList(), r.getMaxPoints());
        Profile p = profile(path);

        ProfileResponse.Builder out = ProfileResponse.newBuilder().setLengthM(path.length);
        int noData = 0;
        for (int i = 0; i < path.size(); i++) {
            boolean has = !Double.isNaN(p.hae[i]);
            if (!has)
                noData++;
            out.addPoints(ProfilePoint.newBuilder()
                    .setLat(path.lat[i]).setLon(path.lon[i]).setDistanceM(path.dist[i])
                    .setHaeM(p.hae[i]).setMslM(has ? p.hae[i] - p.geoid[i] : Double.NaN)
                    .setHasData(has));
        }
        return out.setNoDataCount(noData).build();
    }

    /**
     * A profile from `from` to `to` at the tiles' spacing (~30 m), then: add the earth's
     * curvature (bulge, with the k-factor) and compare each point with the straight line between
     * the two ends. Points without data don't block; the ends themselves aren't checked (the
     * observer stands there).
     */
    private LosResponse lineOfSight(LosRequest r) throws StatusException {
        LatLon a = r.getFrom(), b = r.getTo();
        double range = Geo.distance(a.getLat(), a.getLon(), b.getLat(), b.getLon());
        int n = (int) Math.min(MAX_LOS_SAMPLES, Math.max(2, Math.ceil(range / TileCache.SPACING_M) + 1));
        Profile p = profile(Geo.resample(Arrays.asList(a, b), n));
        double[] ground = p.hae;

        LosResponse.Builder out = LosResponse.newBuilder().setDistanceM(range).setSamples(n)
                .setMinClearanceM(Double.NaN).setMinClearanceDistanceM(Double.NaN)
                .setIntersectionDistanceM(Double.NaN).setIntersectionHaeM(Double.NaN);

        // the two ends of the line, as HAE
        double fromHae, toHae;
        switch (r.getHeightReference()) {
            case HAE:
                fromHae = r.getFromHeightM();
                toHae = r.getToHeightM();
                break;
            case MSL:
                fromHae = r.getFromHeightM() + p.geoid[0];
                toHae = r.getToHeightM() + p.geoid[n - 1];
                break;
            default: // AGL
                if (Double.isNaN(ground[0]) || Double.isNaN(ground[n - 1]))
                    return out.setResult(LosResponse.Result.NO_DATA)
                            .setFromHaeM(Double.NaN).setToHaeM(Double.NaN).build();
                fromHae = ground[0] + r.getFromHeightM();
                toHae = ground[n - 1] + r.getToHeightM();
        }
        out.setFromHaeM(fromHae).setToHaeM(toHae);

        double effectiveRadius = Geo.EARTH_RADIUS_M * (r.getKFactor() == 0 ? 1.0 : r.getKFactor());
        double minClear = Double.POSITIVE_INFINITY, minClearAt = Double.NaN;
        // the clearance at the previous sample, to place the crossing between samples
        double prevClear = Double.isNaN(ground[0]) ? Double.NaN : fromHae - ground[0];
        double prevD = 0;
        int noData = 0;
        boolean blocked = false;
        for (int i = 1; i < n - 1; i++) {
            if (Double.isNaN(ground[i])) {
                noData++;
                prevClear = Double.NaN;
                continue;
            }
            double d = p.path.dist[i];
            double bulge = d * (range - d) / (2 * effectiveRadius); // the earth curving up into the path
            double line = fromHae + (toHae - fromHae) * d / range;
            double clear = line - (ground[i] + bulge);
            if (clear < minClear) {
                minClear = clear;
                minClearAt = d;
            }
            if (!blocked && clear < 0) {
                blocked = true;
                // where between the previous sample and this one the line met the terrain
                double t = prevClear > 0 ? prevClear / (prevClear - clear) : 1;
                double hitD = prevD + (d - prevD) * t;
                double[] hit = new double[2];
                Geo.interpolate(a.getLat(), a.getLon(), b.getLat(), b.getLon(), hitD / range, hit);
                double prevGround = ground[i - 1];
                double hitGround = prevClear > 0 && !Double.isNaN(prevGround)
                        ? prevGround + (ground[i] - prevGround) * t : ground[i];
                out.setIntersection(LatLon.newBuilder().setLat(hit[0]).setLon(hit[1]))
                        .setIntersectionDistanceM(hitD)
                        .setIntersectionHaeM(hitGround);
            }
            prevClear = clear;
            prevD = d;
        }
        if (minClear != Double.POSITIVE_INFINITY)
            out.setMinClearanceM(minClear).setMinClearanceDistanceM(minClearAt);
        return out.setResult(blocked ? LosResponse.Result.BLOCKED : LosResponse.Result.VISIBLE)
                .setNoDataCount(noData)
                .build();
    }
}
