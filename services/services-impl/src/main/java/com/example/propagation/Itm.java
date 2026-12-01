package com.example.propagation;

import java.util.Arrays;

/**
 * The Longley-Rice Irregular Terrain Model (ITM), version 1.2.2, point-to-point mode: the path
 * loss between two antennas over a terrain profile. A Java port of NTIA's reference algorithm
 * (Hufford's ITM 1.2.2, as in SPLAT!'s itm.cpp), with the same names so it can be checked line
 * by line against it.
 *
 * <p>What it does with the profile: finds each antenna's radio horizon, measures the terrain's
 * roughness (delta-h), fits effective antenna heights, then blends line-of-sight, diffraction and
 * troposcatter loss depending on where the path falls, and finally applies the statistics for the
 * reliability and confidence asked for.
 *
 * <p>Not thread-safe: the model keeps state between its steps (the original's statics), so each
 * thread uses its own instance. {@link #pointToPoint} starts from scratch on every call.
 */
final class Itm {

    private static final double THIRD = 1.0 / 3.0;

    /** Inputs that stay the same for every path of a coverage run. */
    static final class Params {
        double txHeightM = 10, rxHeightM = 2;
        double frequencyMhz = 433;
        double permittivity = 15, conductivity = 0.005; // average ground
        double refractivityN = 301;
        int climate = 5;          // 1..7, 5 = continental temperate
        boolean horizontal;       // polarization
        double reliability = 0.5; // 0..1, of time and locations
        double confidence = 0.5;  // 0..1
    }

    /** One result: loss and how it was reached. */
    static final class Result {
        double lossDb;            // basic transmission loss
        double freeSpaceDb;
        int mode;                 // 0 line of sight, 1 single horizon, 2 double horizon
        int warning;              // ITM's kwx: 0 fine .. 4 parameters out of range
    }

    // ---- prop_type, propa_type, propv_type ---------------------------------------------------
    private double aref, dist, dh, ens, gme, wn, zgndReal, zgndImag;
    private final double[] hg = new double[2], he = new double[2], dl = new double[2], the = new double[2];
    private int kwx, mdp;
    private double dlsa, dx, ael, ak1, ak2, aed, emd, aes, ems, dla, tha;
    private final double[] dls = new double[2];
    private double sgc;
    private int lvar, mdvar, klim;

    // ---- the original's function-level statics -----------------------------------------------
    private double adWd1, adXd1, adAfo, adQk, adAht, adXht;   // adiff
    private double asAd, asRr, asEtq, asH0s;                   // ascat
    private double alWls;                                      // alos
    private boolean lrWlos, lrWscat;                           // lrprop
    private double lrDmin, lrXae;
    private int avKdv;                                         // avar
    private double avDexa, avDe, avVmd, avVs0, avSgl, avSgtm, avSgtp, avSgtd, avTgtd, avGm, avGp,
            avCv1, avCv2, avYv1, avYv2, avYv3, avCsm1, avCsm2, avYsm1, avYsm2, avYsm3,
            avCsp1, avCsp2, avYsp1, avYsp2, avYsp3, avCsd1, avZd, avCfm1, avCfm2, avCfm3,
            avCfp1, avCfp2, avCfp3;
    private boolean avWs, avW1;

    /**
     * The loss over a profile, ITM's point_to_point().
     *
     * @param pfl ITM's profile format: pfl[0] = number of intervals np (at least 1), pfl[1] = the
     *            spacing in metres, pfl[2 .. np+2] = the np+1 terrain heights (metres, MSL) from
     *            the transmitter to the receiver. Values past np+2 are ignored, so one buffer can
     *            hold a whole radial and serve every prefix of it.
     */
    Result pointToPoint(double[] pfl, Params p, Result out) {
        double zsys = 0;
        hg[0] = p.txHeightM;
        hg[1] = p.rxHeightM;
        klim = p.climate;
        kwx = 0;
        lvar = 5;
        mdp = -1;
        double zc = qerfi(p.confidence);
        double zr = qerfi(p.reliability);
        int np = (int) pfl[0];
        int ja = (int) (3.0 + 0.1 * pfl[0]);
        int jb = np - ja + 6;
        for (int i = ja - 1; i < jb; ++i)
            zsys += pfl[i];
        zsys /= (jb - ja + 1);
        mdvar = 12;   // "broadcast"-style: time and location variability combined
        qlrps(p.frequencyMhz, zsys, p.refractivityN, p.horizontal ? 1 : 0, p.permittivity, p.conductivity);
        qlrpfl(pfl, klim, mdvar);
        double fs = 32.45 + 20.0 * Math.log10(p.frequencyMhz) + 20.0 * Math.log10(dist / 1000.0);
        double q = dist - dla;
        out.mode = (int) q < 0 ? 0 : (int) q == 0 ? 1 : 2;
        out.lossDb = avar(zr, 0.0, zc) + fs;
        out.freeSpaceDb = fs;
        out.warning = kwx;
        return out;
    }

