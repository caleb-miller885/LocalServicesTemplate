package com.example.calc;

import com.example.calc.proto.Algorithm;
import com.example.calc.proto.CalcGrpc;
import com.example.calc.proto.GeoBounds;
import com.example.calc.proto.HeatmapImage;
import com.example.calc.proto.LatLon;
import com.example.calc.proto.ListAlgorithmsRequest;
import com.example.calc.proto.ListAlgorithmsResult;
import com.example.calc.proto.OptimiseRouteRequest;
import com.example.calc.proto.OptimiseRouteResult;
import com.example.calc.proto.OptimiseRouteUpdate;
import com.example.calc.proto.Parameter;
import com.example.calc.proto.Progress;
import com.example.calc.proto.RangeBearingRequest;
import com.example.calc.proto.RangeBearingResult;
import com.example.calc.proto.Range;
import com.example.calc.proto.RenderHeatmapRequest;
import com.example.calc.proto.RenderHeatmapUpdate;
import com.google.protobuf.ByteString;

import java.io.IOException;
import java.util.Random;

import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

/**
 * Example calculation service, one rpc per shape of the old REST API (see calc.proto):
 * <ol>
 *   <li>{@link #rangeBearing}: request in, answer out (was a plain POST);</li>
 *   <li>{@link #optimiseRoute}: long calculation, small result (was POST + poll for JSON);</li>
 *   <li>{@link #renderHeatmap}: long calculation, large binary result (was POST + poll + image bytes).</li>
 * </ol>
 * It's plain Java, so the same class runs on the server and on the phone. On the server, Spring
 * registers it with @GrpcService, which is the only Spring-specific part.
 *
 * The long rpcs run on a gRPC worker thread and check {@code isCancelled()} as they go, so a
 * client that cancels (or whose deadline passes, or that disconnects) stops the work.
 */
public class CalcService extends CalcGrpc.CalcImplBase {

    static final double EARTH_RADIUS_M = 6_371_008.8;
    static final int PROGRESS_STEPS = 20;
    static final int MAX_POINTS = 500;
    static final int MAX_IMAGE_SIDE = 2048;

    // ---- 1. a plain request/answer -----------------------------------------------------------

    @Override
    public void rangeBearing(RangeBearingRequest request, StreamObserver<RangeBearingResult> reply) {
        String bad = !request.hasFrom() || !request.hasTo() ? "from and to are required"
                : invalid(request.getFrom()) != null ? invalid(request.getFrom()) : invalid(request.getTo());
        if (bad != null) {
            reply.onError(Status.INVALID_ARGUMENT.withDescription(bad).asRuntimeException());
            return;
        }
        reply.onNext(RangeBearingResult.newBuilder()
                .setRangeM(distanceM(request.getFrom(), request.getTo()))
                .setBearingDeg(bearingDeg(request.getFrom(), request.getTo()))
                .build());
        reply.onCompleted();
    }

    // ---- 2. a long calculation with a small result: progress, then the result ----------------

    /** What {@link #listAlgorithms} offers. Each parameter's default is what a missing value means. */
    static final ListAlgorithmsResult ALGORITHMS = ListAlgorithmsResult.newBuilder()
            .addAlgorithms(Algorithm.newBuilder()
                    .setId("two_opt").setName("Random 2-opt")
                    .setDescription("Keeps any change that makes the route shorter. Fast.")
                    .addParameters(param("iterations", "Iterations", "How many changes to try",
                            Parameter.Kind.RANGE, "20000").setRange(range(1000, 100000, 1000)))
                    .addParameters(param("seed", "Seed", "Same seed, same route",
                            Parameter.Kind.RANGE, "1").setRange(range(1, 100, 1))))
            .addAlgorithms(Algorithm.newBuilder()
                    .setId("anneal").setName("Simulated annealing")
                    .setDescription("Sometimes keeps a worse change early on, to escape a poor route.")
                    .addParameters(param("iterations", "Iterations", "How many changes to try",
                            Parameter.Kind.RANGE, "20000").setRange(range(1000, 100000, 1000)))
                    .addParameters(param("start_temperature_m", "Start temperature (m)",
                            "How much longer a change may make the route at the start",
                            Parameter.Kind.RANGE, "500").setRange(range(0, 2000, 50)))
                    .addParameters(param("move", "Move", "How a change rearranges the route",
                            Parameter.Kind.LIST, "reverse").addChoices("reverse").addChoices("swap"))
                    .addParameters(param("keep_best", "Keep best",
                            "Return the shortest route seen, not the last one",
                            Parameter.Kind.BOOL, "true"))
                    .addParameters(param("seed", "Seed", "Same seed, same route",
                            Parameter.Kind.RANGE, "1").setRange(range(1, 100, 1))))
            .build();

