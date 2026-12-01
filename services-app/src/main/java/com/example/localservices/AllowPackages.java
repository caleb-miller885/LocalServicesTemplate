package com.example.localservices;

import android.content.Context;
import android.content.pm.PackageManager;

import java.util.Arrays;
import java.util.List;

import io.grpc.Status;
import io.grpc.binder.SecurityPolicy;

/**
 * gRPC-over-Binder security check: only lets in apps with the given package names.
 *
 * The plugin's code runs inside ATAK, so the caller Android reports is ATAK, not the plugin:
 * this can only tell "ATAK" from "some other app", not one ATAK plugin from another. If that
 * matters, add a check of your own on top (e.g. a token in the call metadata).
 */
final class AllowPackages extends SecurityPolicy {
    private final PackageManager packageManager;
    private final List<String> packages;

    AllowPackages(Context context, String... packages) {
        this.packageManager = context.getPackageManager();
        this.packages = Arrays.asList(packages);
    }

    @Override
    public Status checkAuthorization(int uid) {
        String[] pkgs = packageManager.getPackagesForUid(uid);
        if (pkgs != null)
            for (String p : pkgs)
                if (packages.contains(p))
                    return Status.OK;
        return Status.PERMISSION_DENIED.withDescription("uid " + uid + " is not one of " + packages);
    }
}