    // ---- terrain analysis ---------------------------------------------------------------------

    private void qlrpfl(double[] pfl, int klimx, int mdvarx) {
        double[] xl = new double[2];
        dist = pfl[0] * pfl[1];
        int np = (int) pfl[0];
        hzns(pfl);
        for (int j = 0; j < 2; j++)
            xl[j] = Math.min(15.0 * hg[j], 0.1 * dl[j]);
        xl[1] = dist - xl[1];
        dh = d1thx(pfl, xl[0], xl[1]);
        double[] z = new double[2];
        if (dl[0] + dl[1] > 1.5 * dist) {
            z1sq1(pfl, xl[0], xl[1], z);
            he[0] = hg[0] + dim(pfl[2], z[0]);
            he[1] = hg[1] + dim(pfl[np + 2], z[1]);
            for (int j = 0; j < 2; j++)
                dl[j] = Math.sqrt(2.0 * he[j] / gme) * Math.exp(-0.07 * Math.sqrt(dh / Math.max(he[j], 5.0)));
            double q = dl[0] + dl[1];
            if (q <= dist) {
                double t = dist / q;
                q = t * t;
                for (int j = 0; j < 2; j++) {
                    he[j] *= q;
                    dl[j] = Math.sqrt(2.0 * he[j] / gme) * Math.exp(-0.07 * Math.sqrt(dh / Math.max(he[j], 5.0)));
                }
            }
            for (int j = 0; j < 2; j++) {
                q = Math.sqrt(2.0 * he[j] / gme);
                the[j] = (0.65 * dh * (q / dl[j] - 1.0) - 2.0 * he[j]) / q;
            }
        } else {
            z1sq1(pfl, xl[0], 0.9 * dl[0], z);
            double za = z[0];
            z1sq1(pfl, dist - 0.9 * dl[1], xl[1], z);
            double zb = z[1];
            he[0] = hg[0] + dim(pfl[2], za);
            he[1] = hg[1] + dim(pfl[np + 2], zb);
        }
        mdp = -1;
        lvar = Math.max(lvar, 3);
        if (mdvarx >= 0) {
            mdvar = mdvarx;
            lvar = Math.max(lvar, 4);
        }
        if (klimx > 0) {
            klim = klimx;
            lvar = 5;
        }
        lrprop(0.0);
    }

    /** Each antenna's horizon: its elevation angle (the) and distance (dl). */
    private void hzns(double[] pfl) {
        int np = (int) pfl[0];
        double xi = pfl[1];
        double za = pfl[2] + hg[0];
        double zb = pfl[np + 2] + hg[1];
        double qc = 0.5 * gme;
        double q = qc * dist;
        the[1] = (zb - za) / dist;
        the[0] = the[1] - q;
        the[1] = -the[1] - q;
        dl[0] = dist;
        dl[1] = dist;
        if (np >= 2) {
            double sa = 0.0, sb = dist;
            boolean wq = true;
            for (int i = 1; i < np; i++) {
                sa += xi;
                sb -= xi;
                q = pfl[i + 2] - (qc * sa + the[0]) * sa - za;
                if (q > 0.0) {
                    the[0] += q / sa;
                    dl[0] = sa;
                    wq = false;
                }
                if (!wq) {
                    q = pfl[i + 2] - (qc * sb + the[1]) * sb - zb;
                    if (q > 0.0) {
                        the[1] += q / sb;
                        dl[1] = sb;
                    }
                }
            }
        }
    }

