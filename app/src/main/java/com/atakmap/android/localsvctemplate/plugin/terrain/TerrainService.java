package com.atakmap.android.localsvctemplate.plugin.terrain;

import com.example.elevation.proto.BulkElevationRequest;
import com.example.elevation.proto.BulkElevationResponse;
import com.example.elevation.proto.BulkGeoidRequest;
import com.example.elevation.proto.BulkGeoidResponse;
import com.example.elevation.proto.BulkLosRequest;
import com.example.elevation.proto.BulkLosResponse;
import com.example.elevation.proto.BulkProfileRequest;
import com.example.elevation.proto.ElevationGrpc;
import com.example.elevation.proto.ElevationResponse;
import com.example.elevation.proto.GeoidRequest;
import com.example.elevation.proto.GeoidResponse;
import com.example.elevation.proto.LatLon;
import com.example.elevation.proto.LosRequest;
import com.example.elevation.proto.LosResponse;
import com.example.elevation.proto.ProfilePoint;
import com.example.elevation.proto.ProfileRequest;
import com.example.elevation.proto.ProfileResponse;
import com.example.elevation.proto.StatsRequest;
import com.example.elevation.proto.StatsResponse;

import java.util.List;
import java.util.concurrent.TimeUnit;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

/**
 * elevation.proto's Elevation service: heights, profiles, line of sight and geoid heights, from
 * a {@link TerrainSource} (on the device: ATAK, over the terrain link) through a tile cache.
 *
 * Every rpc checks its whole request first (INVALID_ARGUMENT, naming the bad item), then fetches
 * whatever tiles it needs in one go, then computes. Calls run on gRPC's worker threads and may
 * block on fetches; they honour the client's deadline (default 30 s).
 */
public final class TerrainService extends ElevationGrpc.ElevationImplBase {

    public static final long DEFAULT_CACHE_BYTES = 64L * 1024 * 1024;

    static final int MAX_PROFILE_WAYPOINTS = 100_000;
    static final int MAX_PROFILE_POINTS = 100_000;
    static final int MAX_BULK_PROFILES = 1_000;
    static final int MAX_BULK_POINTS = 100_000;
    static final int MAX_BULK_LOS = 10_000;
    static final int MAX_LOS_SAMPLES = 100_000;
    private static final long DEFAULT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final TerrainSource source;
    private final TileCache cache;
    private final long started = System.nanoTime();

    public TerrainService(TerrainSource source) {
        this(source, DEFAULT_CACHE_BYTES);
    }

    public TerrainService(TerrainSource source, long cacheBytes) {
        this.source = source;
        this.cache = new TileCache(source, cacheBytes);
    }

    // ---- rpcs -------------------------------------------------------------------------------

    @Override
    public void getProfile(ProfileRequest request, StreamObserver<ProfileResponse> reply) {
        try {
            checkProfile(request, "");
            reply.onNext(profile(request, deadline()));
            reply.onCompleted();
        } catch (StatusException e) {
            reply.onError(e);
        }
    }

    @Override
    public void bulkProfile(BulkProfileRequest request, StreamObserver<ProfileResponse> reply) {
        ServerCallStreamObserver<ProfileResponse> out = (ServerCallStreamObserver<ProfileResponse>) reply;
        try {
            int n = request.getRequestsCount();
            if (n > MAX_BULK_PROFILES)
                throw Geo.invalid(n + " requests, max " + MAX_BULK_PROFILES);
            for (int i = 0; i < n; i++) // all of them before sending any
                checkProfile(request.getRequests(i), "requests[" + i + "].");
            long deadline = deadline();
            for (int i = 0; i < n && !out.isCancelled(); i++)
                out.onNext(profile(request.getRequests(i), deadline));
            out.onCompleted();
        } catch (StatusException e) {
            out.onError(e);
        }
    }

    @Override
    public void getLineOfSight(LosRequest request, StreamObserver<LosResponse> reply) {
        try {
            checkLos(request, "");
            reply.onNext(lineOfSight(request, deadline()));
            reply.onCompleted();
        } catch (StatusException e) {
            reply.onError(e);
        }
    }

    @Override
    public void bulkLineOfSight(BulkLosRequest request, StreamObserver<BulkLosResponse> reply) {
        try {
            int n = request.getRequestsCount();
            if (n > MAX_BULK_LOS)
                throw Geo.invalid(n + " requests, max " + MAX_BULK_LOS);
            for (int i = 0; i < n; i++)
                checkLos(request.getRequests(i), "requests[" + i + "].");
            long deadline = deadline();
            BulkLosResponse.Builder out = BulkLosResponse.newBuilder();
            for (int i = 0; i < n; i++)
                out.addResponses(lineOfSight(request.getRequests(i), deadline));
            reply.onNext(out.build());
            reply.onCompleted();
        } catch (StatusException e) {
            reply.onError(e);
        }
    }