    @Override
    public void listAlgorithms(ListAlgorithmsRequest request, StreamObserver<ListAlgorithmsResult> reply) {
        reply.onNext(ALGORITHMS);
        reply.onCompleted();
    }

    @Override
    public void optimiseRoute(OptimiseRouteRequest request, StreamObserver<OptimiseRouteUpdate> reply) {
        ServerCallStreamObserver<OptimiseRouteUpdate> out = (ServerCallStreamObserver<OptimiseRouteUpdate>) reply;
        int n = request.getPointsCount();
        String alg = request.getAlgorithm().isEmpty() ? "two_opt" : request.getAlgorithm();
        boolean anneal = alg.equals("anneal");
        int iterations, seed;
        double startTemperature;
        boolean swap, keepBest;
        String bad = null;
        try {
            if (!anneal && !alg.equals("two_opt"))
                throw new IllegalArgumentException("unknown algorithm " + alg);
            // the old iterations field still works when no parameter is given
            int oldField = request.getIterations() == 0 ? 20_000 : request.getIterations();
            iterations = Integer.parseInt(value(request, "iterations", String.valueOf(oldField)));
            seed = Integer.parseInt(value(request, "seed", "1"));
            startTemperature = Double.parseDouble(value(request, "start_temperature_m", "500"));
            String move = value(request, "move", "reverse");
            if (!move.equals("reverse") && !move.equals("swap"))
                throw new IllegalArgumentException("move must be reverse or swap");
            swap = anneal && move.equals("swap");
            keepBest = Boolean.parseBoolean(value(request, "keep_best", "true"));
        } catch (IllegalArgumentException e) {   // NumberFormatException is one
            out.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
            return;
        }
        bad = n < 2 || n > MAX_POINTS ? "need 2.." + MAX_POINTS + " points, got " + n
                : iterations < 0 || iterations > 1_000_000 ? "iterations must be 0..1000000"
                : startTemperature < 0 ? "start_temperature_m must be >= 0"
                : null;
        for (int i = 0; bad == null && i < n; i++)
            bad = invalid(request.getPoints(i));
        if (bad != null) {
            out.onError(Status.INVALID_ARGUMENT.withDescription(bad).asRuntimeException());
            return;
        }

        double[][] d = new double[n][n];
        for (int i = 0; i < n; i++)
            for (int j = 0; j < n; j++)
                d[i][j] = distanceM(request.getPoints(i), request.getPoints(j));
        int[] order = new int[n];
        for (int i = 0; i < n; i++)
            order[i] = i;
        double initial = length(order, d);
        double current = initial;
        int[] best = order.clone();
        double bestLength = initial;

        // Each step picks a stretch i..j of the route and tries a move on it: reverse it (2-opt)
        // or swap its two ends. 2-opt keeps only moves that shorten the route; annealing also
        // keeps a longer one with a chance that falls as the temperature drops to 0. The start
        // point (index 0) stays first; the route doesn't return to it.
        Random random = new Random(seed);
        int perStep = Math.max(1, iterations / PROGRESS_STEPS);
        for (int it = 0; it < iterations; it++) {
            if (n >= 3) {
                int i = 1 + random.nextInt(n - 1), j = 1 + random.nextInt(n - 1);
                if (i > j) { int t = i; i = j; j = t; }
                if (i < j) {
                    double delta;
                    if (swap) {
                        swap(order, i, j);
                        delta = length(order, d) - current;
                        swap(order, i, j);
                    } else {
                        int a = order[i - 1], b = order[i], c = order[j];
                        delta = d[a][c] - d[a][b];
                        if (j + 1 < n) delta += d[b][order[j + 1]] - d[c][order[j + 1]];
                    }
                    double temperature = startTemperature * (1 - it / (double) iterations);
                    boolean keep = delta < -1e-9 || (anneal && temperature > 0
                            && random.nextDouble() < Math.exp(-delta / temperature));
                    if (keep) {
                        if (swap) swap(order, i, j); else reverse(order, i, j);
                        current += delta;
                        if (current < bestLength) {
                            bestLength = current;
                            best = order.clone();
                        }
                    }
                }
            }
            if ((it + 1) % perStep == 0) {
                if (out.isCancelled() || !pause(request.getSimulateMs())) return;   // client gave up: stop
                out.onNext(OptimiseRouteUpdate.newBuilder()
                        .setProgress(progress((it + 1) / (double) iterations,
                                String.format("%.0f m", current)))
                        .build());
            }
        }

        int[] result = anneal && keepBest ? best : order;   // 2-opt's last route is its best
        OptimiseRouteResult.Builder r = OptimiseRouteResult.newBuilder()
                .setLengthM(length(result, d))
                .setInitialLengthM(initial);
        for (int i : result)
            r.addOrder(i);
        out.onNext(OptimiseRouteUpdate.newBuilder().setResult(r).build());
        out.onCompleted();
    }