    /** Least-squares line through the profile between x1 and x2: its heights there, in z[0], z[1]. */
    private static void z1sq1(double[] pfl, double x1, double x2, double[] z) {
        double xn = pfl[0];
        double xa = (int) dim(x1 / pfl[1], 0.0);
        double xb = xn - (int) dim(xn, x2 / pfl[1]);
        if (xb <= xa) {
            xa = dim(xa, 1.0);
            xb = xn - dim(xn, xb + 1.0);
        }
        int ja = (int) xa, jb = (int) xb;
        int n = jb - ja;
        xa = xb - xa;
        double x = -0.5 * xa;
        xb += x;
        double a = 0.5 * (pfl[ja + 2] + pfl[jb + 2]);
        double b = 0.5 * (pfl[ja + 2] - pfl[jb + 2]) * x;
        for (int i = 2; i <= n; ++i) {
            ++ja;
            x += 1.0;
            a += pfl[ja + 2];
            b += pfl[ja + 2] * x;
        }
        a /= xa;
        b = b * 12.0 / ((xa * xa + 2.0) * xa);
        z[0] = a - b * xb;
        z[1] = a + b * (xn - xb);
    }

    /** Terrain irregularity delta-h between x1 and x2: the interdecile range about a fitted line. */
    private static double d1thx(double[] pfl, double x1, double x2) {
        int np = (int) pfl[0];
        double xa = x1 / pfl[1];
        double xb = x2 / pfl[1];
        if (xb - xa < 2.0)
            return 0.0;
        int ka = (int) (0.1 * (xb - xa + 8.0));
        ka = Math.min(Math.max(4, ka), 25);
        int n = 10 * ka - 5;
        int kb = n - ka + 1;
        double sn = n - 1;
        double[] s = new double[n + 2];
        s[0] = sn;
        s[1] = 1.0;
        xb = (xb - xa) / sn;
        int k = (int) (xa + 1.0);
        xa -= k;
        for (int j = 0; j < n; j++) {
            while (xa > 0.0 && k < np) {
                xa -= 1.0;
                ++k;
            }
            s[j + 2] = pfl[k + 2] + (pfl[k + 2] - pfl[k + 1]) * xa;
            xa = xa + xb;
        }
        double[] z = new double[2];
        z1sq1(s, 0.0, sn, z);
        xa = z[0];
        xb = (z[1] - z[0]) / sn;
        for (int j = 0; j < n; j++) {
            s[j + 2] -= xa;
            xa = xa + xb;
        }
        // qtile(n-1, s+2, ka-1) - qtile(n-1, s+2, kb-1): the ka-th and kb-th largest values
        double[] sorted = Arrays.copyOfRange(s, 2, n + 2);
        Arrays.sort(sorted);   // ascending: the k-th largest (from 0) is at n-1-k
        double d = sorted[n - ka] - sorted[n - kb];
        return d / (1.0 - 0.8 * Math.exp(-(x2 - x1) / 50.0e3));
    }

    // ---- the reference attenuation --------------------------------------------------------------

    /** Frequency, refractivity and ground: ITM's qlrps(). */
    private void qlrps(double fmhz, double zsys, double en0, int ipol, double eps, double sgm) {
        double gma = 157e-9;
        wn = fmhz / 47.7;
        ens = en0;
        if (zsys != 0.0)
            ens *= Math.exp(-zsys / 9460.0);
        gme = gma * (1.0 - 0.04665 * Math.exp(ens / 179.3));
        // zgnd = sqrt(zq - 1), zq = eps + i*376.62*sgm/wn; horizontal: zgnd / zq
        double zqr = eps, zqi = 376.62 * sgm / wn;
        double ar = zqr - 1.0, ai = zqi;
        double mod = Math.hypot(ar, ai);
        double sr = Math.sqrt((mod + ar) / 2.0);
        double si = Math.copySign(Math.sqrt((mod - ar) / 2.0), ai);
        if (ipol != 0) {
            double den = zqr * zqr + zqi * zqi;
            double r = (sr * zqr + si * zqi) / den;
            double i = (si * zqr - sr * zqi) / den;
            sr = r;
            si = i;
        }
        zgndReal = sr;
        zgndImag = si;
    }

