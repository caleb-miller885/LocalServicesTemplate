package com.atakmap.android.localsvctemplate.plugin.terrain;

import com.example.elevation.proto.LatLon;

import java.util.List;

import io.grpc.Status;
import io.grpc.StatusException;

/** Spherical-earth geodesy: great-circle distances, points along them, and input checks. */
final class Geo {
    /** Mean earth radius (IUGG), metres. */
    static final double EARTH_RADIUS_M = 6_371_008.8;

    private Geo() {
    }

    /** Points as parallel arrays: lat[i], lon[i] (degrees) and dist[i] (metres along the path). */
    static final class Path {
        final double[] lat;
        final double[] lon;
        final double[] dist;
        final double length;

        Path(double[] lat, double[] lon, double[] dist, double length) {
            this.lat = lat;
            this.lon = lon;
            this.dist = dist;
            this.length = length;
        }

        int size() {
            return lat.length;
        }
    }

    /** Angle between two points at the earth's centre, radians (haversine). */
    static double centralAngle(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    static double distance(double lat1, double lon1, double lat2, double lon2) {
        return centralAngle(lat1, lon1, lat2, lon2) * EARTH_RADIUS_M;
    }

    /** The point a fraction f (0..1) of the way along the great circle from 1 to 2, into out[0..1]. */
    static void interpolate(double lat1, double lon1, double lat2, double lon2, double f, double[] out) {
        double delta = centralAngle(lat1, lon1, lat2, lon2);
        if (delta < 1e-12) {
            out[0] = lat1;
            out[1] = lon1;
            return;
        }
        double p1 = Math.toRadians(lat1), l1 = Math.toRadians(lon1);
        double p2 = Math.toRadians(lat2), l2 = Math.toRadians(lon2);
        double s1 = Math.sin((1 - f) * delta) / Math.sin(delta);
        double s2 = Math.sin(f * delta) / Math.sin(delta);
        double x = s1 * Math.cos(p1) * Math.cos(l1) + s2 * Math.cos(p2) * Math.cos(l2);
        double y = s1 * Math.cos(p1) * Math.sin(l1) + s2 * Math.cos(p2) * Math.sin(l2);
        double z = s1 * Math.sin(p1) + s2 * Math.sin(p2);
        out[0] = Math.toDegrees(Math.atan2(z, Math.hypot(x, y)));
        out[1] = Math.toDegrees(Math.atan2(y, x));
    }

    /** The waypoints as they are, with distances along the polyline. */
    static Path polyline(List<LatLon> waypoints) {
        int n = waypoints.size();
        double[] lat = new double[n], lon = new double[n], dist = new double[n];
        for (int i = 0; i < n; i++) {
            lat[i] = waypoints.get(i).getLat();
            lon[i] = waypoints.get(i).getLon();
            dist[i] = i == 0 ? 0 : dist[i - 1] + distance(lat[i - 1], lon[i - 1], lat[i], lon[i]);
        }
        return new Path(lat, lon, dist, dist[n - 1]);
    }

    /**
     * count points along the polyline by great-circle length: count == 1 is the midpoint;
     * count >= 2 are evenly spaced with both endpoints included (exactly the first and last
     * waypoints).
     */
    static Path resample(List<LatLon> waypoints, int count) {
        Path in = polyline(waypoints);
        double[] lat = new double[count], lon = new double[count], dist = new double[count];
        double[] p = new double[2];
        int seg = 0; // the segment [seg, seg+1] holding the current target; targets only increase
        for (int i = 0; i < count; i++) {
            double target = count == 1 ? in.length / 2 : in.length * i / (count - 1);
            if (count > 1 && i == count - 1) { // exact last waypoint, no rounding drift
                lat[i] = in.lat[in.size() - 1];
                lon[i] = in.lon[in.size() - 1];
                dist[i] = in.length;
                continue;
            }
            while (seg < in.size() - 2 && in.dist[seg + 1] < target)
                seg++;
            if (in.size() == 1) {
                lat[i] = in.lat[0];
                lon[i] = in.lon[0];
            } else {
                double segLen = in.dist[seg + 1] - in.dist[seg];
                double f = segLen <= 0 ? 0 : Math.min(1, Math.max(0, (target - in.dist[seg]) / segLen));
                interpolate(in.lat[seg], in.lon[seg], in.lat[seg + 1], in.lon[seg + 1], f, p);
                lat[i] = p[0];
                lon[i] = p[1];
            }
            dist[i] = target;
        }
        return new Path(lat, lon, dist, in.length);
    }

    /** INVALID_ARGUMENT unless it's a real WGS84 coordinate. what: e.g. "waypoints[3]". */
    static void check(LatLon p, String what) throws StatusException {
        if (!(p.getLat() >= -90 && p.getLat() <= 90))
            throw invalid(what + ": latitude " + p.getLat() + " is not in -90..90");
        if (!(p.getLon() >= -180 && p.getLon() <= 180))
            throw invalid(what + ": longitude " + p.getLon() + " is not in -180..180");
    }

    static StatusException invalid(String message) {
        return Status.INVALID_ARGUMENT.withDescription(message).asException();
    }
}