    @Override
    public void bulkElevation(BulkElevationRequest request, StreamObserver<BulkElevationResponse> reply) {
        try {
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
            long deadline = deadline();
            double[] hae = cache.elevations(lat, lon, deadline);
            double[] geoid = cache.geoids(lat, lon, deadline);
            BulkElevationResponse.Builder out = BulkElevationResponse.newBuilder();
            for (int i = 0; i < lat.length; i++) {
                boolean has = !Double.isNaN(hae[i]);
                out.addResponses(ElevationResponse.newBuilder()
                        .setLat(lat[i]).setLon(lon[i])
                        .setHaeM(hae[i]).setMslM(has ? hae[i] - geoid[i] : Double.NaN)
                        .setHasData(has));
            }
            reply.onNext(out.build());
            reply.onCompleted();
        } catch (StatusException e) {
            reply.onError(e);
        }
    }

    @Override
    public void getGeoid(GeoidRequest request, StreamObserver<GeoidResponse> reply) {
        try {
            Geo.check(request.getPoint(), "point");
            double lat = request.getPoint().getLat(), lon = request.getPoint().getLon();
            double g = cache.geoids(new double[] { lat }, new double[] { lon }, deadline())[0];
            reply.onNext(GeoidResponse.newBuilder().setLat(lat).setLon(lon).setGeoidM(g).build());
            reply.onCompleted();
        } catch (StatusException e) {
            reply.onError(e);
        }
    }

    @Override
    public void bulkGeoid(BulkGeoidRequest request, StreamObserver<BulkGeoidResponse> reply) {
        try {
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
            double[] g = cache.geoids(lat, lon, deadline());
            BulkGeoidResponse.Builder out = BulkGeoidResponse.newBuilder();
            for (int i = 0; i < lat.length; i++)
                out.addResponses(GeoidResponse.newBuilder().setLat(lat[i]).setLon(lon[i]).setGeoidM(g[i]));
            reply.onNext(out.build());
            reply.onCompleted();
        } catch (StatusException e) {
            reply.onError(e);
        }
    }

    @Override
    public void getStats(StatsRequest request, StreamObserver<StatsResponse> reply) {
        StatsResponse.Builder out = StatsResponse.newBuilder()
                .setProviderAttached(source.attached())
                .setProviderAttachCount(source.attachCount())
                .setUptimeMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        cache.stats(out);
        reply.onNext(out.build());
        reply.onCompleted();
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

    private ProfileResponse profile(ProfileRequest r, long deadline) throws StatusException {
        Geo.Path path = r.getMaxPoints() == 0
                ? Geo.polyline(r.getWaypointsList())
                : Geo.resample(r.getWaypointsList(), r.getMaxPoints());
        double[] hae = cache.elevations(path.lat, path.lon, deadline);
        double[] geoid = cache.geoids(path.lat, path.lon, deadline);

        ProfileResponse.Builder out = ProfileResponse.newBuilder().setLengthM(path.length);
        int noData = 0;
        for (int i = 0; i < path.size(); i++) {
            boolean has = !Double.isNaN(hae[i]);
            if (!has)
                noData++;
            out.addPoints(ProfilePoint.newBuilder()
                    .setLat(path.lat[i]).setLon(path.lon[i]).setDistanceM(path.dist[i])
                    .setHaeM(hae[i]).setMslM(has ? hae[i] - geoid[i] : Double.NaN)
                    .setHasData(has));
        }
        return out.setNoDataCount(noData).build();
    }

    /**
     * Samples the terrain along the great circle at the grid's spacing (~30 m), adds the earth's
     * curvature (bulge, with the k-factor), and compares each sample with the straight line
     * between the two ends. Samples without data don't block; the ends themselves aren't checked
     * (the observer stands there).
     */
    private LosResponse lineOfSight(LosRequest r, long deadline) throws StatusException {
        LatLon a = r.getFrom(), b = r.getTo();
        double range = Geo.distance(a.getLat(), a.getLon(), b.getLat(), b.getLon());
        int n = (int) Math.min(MAX_LOS_SAMPLES, Math.max(2, Math.ceil(range / TileCache.SPACING_M) + 1));

        double[] lat = new double[n], lon = new double[n], p = new double[2];
        for (int i = 0; i < n; i++) {
            Geo.interpolate(a.getLat(), a.getLon(), b.getLat(), b.getLon(), (double) i / (n - 1), p);
            lat[i] = p[0];
            lon[i] = p[1];
        }
        double[] ground = cache.elevations(lat, lon, deadline);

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
            case MSL: {
                double[] g = cache.geoids(new double[] { lat[0], lat[n - 1] },
                        new double[] { lon[0], lon[n - 1] }, deadline);
                fromHae = r.getFromHeightM() + g[0];
                toHae = r.getToHeightM() + g[1];
                break;
            }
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
            double d = range * i / (n - 1);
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
                Geo.interpolate(a.getLat(), a.getLon(), b.getLat(), b.getLon(), hitD / range, p);
                double prevGround = i == 1 ? ground[0] : ground[i - 1];
                double hitGround = prevClear > 0 && !Double.isNaN(prevGround)
                        ? prevGround + (ground[i] - prevGround) * t : ground[i];
                out.setIntersection(LatLon.newBuilder().setLat(p[0]).setLon(p[1]))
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

    /** System.nanoTime() by which the call must finish: the client's deadline, or 30 s. */
    private static long deadline() {
        Deadline d = Context.current().getDeadline();
        long left = d != null ? d.timeRemaining(TimeUnit.NANOSECONDS) : DEFAULT_TIMEOUT_NANOS;
        return System.nanoTime() + left;
    }
}