    private void lrprop(double d) {
        double a0, a1, a2, a3, a4, a5, a6, d0, d1, d2, d3, d4, d5, d6, q;
        boolean wq;
        if (mdp != 0) {
            for (int j = 0; j < 2; j++)
                dls[j] = Math.sqrt(2.0 * he[j] / gme);
            dlsa = dls[0] + dls[1];
            dla = dl[0] + dl[1];
            tha = Math.max(the[0] + the[1], -dla * gme);
            lrWlos = false;
            lrWscat = false;
            if (wn < 0.838 || wn > 210.0)
                kwx = Math.max(kwx, 1);
            for (int j = 0; j < 2; j++)
                if (hg[j] < 1.0 || hg[j] > 1000.0)
                    kwx = Math.max(kwx, 1);
            for (int j = 0; j < 2; j++)
                if (Math.abs(the[j]) > 200e-3 || dl[j] < 0.1 * dls[j] || dl[j] > 3.0 * dls[j])
                    kwx = Math.max(kwx, 3);
            if (ens < 250.0 || ens > 400.0 || gme < 75e-9 || gme > 250e-9
                    || zgndReal <= Math.abs(zgndImag) || wn < 0.419 || wn > 420.0)
                kwx = 4;
            for (int j = 0; j < 2; j++)
                if (hg[j] < 0.5 || hg[j] > 3000.0)
                    kwx = 4;
            lrDmin = Math.abs(he[0] - he[1]) / 200e-3;
            adiff(0.0);
            lrXae = Math.pow(wn * gme * gme, -THIRD);
            d3 = Math.max(dlsa, 1.3787 * lrXae + dla);
            d4 = d3 + 2.7574 * lrXae;
            a3 = adiff(d3);
            a4 = adiff(d4);
            emd = (a4 - a3) / (d4 - d3);
            aed = a3 - emd * d3;
        }
        if (mdp >= 0) {
            mdp = 0;
            dist = d;
        }
        if (dist > 0.0) {
            if (dist > 1000e3)
                kwx = Math.max(kwx, 1);
            if (dist < lrDmin)
                kwx = Math.max(kwx, 3);
            if (dist < 1e3 || dist > 2000e3)
                kwx = 4;
        }
        if (dist < dlsa) {
            if (!lrWlos) {
                alos(0.0);
                d2 = dlsa;
                a2 = aed + d2 * emd;
                d0 = 1.908 * wn * he[0] * he[1];
                if (aed >= 0.0) {
                    d0 = Math.min(d0, 0.5 * dla);
                    d1 = d0 + 0.25 * (dla - d0);
                } else {
                    d1 = Math.max(-aed / emd, 0.25 * dla);
                }
                a1 = alos(d1);
                wq = false;
                if (d0 < d1) {
                    a0 = alos(d0);
                    q = Math.log(d2 / d0);
                    ak2 = Math.max(0.0, ((d2 - d0) * (a1 - a0) - (d1 - d0) * (a2 - a0))
                            / ((d2 - d0) * Math.log(d1 / d0) - (d1 - d0) * q));
                    wq = aed >= 0.0 || ak2 > 0.0;
                    if (wq) {
                        ak1 = (a2 - a0 - ak2 * q) / (d2 - d0);
                        if (ak1 < 0.0) {
                            ak1 = 0.0;
                            ak2 = dim(a2, a0) / q;
                            if (ak2 == 0.0)
                                ak1 = emd;
                        }
                    }
                }
                if (!wq) {
                    ak1 = dim(a2, a1) / (d2 - d1);
                    ak2 = 0.0;
                    if (ak1 == 0.0)
                        ak1 = emd;
                }
                ael = a2 - ak1 * d2 - ak2 * Math.log(d2);
                lrWlos = true;
            }
            if (dist > 0.0)
                aref = ael + ak1 * dist + ak2 * Math.log(dist);
        }
        if (dist <= 0.0 || dist >= dlsa) {
            if (!lrWscat) {
                ascat(0.0);
                d5 = dla + 200e3;
                d6 = d5 + 200e3;
                a6 = ascat(d6);
                a5 = ascat(d5);
                if (a5 < 1000.0) {
                    ems = (a6 - a5) / 200e3;
                    dx = Math.max(dlsa, Math.max(dla + 0.3 * lrXae * Math.log(47.7 * wn),
                            (a5 - aed - ems * d5) / (emd - ems)));
                    aes = (emd - ems) * dx + aed;
                } else {
                    ems = emd;
                    aes = aed;
                    dx = 10.e6;
                }
                lrWscat = true;
            }
            if (dist > dx)
                aref = aes + ems * dist;
            else
                aref = aed + emd * dist;
        }
        aref = Math.max(aref, 0.0);
    }

