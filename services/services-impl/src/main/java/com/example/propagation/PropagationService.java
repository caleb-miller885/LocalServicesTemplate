package com.example.propagation;

import com.example.elevation.proto.BulkProfileRequest;
import com.example.elevation.proto.ElevationGrpc;
import com.example.elevation.proto.ProfilePoint;
import com.example.elevation.proto.ProfileRequest;
import com.example.elevation.proto.ProfileResponse;
import com.example.propagation.proto.CoverageRequest;
import com.example.propagation.proto.CoverageResult;
import com.example.propagation.proto.CoverageUpdate;
import com.example.propagation.proto.GeoBounds;
import com.example.propagation.proto.LatLon;
import com.example.propagation.proto.PropagationGrpc;
import com.example.propagation.proto.Progress;
import com.google.protobuf.ByteString;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

/**
 * Coverage maps from Longley-Rice ({@link Itm}) over terrain from an Elevation service.
 *
 * <p>How a map is made, per transmitter (the radial method, as SPLAT! does it):
 * <ol>
 *   <li><b>Radials:</b> profiles from the transmitter out to the range, one every few tenths of a
 *       degree: enough that neighbouring radials are one cell apart at the range. Each has a
 *       point every cell (30 m by default, DTED2's spacing).</li>
 *   <li><b>Terrain:</b> the radials are fetched from the Elevation service with BulkProfile, a
 *       batch per call, by several worker threads at once.</li>
 *   <li><b>ITM:</b> along each radial, the loss to every point on it, using the radial up to that
 *       point as the path profile. One terrain fetch serves every cell on the radial.</li>
 *   <li><b>Image:</b> each cell takes the loss of the nearest point on the nearest radial;
 *       received power = Tx power + gains - loss; the strongest transmitter wins. Coloured
 *       weakest (purple) to strongest (yellow); below the weakest, transparent.</li>
 * </ol>
 *
 * <p>Plain Java, no Android: the same class runs in the services app (Elevation = the ATAK
 * plugin's TAK terrain service, over Binder) and on a server (Elevation = the network service).
 * The Elevation client is passed in; this class doesn't know which it is.
 */
public class PropagationService extends PropagationGrpc.PropagationImplBase {

    static final int MAX_TRANSMITTERS = 20;
    static final int MAX_IMAGE_SIDE = 2048;
    static final double MAX_RANGE_M = 100_000;
    static final double MIN_CELL_M = 10;
    /** ITM calls per request: bounds the time and the memory (4 bytes each). */
    static final long MAX_ITM_CALLS = 8_000_000;
    /** Points per BulkProfile call: replies of ~2.5 MB. */
    static final int POINTS_PER_CALL = 50_000;
    private static final double EARTH_RADIUS_M = 6_371_008.8;
    private static final long PROGRESS_EVERY_MS = 250;

    private final ElevationGrpc.ElevationBlockingStub elevation;
    private final int workers;