    private static Range range(double min, double max, double step) {
        return Range.newBuilder().setMin(min).setMax(max).setStep(step).build();
    }

    private static Parameter.Builder param(String key, String name, String description,
            Parameter.Kind kind, String defaultValue) {
        return Parameter.newBuilder().setKey(key).setName(name).setDescription(description)
                .setKind(kind).setDefaultValue(defaultValue);
    }

    /** A parameter's value as text, or the default if the request doesn't have it (or it's blank). */
    private static String value(OptimiseRouteRequest request, String key, String defaultValue) {
        String v = request.getParametersOrDefault(key, "").trim();
        return v.isEmpty() ? defaultValue : v;
    }

    // ---- 3. a long calculation with a large binary result: progress, then the image ----------

    @Override
    public void renderHeatmap(RenderHeatmapRequest request, StreamObserver<RenderHeatmapUpdate> reply) {
        ServerCallStreamObserver<RenderHeatmapUpdate> out = (ServerCallStreamObserver<RenderHeatmapUpdate>) reply;
        int w = request.getWidth() == 0 ? 1024 : request.getWidth();
        int h = request.getHeight() == 0 ? 1024 : request.getHeight();
        String bad = w < 1 || h < 1 || w > MAX_IMAGE_SIDE || h > MAX_IMAGE_SIDE
                ? "width and height must be 1.." + MAX_IMAGE_SIDE
                : invalid(request.hasBounds() ? request.getBounds() : null);
        if (bad != null) {
            out.onError(Status.INVALID_ARGUMENT.withDescription(bad).asRuntimeException());
            return;
        }

        // A made-up "signal strength" map over the requested area: a few sources, falling off
        // with distance, plus noise. Weak signal (below NO_COVERAGE) is left transparent.
        Random random = new Random(request.getSeed());
        int sources = 6;
        double[] sx = new double[sources], sy = new double[sources], power = new double[sources];
        for (int k = 0; k < sources; k++) {
            sx[k] = random.nextDouble() * w;
            sy[k] = random.nextDouble() * h;
            power[k] = 0.4 + random.nextDouble() * 0.6;
        }
        double scale2 = Math.pow(Math.min(w, h) / 6.0, 2);

        byte[] rgba = new byte[w * h * 4];
        int rowsPerStep = Math.max(1, h / PROGRESS_STEPS);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double v = 0;
                for (int k = 0; k < sources; k++)
                    v += power[k] / (1 + ((x - sx[k]) * (x - sx[k]) + (y - sy[k]) * (y - sy[k])) / scale2);
                v += (random.nextDouble() - 0.5) * 0.15;
                colour(Math.max(0, Math.min(1, v)), rgba, (y * w + x) * 4);
            }
            if ((y + 1) % rowsPerStep == 0) {
                if (out.isCancelled() || !pause(request.getSimulateMs())) return;
                out.onNext(RenderHeatmapUpdate.newBuilder()
                        .setProgress(progress(0.9 * (y + 1) / h, "rendering"))
                        .build());
            }
        }

        out.onNext(RenderHeatmapUpdate.newBuilder().setProgress(progress(0.9, "encoding")).build());
        byte[] png;
        try {
            png = Png.encodeRgba(w, h, rgba);
        } catch (IOException e) {
            out.onError(Status.INTERNAL.withDescription("PNG encoding failed: " + e).asRuntimeException());
            return;
        }

        // One message with the whole file. It can be over 4 MB, gRPC's default limit for a received
        // message, so clients raise theirs (GrpcChannels.MAX_MESSAGE_BYTES).
        out.onNext(RenderHeatmapUpdate.newBuilder().setResult(HeatmapImage.newBuilder()
                .setMimeType("image/png").setWidth(w).setHeight(h).setData(ByteString.copyFrom(png))
                .setBounds(request.getBounds())).build());
        out.onCompleted();
    }

    // ---- helpers -----------------------------------------------------------------------------

    static String invalid(GeoBounds b) {
        if (b == null) return "bounds are required";
        if (b.getSouth() < -90 || b.getNorth() > 90 || b.getSouth() >= b.getNorth())
            return "bounds need -90 <= south < north <= 90";
        if (b.getWest() < -180 || b.getEast() > 180 || b.getWest() >= b.getEast())
            return "bounds need -180 <= west < east <= 180";
        return null;
    }

    static String invalid(LatLon p) {
        if (p.getLat() < -90 || p.getLat() > 90) return "latitude out of range: " + p.getLat();
        if (p.getLon() < -180 || p.getLon() > 180) return "longitude out of range: " + p.getLon();
        return null;
    }

    /** Great-circle distance (haversine). */
    static double distanceM(LatLon a, LatLon b) {
        double p1 = Math.toRadians(a.getLat()), p2 = Math.toRadians(b.getLat());
        double dp = p2 - p1, dl = Math.toRadians(b.getLon() - a.getLon());
        double s = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(s)));
    }

    /** Initial bearing from a to b, 0..360 degrees from true north. */
    static double bearingDeg(LatLon a, LatLon b) {
        double p1 = Math.toRadians(a.getLat()), p2 = Math.toRadians(b.getLat());
        double dl = Math.toRadians(b.getLon() - a.getLon());
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    private static double length(int[] order, double[][] d) {
        double total = 0;
        for (int i = 1; i < order.length; i++)
            total += d[order[i - 1]][order[i]];
        return total;
    }

    private static void swap(int[] a, int i, int j) {
        int t = a[i];
        a[i] = a[j];
        a[j] = t;
    }

    private static void reverse(int[] a, int i, int j) {
        for (; i < j; i++, j--) {
            int t = a[i];
            a[i] = a[j];
            a[j] = t;
        }
    }

    private static Progress progress(double fraction, String message) {
        return Progress.newBuilder().setFraction(fraction).setMessage(message).build();
    }

    /** The demo's simulated work. False if the thread was interrupted (the call is being torn down). */
    private static boolean pause(int ms) {
        if (ms <= 0) return true;
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Signal below this is "no coverage": a fully transparent pixel. */
    static final double NO_COVERAGE = 0.25;

    /** 0 → blue, 1 → red, through cyan, green and yellow; transparent below NO_COVERAGE. Pixels are
     *  fully transparent or fully opaque, so ATAK can fade the whole image evenly. */
    private static void colour(double v, byte[] rgba, int at) {
        double hue = (1 - v) * 240 / 60;   // 0..4 sextants
        int i = (int) Math.floor(hue);
        double f = hue - i;
        double r, g, b;
        switch (i) {
            case 0: r = 1; g = f; b = 0; break;          // red → yellow
            case 1: r = 1 - f; g = 1; b = 0; break;      // yellow → green
            case 2: r = 0; g = 1; b = f; break;          // green → cyan
            case 3: r = 0; g = 1 - f; b = 1; break;      // cyan → blue
            default: r = 0; g = 0; b = 1; break;         // blue
        }
        rgba[at] = (byte) Math.round(r * 255);
        rgba[at + 1] = (byte) Math.round(g * 255);
        rgba[at + 2] = (byte) Math.round(b * 255);
        rgba[at + 3] = (byte) (v < NO_COVERAGE ? 0 : 255);
    }
}