    /** Diffraction loss: knife edges blended with smooth earth. */
    private double adiff(double d) {
        double a, q, pk, ds, th, wa, ar, wd;
        if (d == 0) {
            q = hg[0] * hg[1];
            adQk = he[0] * he[1] - q;
            if (mdp < 0.0)
                q += 10.0;
            adWd1 = Math.sqrt(1.0 + adQk / q);
            adXd1 = dla + tha / gme;
            q = (1.0 - 0.8 * Math.exp(-dlsa / 50e3)) * dh;
            q *= 0.78 * Math.exp(-Math.pow(q / 16.0, 0.25));
            adAfo = Math.min(15.0, 2.171 * Math.log(1.0 + 4.77e-4 * hg[0] * hg[1] * wn * q));
            adQk = 1.0 / Math.hypot(zgndReal, zgndImag);
            adAht = 20.0;
            adXht = 0.0;
            for (int j = 0; j < 2; ++j) {
                a = 0.5 * dl[j] * dl[j] / he[j];
                wa = Math.pow(a * wn, THIRD);
                pk = adQk / wa;
                q = (1.607 - pk) * 151.0 * wa * dl[j] / a;
                adXht += q;
                adAht += fht(q, pk);
            }
            return 0.0;
        }
        th = tha + d * gme;
        ds = d - dla;
        q = 0.0795775 * wn * ds * th * th;
        double adiffv = aknfe(q * dl[0] / (ds + dl[0])) + aknfe(q * dl[1] / (ds + dl[1]));
        a = ds / th;
        wa = Math.pow(a * wn, THIRD);
        pk = adQk / wa;
        q = (1.607 - pk) * 151.0 * wa * th + adXht;
        ar = 0.05751 * q - 4.343 * Math.log(q) - adAht;
        q = (adWd1 + adXd1 / d) * Math.min((1.0 - 0.8 * Math.exp(-d / 50e3)) * dh * wn, 6283.2);
        wd = 25.1 / (25.1 + Math.sqrt(q));
        return ar * wd + (1.0 - wd) * adiffv + adAfo;
    }

    /** Troposcatter loss. */
    private double ascat(double d) {
        double h0, r1, r2, z0, ss, et, ett, th, q, temp;
        if (d == 0.0) {
            asAd = dl[0] - dl[1];
            asRr = he[1] / he[0];
            if (asAd < 0.0) {
                asAd = -asAd;
                asRr = 1.0 / asRr;
            }
            asEtq = (5.67e-6 * ens - 2.32e-3) * ens + 0.031;
            asH0s = -15.0;
            return 0.0;
        }
        if (asH0s > 15.0) {
            h0 = asH0s;
        } else {
            th = the[0] + the[1] + d * gme;
            r2 = 2.0 * wn * th;
            r1 = r2 * he[0];
            r2 *= he[1];
            if (r1 < 0.2 && r2 < 0.2)
                return 1001.0;
            ss = (d - asAd) / (d + asAd);
            q = asRr / ss;
            ss = Math.max(0.1, ss);
            q = Math.min(Math.max(0.1, q), 10.0);
            z0 = (d - asAd) * (d + asAd) * th * 0.25 / d;
            temp = Math.min(1.7, z0 / 8.0e3);
            temp = temp * temp * temp * temp * temp * temp;
            et = (asEtq * Math.exp(-temp) + 1.0) * z0 / 1.7556e3;
            ett = Math.max(et, 1.0);
            h0 = (h0f(r1, ett) + h0f(r2, ett)) * 0.5;
            h0 += Math.min(h0, (1.38 - Math.log(ett)) * Math.log(ss) * Math.log(q) * 0.49);
            h0 = dim(h0, 0.0);
            if (et < 1.0)
                h0 = et * h0 + (1.0 - et) * 4.343 * Math.log(Math.pow((1.0 + 1.4142 / r1)
                        * (1.0 + 1.4142 / r2), 2.0) * (r1 + r2) / (r1 + r2 + 2.8284));
            if (h0 > 15.0 && asH0s >= 0.0)
                h0 = asH0s;
        }
        asH0s = h0;
        th = tha + d * gme;
        return ahd(th * d) + 4.343 * Math.log(47.7 * wn * Math.pow(th, 4.0))
                - 0.1 * (ens - 301.0) * Math.exp(-th * d / 40e3) + h0;
    }