    /** @param elevation the Elevation service the terrain comes from */
    public PropagationService(ElevationGrpc.ElevationBlockingStub elevation) {
        this(elevation, Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())));
    }

    /** @param workers threads per coverage request, each fetching radials and running ITM */
    public PropagationService(ElevationGrpc.ElevationBlockingStub elevation, int workers) {
        this.elevation = elevation;
        this.workers = workers;
    }

    // ---- the request, with defaults filled in --------------------------------------------------

    /** The request's values with 0 replaced by defaults, checked. */
    static final class Job {
        final List<LatLon> transmitters;
        final GeoBounds bounds;
        final double rangeM, cellM, eirpDbm, rxGainDbi, weakestDbm, strongestDbm;
        final Itm.Params itm = new Itm.Params();
        final int width, height;
        final Radials[] radials;

        Job(CoverageRequest r) {
            transmitters = r.getTransmittersList();
            bounds = r.getBounds();
            rangeM = or(r.getRangeM(), 10_000);
            eirpDbm = or(r.getTxPowerDbm(), 37) + r.getTxGainDbi();
            rxGainDbi = r.getRxGainDbi();
            weakestDbm = or(r.getWeakestDbm(), -100);
            strongestDbm = or(r.getStrongestDbm(), -50);
            itm.frequencyMhz = r.getFrequencyMhz();
            itm.txHeightM = or(r.getTxHeightM(), 10);
            itm.rxHeightM = or(r.getRxHeightM(), 2);
            itm.horizontal = r.getPolarizationValue() == 1;
            itm.refractivityN = or(r.getRefractivityN(), 301);
            itm.reliability = or(r.getReliabilityPct(), 50) / 100;
            itm.confidence = or(r.getConfidencePct(), 50) / 100;
            switch (r.getGround()) {
                case POOR: itm.permittivity = 4; itm.conductivity = 0.001; break;
                case GOOD: itm.permittivity = 25; itm.conductivity = 0.020; break;
                case FRESH_WATER: itm.permittivity = 81; itm.conductivity = 0.010; break;
                case SEA_WATER: itm.permittivity = 81; itm.conductivity = 5.0; break;
                default: itm.permittivity = 15; itm.conductivity = 0.005; break;
            }
            // ITM's climate numbers: 1 equatorial .. 7 maritime temperate sea, 5 continental temperate
            int[] klim = {5, 1, 2, 3, 4, 6, 7};
            itm.climate = klim[Math.max(0, Math.min(6, r.getClimateValue()))];

            check();
            // the image: one pixel per cell, unless that's over MAX_IMAGE_SIDE
            double cell = or(r.getCellM(), 30);
            double midLat = Math.toRadians((bounds.getNorth() + bounds.getSouth()) / 2);
            double hM = Math.toRadians(bounds.getNorth() - bounds.getSouth()) * EARTH_RADIUS_M;
            double wM = Math.toRadians(bounds.getEast() - bounds.getWest()) * EARTH_RADIUS_M * Math.cos(midLat);
            cell = Math.max(cell, Math.max(hM, wM) / MAX_IMAGE_SIDE);
            cellM = cell;
            height = Math.max(1, (int) Math.ceil(hM / cell));
            width = Math.max(1, (int) Math.ceil(wM / cell));

            radials = new Radials[transmitters.size()];
            long calls = 0;
            for (int t = 0; t < radials.length; t++) {
                radials[t] = new Radials(transmitters.get(t), rangeM, cellM);
                calls += (long) radials[t].count * radials[t].points;
            }
            if (calls > MAX_ITM_CALLS)
                throw new IllegalArgumentException(String.format(Locale.US,
                        "too much to model: %,d cells along radials (max %,d). Use a larger cell "
                                + "size, a shorter range or fewer transmitters", calls, MAX_ITM_CALLS));
        }

        private void check() {
            if (transmitters.isEmpty() || transmitters.size() > MAX_TRANSMITTERS)
                throw new IllegalArgumentException("need 1.." + MAX_TRANSMITTERS + " transmitters");
            for (LatLon p : transmitters)
                if (!(Math.abs(p.getLat()) <= 89) || !(Math.abs(p.getLon()) <= 180))
                    throw new IllegalArgumentException("transmitter out of range: " + p.getLat() + ", " + p.getLon());
            GeoBounds b = bounds;
            if (!(b.getSouth() >= -89 && b.getNorth() <= 89 && b.getSouth() < b.getNorth()
                    && b.getWest() >= -180 && b.getEast() <= 180 && b.getWest() < b.getEast()))
                throw new IllegalArgumentException("bounds need south < north and west < east, within -89..89 / -180..180");
            if (!(itm.frequencyMhz >= 20 && itm.frequencyMhz <= 20_000))
                throw new IllegalArgumentException("frequency_mhz must be 20..20000");
            if (!(rangeM >= 100 && rangeM <= MAX_RANGE_M))
                throw new IllegalArgumentException("range_m must be 100.." + (int) MAX_RANGE_M);
            if (!(itm.txHeightM >= 0.5 && itm.txHeightM <= 3000 && itm.rxHeightM >= 0.5 && itm.rxHeightM <= 3000))
                throw new IllegalArgumentException("antenna heights must be 0.5..3000 m");
            if (!(itm.reliability >= 0.01 && itm.reliability <= 0.99 && itm.confidence >= 0.01 && itm.confidence <= 0.99))
                throw new IllegalArgumentException("reliability_pct and confidence_pct must be 1..99");
            if (!(itm.refractivityN >= 250 && itm.refractivityN <= 400))
                throw new IllegalArgumentException("refractivity_n must be 250..400");
            if (!(weakestDbm < strongestDbm))
                throw new IllegalArgumentException("weakest_dbm must be below strongest_dbm");
        }

        private static double or(double v, double dflt) {
            return v == 0 ? dflt : v;
        }
    }

    /** The radials around one transmitter, and the loss to every point on them. */
    static final class Radials {
        final LatLon tx;
        final int count;          // radials, evenly spaced from north, clockwise
        final int points;         // per radial, the transmitter included
        final double spacingM;    // between points
        final float[] lossDb;     // [radial * points + point]; NaN = not computed

        Radials(LatLon tx, double rangeM, double cellM) {
            this.tx = tx;
            count = Math.max(360, (int) Math.ceil(2 * Math.PI * rangeM / cellM));
            points = (int) Math.ceil(rangeM / cellM) + 1;
            spacingM = rangeM / (points - 1);
            lossDb = new float[count * points];
        }

        double bearingDeg(int radial) {
            return 360.0 * radial / count;
        }
    }

    // ---- Coverage ----------------------------------------------------------------------------

    @Override
    public void coverage(CoverageRequest request, StreamObserver<CoverageUpdate> reply) {
        ServerCallStreamObserver<CoverageUpdate> out = (ServerCallStreamObserver<CoverageUpdate>) reply;
        long t0 = System.nanoTime();
        Job job;
        try {
            job = new Job(request);
        } catch (IllegalArgumentException e) {
            out.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
            return;
        }

        // Work items: a batch of radials of one transmitter, one BulkProfile call each.
        List<int[]> batches = new ArrayList<>();
        int totalRadials = 0;
        for (int t = 0; t < job.radials.length; t++) {
            Radials r = job.radials[t];
            int per = Math.max(1, Math.min(64, POINTS_PER_CALL / r.points));
            for (int first = 0; first < r.count; first += per)
                batches.add(new int[] {t, first, Math.min(r.count, first + per)});
            totalRadials += r.count;
        }

        Stats stats = new Stats();
        AtomicInteger next = new AtomicInteger();
        // Each worker takes batches until none are left. The gRPC Context is carried onto the
        // workers, so cancelling this call (or its deadline passing) cancels their Elevation calls.
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        List<Future<?>> running = new ArrayList<>();
        Context ctx = Context.current();
        for (int w = 0; w < workers; w++)
            running.add(pool.submit(ctx.wrap(() -> {
                Itm itm = new Itm();
                for (int i; (i = next.getAndIncrement()) < batches.size(); ) {
                    if (Context.current().isCancelled())
                        return null;
                    int[] b = batches.get(i);
                    model(job, job.radials[b[0]], b[1], b[2], itm, stats);
                }
                return null;
            })));
        pool.shutdown();

        try {
            long lastProgress = 0;
            for (Future<?> f : running) {
                while (true) {
                    try {
                        f.get(50, TimeUnit.MILLISECONDS);
                        break;
                    } catch (TimeoutException e) {
                        if (out.isCancelled()) {
                            pool.shutdownNow();
                            return;
                        }
                        long now = System.nanoTime() / 1_000_000;
                        if (now - lastProgress >= PROGRESS_EVERY_MS) {
                            lastProgress = now;
                            int done = stats.radials.get();
                            out.onNext(progress(0.95 * done / totalRadials, String.format(Locale.US,
                                    "%,d of %,d radials", done, totalRadials)));
                        }
                    }
                }
            }
        } catch (ExecutionException e) {
            pool.shutdownNow();
            Throwable cause = e.getCause();
            Status s = cause instanceof StatusRuntimeException ? ((StatusRuntimeException) cause).getStatus()
                    : Status.INTERNAL.withDescription(String.valueOf(cause)).withCause(cause);
            if (!out.isCancelled())
                out.onError(Status.fromCode(s.getCode())
                        .withDescription("terrain: " + s.getDescription()).asRuntimeException());
            return;
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
            return;
        }

        out.onNext(progress(0.96, "drawing"));
        byte[] rgba = new byte[job.width * job.height * 4];
        int covered = draw(job, rgba);
        byte[] png;
        try {
            png = Png.encodeRgba(job.width, job.height, rgba);
        } catch (IOException e) {
            out.onError(Status.INTERNAL.withDescription("PNG encoding failed: " + e).asRuntimeException());
            return;
        }
        out.onNext(CoverageUpdate.newBuilder().setResult(CoverageResult.newBuilder()
                .setMimeType("image/png").setWidth(job.width).setHeight(job.height)
                .setData(ByteString.copyFrom(png)).setBounds(job.bounds)
                .setWeakestDbm(job.weakestDbm).setStrongestDbm(job.strongestDbm)
                .setProfiles(totalRadials).setProfilePoints(stats.points.get())
                .setItmCalls(stats.itmCalls.get())
                .setTerrainMs(stats.terrainNs.get() / 1e6).setItmMs(stats.itmNs.get() / 1e6)
                .setTotalMs((System.nanoTime() - t0) / 1e6).setWorkers(workers)
                .setCoveredPct(covered).setNoDataPoints(stats.noData.get()))
                .build());
        out.onCompleted();
    }

    /** Counters shared by the workers. */
    static final class Stats {
        final AtomicInteger radials = new AtomicInteger();
        final AtomicLong points = new AtomicLong(), itmCalls = new AtomicLong(), noData = new AtomicLong();
        final AtomicLong terrainNs = new AtomicLong(), itmNs = new AtomicLong();
    }

    /** Fetches radials [first, end) of one transmitter and runs ITM along each. */
    private void model(Job job, Radials r, int first, int end, Itm itm, Stats stats) {
        BulkProfileRequest.Builder req = BulkProfileRequest.newBuilder();
        for (int i = first; i < end; i++)
            req.addRequests(ProfileRequest.newBuilder()
                    .addWaypoints(com.example.elevation.proto.LatLon.newBuilder()
                            .setLat(r.tx.getLat()).setLon(r.tx.getLon()))
                    .addWaypoints(destination(r.tx, r.bearingDeg(i), r.spacingM * (r.points - 1)))
                    .setMaxPoints(r.points));

        long t = System.nanoTime();
        Iterator<ProfileResponse> replies = elevation.bulkProfile(req.build());
        // ITM's profile array: [0] = intervals, [1] = spacing, [2..] = heights. One per radial;
        // each point's path is the radial up to it, so only [0] changes between points.
        double[] pfl = new double[r.points + 2];
        Itm.Result result = new Itm.Result();
        for (int i = first; i < end; i++) {
            ProfileResponse profile = replies.next();   // blocks until it arrives
            long t1 = System.nanoTime();
            stats.terrainNs.addAndGet(t1 - t);

            List<ProfilePoint> pts = profile.getPointsList();
            if (pts.size() != r.points)
                throw Status.INTERNAL.withDescription("asked for " + r.points + " points, got "
                        + pts.size()).asRuntimeException();
            pfl[1] = r.spacingM;
            double last = 0;
            for (int k = 0; k < r.points; k++) {
                ProfilePoint p = pts.get(k);
                // no data (a void, or off the loaded DTED): carry the last height on, or sea level
                if (p.getHasData() && !Double.isNaN(p.getMslM()))
                    last = p.getMslM();
                else
                    stats.noData.incrementAndGet();
                pfl[k + 2] = last;
            }

            int base = i * r.points;
            r.lossDb[base] = Float.NaN;   // the transmitter itself
            for (int k = 1; k < r.points; k++) {
                double d = k * r.spacingM;
                double loss;
                if (k < 2) {
                    // too short for terrain to matter (or for ITM's profile analysis): free space
                    loss = 32.45 + 20 * Math.log10(job.itm.frequencyMhz) + 20 * Math.log10(d / 1000);
                } else {
                    pfl[0] = k;
                    loss = itm.pointToPoint(pfl, job.itm, result).lossDb;
                    if (!Double.isFinite(loss))
                        loss = result.freeSpaceDb;
                }
                r.lossDb[base + k] = (float) loss;
            }
            stats.itmCalls.addAndGet(r.points - 2);
            stats.points.addAndGet(r.points);
            stats.radials.incrementAndGet();
            t = System.nanoTime();
            stats.itmNs.addAndGet(t - t1);
        }
    }

    // ---- the image -----------------------------------------------------------------------------

    /** Fills rgba; returns the % of in-range cells at or above the weakest level. */
    static int draw(Job job, byte[] rgba) {
        GeoBounds b = job.bounds;
        double dLat = (b.getNorth() - b.getSouth()) / job.height;
        double dLon = (b.getEast() - b.getWest()) / job.width;
        long inRange = 0, covered = 0;
        for (int y = 0; y < job.height; y++) {
            double lat = b.getNorth() - (y + 0.5) * dLat;
            for (int x = 0; x < job.width; x++) {
                double lon = b.getWest() + (x + 0.5) * dLon;
                double best = Double.NaN;
                for (Radials r : job.radials) {
                    double loss = lossAt(r, lat, lon);
                    if (!Double.isNaN(loss)) {
                        double dbm = job.eirpDbm + job.rxGainDbi - loss;
                        if (!(dbm <= best))
                            best = dbm;
                    }
                }
                if (!Double.isNaN(best)) {
                    inRange++;
                    if (best >= job.weakestDbm)
                        covered++;
                }
                Colours.paint(best, job.weakestDbm, job.strongestDbm, rgba, (y * job.width + x) * 4);
            }
        }
        return inRange == 0 ? 0 : (int) Math.round(100.0 * covered / inRange);
    }

    /** The loss at a point: the nearest point on the nearest radial. NaN if beyond the range. */
    static double lossAt(Radials r, double lat, double lon) {
        double p1 = Math.toRadians(r.tx.getLat()), p2 = Math.toRadians(lat);
        double dp = p2 - p1, dl = Math.toRadians(lon - r.tx.getLon());
        double s = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        double d = 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(s)));
        int k = (int) Math.round(d / r.spacingM);
        if (k >= r.points)
            return Double.NaN;
        if (k == 0)
            k = 1;   // the transmitter's own cell: as its first neighbour
        double brg = Math.toDegrees(Math.atan2(Math.sin(dl) * Math.cos(p2),
                Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl)));
        int radial = (int) Math.round((brg + 360) % 360 / 360 * r.count) % r.count;
        return r.lossDb[radial * r.points + k];
    }

    /** The point a distance along a bearing from a start (great circle). */
    static com.example.elevation.proto.LatLon destination(LatLon from, double bearingDeg, double distM) {
        double p1 = Math.toRadians(from.getLat()), l1 = Math.toRadians(from.getLon());
        double brg = Math.toRadians(bearingDeg), a = distM / EARTH_RADIUS_M;
        double p2 = Math.asin(Math.sin(p1) * Math.cos(a) + Math.cos(p1) * Math.sin(a) * Math.cos(brg));
        double l2 = l1 + Math.atan2(Math.sin(brg) * Math.sin(a) * Math.cos(p1),
                Math.cos(a) - Math.sin(p1) * Math.sin(p2));
        double lon = (Math.toDegrees(l2) + 540) % 360 - 180;
        return com.example.elevation.proto.LatLon.newBuilder()
                .setLat(Math.toDegrees(p2)).setLon(lon).build();
    }

    private static CoverageUpdate progress(double fraction, String message) {
        return CoverageUpdate.newBuilder()
                .setProgress(Progress.newBuilder().setFraction(fraction).setMessage(message)).build();
    }
}