    /** Line-of-sight loss: two-ray with rough-ground reflection, blended with diffraction. */
    private double alos(double d) {
        if (d == 0.0) {
            alWls = 0.021 / (0.021 + wn * dh / Math.max(10e3, dlsa));
            return 0.0;
        }
        double q = (1.0 - 0.8 * Math.exp(-d / 50e3)) * dh;
        double s = 0.78 * q * Math.exp(-Math.pow(q / 16.0, 0.25));
        q = he[0] + he[1];
        double sps = q / Math.sqrt(d * d + q * q);
        // r = (sps - zgnd) / (sps + zgnd) * exp(-min(10, wn*s*sps))
        double nr = sps - zgndReal, ni = -zgndImag;
        double dr = sps + zgndReal, di = zgndImag;
        double den = dr * dr + di * di;
        double f = Math.exp(-Math.min(10.0, wn * s * sps));
        double rr = (nr * dr + ni * di) / den * f;
        double ri = (ni * dr - nr * di) / den * f;
        q = rr * rr + ri * ri;
        if (q < 0.25 || q < sps) {
            double k = Math.sqrt(sps / q);
            rr *= k;
            ri *= k;
        }
        double alosv = emd * d + aed;
        q = wn * he[0] * he[1] * 2.0 / d;
        if (q > 1.57)
            q = 3.14 - 2.4649 / q;
        double cr = Math.cos(q) + rr, ci = -Math.sin(q) + ri;
        return (-4.343 * Math.log(cr * cr + ci * ci) - alosv) * alWls + alosv;
    }

    // ---- variability -------------------------------------------------------------------------

    private static final double[] BV1 = {-9.67, -0.62, 1.26, -9.21, -0.62, -0.39, 3.15};
    private static final double[] BV2 = {12.7, 9.19, 15.5, 9.05, 9.19, 2.86, 857.9};
    private static final double[] XV1 = {144.9e3, 228.9e3, 262.6e3, 84.1e3, 228.9e3, 141.7e3, 2222.e3};
    private static final double[] XV2 = {190.3e3, 205.2e3, 185.2e3, 101.1e3, 205.2e3, 315.9e3, 164.8e3};
    private static final double[] XV3 = {133.8e3, 143.6e3, 99.8e3, 98.6e3, 143.6e3, 167.4e3, 116.3e3};
    private static final double[] BSM1 = {2.13, 2.66, 6.11, 1.98, 2.68, 6.86, 8.51};
    private static final double[] BSM2 = {159.5, 7.67, 6.65, 13.11, 7.16, 10.38, 169.8};
    private static final double[] XSM1 = {762.2e3, 100.4e3, 138.2e3, 139.1e3, 93.7e3, 187.8e3, 609.8e3};
    private static final double[] XSM2 = {123.6e3, 172.5e3, 242.2e3, 132.7e3, 186.8e3, 169.6e3, 119.9e3};
    private static final double[] XSM3 = {94.5e3, 136.4e3, 178.6e3, 193.5e3, 133.5e3, 108.9e3, 106.6e3};
    private static final double[] BSP1 = {2.11, 6.87, 10.08, 3.68, 4.75, 8.58, 8.43};
    private static final double[] BSP2 = {102.3, 15.53, 9.60, 159.3, 8.12, 13.97, 8.19};
    private static final double[] XSP1 = {636.9e3, 138.7e3, 165.3e3, 464.4e3, 93.2e3, 216.0e3, 136.2e3};
    private static final double[] XSP2 = {134.8e3, 143.7e3, 225.7e3, 93.1e3, 135.9e3, 152.0e3, 188.5e3};
    private static final double[] XSP3 = {95.6e3, 98.6e3, 129.7e3, 94.2e3, 113.4e3, 122.7e3, 122.9e3};
    private static final double[] BSD1 = {1.224, 0.801, 1.380, 1.000, 1.224, 1.518, 1.518};
    private static final double[] BZD1 = {1.282, 2.161, 1.282, 20., 1.282, 1.282, 1.282};
    private static final double[] BFM1 = {1.0, 1.0, 1.0, 1.0, 0.92, 1.0, 1.0};
    private static final double[] BFM2 = {0.0, 0.0, 0.0, 0.0, 0.25, 0.0, 0.0};
    private static final double[] BFM3 = {0.0, 0.0, 0.0, 0.0, 1.77, 0.0, 0.0};
    private static final double[] BFP1 = {1.0, 0.93, 1.0, 0.93, 0.93, 1.0, 1.0};
    private static final double[] BFP2 = {0.0, 0.31, 0.0, 0.19, 0.31, 0.0, 0.0};
    private static final double[] BFP3 = {0.0, 2.00, 0.0, 1.79, 2.00, 0.0, 0.0};

    /** The loss not exceeded for the given standard normal deviates of time, location, situation. */
    private double avar(double zzt, double zzl, double zzc) {
        double rt = 7.8, rl = 24.0, q, vs, zt, zl, zc, sgt, yr;
        int k = klim - 1;
        if (lvar > 0) {
            switch (lvar) {
                default:
                    if (klim <= 0 || klim > 7) {
                        klim = 5;
                        k = 4;
                        kwx = Math.max(kwx, 2);
                    }
                    avCv1 = BV1[k]; avCv2 = BV2[k]; avYv1 = XV1[k]; avYv2 = XV2[k]; avYv3 = XV3[k];
                    avCsm1 = BSM1[k]; avCsm2 = BSM2[k]; avYsm1 = XSM1[k]; avYsm2 = XSM2[k]; avYsm3 = XSM3[k];
                    avCsp1 = BSP1[k]; avCsp2 = BSP2[k]; avYsp1 = XSP1[k]; avYsp2 = XSP2[k]; avYsp3 = XSP3[k];
                    avCsd1 = BSD1[k]; avZd = BZD1[k];
                    avCfm1 = BFM1[k]; avCfm2 = BFM2[k]; avCfm3 = BFM3[k];
                    avCfp1 = BFP1[k]; avCfp2 = BFP2[k]; avCfp3 = BFP3[k];
                    // fall through
                case 4:
                    avKdv = mdvar;
                    avWs = avKdv >= 20;
                    if (avWs)
                        avKdv -= 20;
                    avW1 = avKdv >= 10;
                    if (avW1)
                        avKdv -= 10;
                    if (avKdv < 0 || avKdv > 3) {
                        avKdv = 0;
                        kwx = Math.max(kwx, 2);
                    }
                    // fall through
                case 3:
                    q = Math.log(0.133 * wn);
                    avGm = avCfm1 + avCfm2 / (Math.pow(avCfm3 * q, 2.0) + 1.0);
                    avGp = avCfp1 + avCfp2 / (Math.pow(avCfp3 * q, 2.0) + 1.0);
                    // fall through
                case 2:
                    avDexa = Math.sqrt(18e6 * he[0]) + Math.sqrt(18e6 * he[1]) + Math.pow(575.7e12 / wn, THIRD);
                    // fall through
                case 1:
                    if (dist < avDexa)
                        avDe = 130e3 * dist / avDexa;
                    else
                        avDe = 130e3 + dist - avDexa;
            }
            avVmd = curve(avCv1, avCv2, avYv1, avYv2, avYv3, avDe);
            avSgtm = curve(avCsm1, avCsm2, avYsm1, avYsm2, avYsm3, avDe) * avGm;
            avSgtp = curve(avCsp1, avCsp2, avYsp1, avYsp2, avYsp3, avDe) * avGp;
            avSgtd = avSgtp * avCsd1;
            avTgtd = (avSgtp - avSgtd) * avZd;
            if (avW1) {
                avSgl = 0.0;
            } else {
                q = (1.0 - 0.8 * Math.exp(-dist / 50e3)) * dh * wn;
                avSgl = 10.0 * q / (q + 13.0);
            }
            avVs0 = avWs ? 0.0 : Math.pow(5.0 + 3.0 * Math.exp(-avDe / 100e3), 2.0);
            lvar = 0;
        }
        zt = zzt;
        zl = zzl;
        zc = zzc;
        switch (avKdv) {
            case 0:
                zt = zc;
                zl = zc;
                break;
            case 1:
                zl = zc;
                break;
            case 2:
                zl = zt;
                break;
            default:
                break;
        }
        if (Math.abs(zt) > 3.1 || Math.abs(zl) > 3.1 || Math.abs(zc) > 3.1)
            kwx = Math.max(kwx, 1);
        if (zt < 0.0)
            sgt = avSgtm;
        else if (zt <= avZd)
            sgt = avSgtp;
        else
            sgt = avSgtd + avTgtd / zt;
        vs = avVs0 + Math.pow(sgt * zt, 2.0) / (rt + zc * zc) + Math.pow(avSgl * zl, 2.0) / (rl + zc * zc);
        if (avKdv == 0) {
            yr = 0.0;
            sgc = Math.sqrt(sgt * sgt + avSgl * avSgl + vs);
        } else if (avKdv == 1) {
            yr = sgt * zt;
            sgc = Math.sqrt(avSgl * avSgl + vs);
        } else if (avKdv == 2) {
            yr = Math.sqrt(sgt * sgt + avSgl * avSgl) * zt;
            sgc = Math.sqrt(vs);
        } else {
            yr = sgt * zt + avSgl * zl;
            sgc = Math.sqrt(vs);
        }
        double avarv = aref - avVmd - yr - sgc * zc;
        if (avarv < 0.0)
            avarv = avarv * (29.0 - avarv) / (29.0 - 10.0 * avarv);
        return avarv;
    }

    // ---- small functions ---------------------------------------------------------------------

    /** FORTRAN's DIM: x - y if positive, else 0. */
    private static double dim(double x, double y) {
        return x > y ? x - y : 0.0;
    }

    /** Knife-edge diffraction loss. */
    private static double aknfe(double v2) {
        return v2 < 5.76 ? 6.02 + 9.11 * Math.sqrt(v2) - 1.27 * v2 : 12.953 + 4.343 * Math.log(v2);
    }

    /** Height-gain over a smooth spherical earth. */
    private static double fht(double x, double pk) {
        double w, fhtv;
        if (x < 200.0) {
            w = -Math.log(pk);
            if (pk < 1e-5 || x * w * w * w > 5495.0) {
                fhtv = -117.0;
                if (x > 1.0)
                    fhtv = 17.372 * Math.log(x) + fhtv;
            } else {
                fhtv = 2.5e-5 * x * x / pk - 8.686 * w - 15.0;
            }
        } else {
            fhtv = 0.05751 * x - 4.343 * Math.log(x);
            if (x < 2000.0) {
                w = 0.0134 * x * Math.exp(-0.005 * x);
                fhtv = (1.0 - w) * fhtv + w * (17.372 * Math.log(x) - 117.0);
            }
        }
        return fhtv;
    }

    /** Troposcatter frequency gain. */
    private static double h0f(double r, double et) {
        double[] a = {25.0, 80.0, 177.0, 395.0, 705.0};
        double[] b = {24.0, 45.0, 68.0, 80.0, 105.0};
        double q;
        int it = (int) et;
        if (it <= 0) {
            it = 1;
            q = 0.0;
        } else if (it >= 5) {
            it = 4;
            q = 0.0;
        } else {
            q = et - it;
        }
        double x = Math.pow(1.0 / r, 2.0);
        double h0fv = 4.343 * Math.log((a[it - 1] * x + b[it - 1]) * x + 1.0);
        if (q != 0.0)
            h0fv = (1.0 - q) * h0fv + q * 4.343 * Math.log((a[it] * x + b[it]) * x + 1.0);
        return h0fv;
    }

    /** Troposcatter attenuation function F(theta d). */
    private static double ahd(double td) {
        double[] a = {133.4, 104.6, 71.8};
        double[] b = {0.332e-3, 0.212e-3, 0.157e-3};
        double[] c = {-4.343, -1.086, 2.171};
        int i = td <= 10e3 ? 0 : td <= 70e3 ? 1 : 2;
        return a[i] + b[i] * td + c[i] * Math.log(td);
    }

    private static double curve(double c1, double c2, double x1, double x2, double x3, double de) {
        return (c1 + c2 / (1.0 + Math.pow((de - x2) / x3, 2.0))) * Math.pow(de / x1, 2.0)
                / (1.0 + Math.pow(de / x1, 2.0));
    }

    /** The standard normal deviate exceeded with probability q (inverse complementary CDF). */
    static double qerfi(double q) {
        double c0 = 2.515516698, c1 = 0.802853, c2 = 0.010328;
        double d1 = 1.432788, d2 = 0.189269, d3 = 0.001308;
        double x = 0.5 - q;
        double t = Math.max(0.5 - Math.abs(x), 0.000001);
        t = Math.sqrt(-2.0 * Math.log(t));
        double v = t - ((c2 * t + c1) * t + c0) / (((d3 * t + d2) * t + d1) * t + 1.0);
        return x < 0.0 ? -v : v;
    }
}
