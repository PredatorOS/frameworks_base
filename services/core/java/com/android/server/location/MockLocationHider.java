/*
 * Copyright (C) 2026 FPA-Development
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.location;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.AppOpsManager;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.location.Location;
import android.location.LocationResult;
import android.location.util.identity.CallerIdentity;
import android.net.Uri;
import android.os.Binder;
import android.os.Process;
import android.os.UserHandle;
import android.os.WorkSource;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArraySet;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Hides the "mock" flag of locations (and the mock-location app-op) from selected apps.
 *
 * <p>Configuration is written by SMGToolsMockLocation into {@link Settings.Global}:
 * <ul>
 *     <li>{@link #KEY_ENABLED} - "1" to enable hiding</li>
 *     <li>{@link #KEY_MODE} - {@link #MODE_SELECTED} or {@link #MODE_ALL}</li>
 *     <li>{@link #KEY_PACKAGES} - comma separated package names (MODE_SELECTED only)</li>
 * </ul>
 *
 * <p>The mock flag is never touched on the provider side; only the copy delivered to a hidden
 * client is sanitized, so internal LocationProviderManager state stays consistent. Clients in
 * the system range (appId below FIRST_APPLICATION_UID) always see the real flag.
 *
 * <p>All lookups are lock-free reads of volatile snapshots. Settings are (re)loaded on the
 * background thread only, never on a location delivery or app-op check path.
 */
public final class MockLocationHider {

    private static final String TAG = "MockLocationHider";

    /**
     * All keys owned by this feature share this prefix. SettingsProvider refuses to expose keys
     * with this prefix to third-party apps (keep both in sync).
     */
    public static final String KEY_PREFIX = "smgtools_mock_";
    public static final String KEY_ENABLED = "smgtools_mock_hide_enabled";
    public static final String KEY_MODE = "smgtools_mock_hide_mode";
    public static final String KEY_PACKAGES = "smgtools_mock_hide_packages";

    public static final int MODE_SELECTED = 0;
    public static final int MODE_ALL = 1;

    private static volatile MockLocationHider sInstance;

    private final Context mContext;

    private volatile boolean mEnabled;
    private volatile int mMode = MODE_SELECTED;
    private volatile Set<String> mPackages = Collections.emptySet();

    private MockLocationHider(Context context) {
        mContext = context;
    }

    /**
     * Initializes the hider. Must be called once the settings provider is available
     * (LocationManagerService does this when third party apps can start).
     */
    public static void init(@NonNull Context context) {
        if (sInstance != null) {
            return;
        }
        synchronized (MockLocationHider.class) {
            if (sInstance != null) {
                return;
            }
            MockLocationHider hider = new MockLocationHider(context);
            hider.registerObserver();
            sInstance = hider;
        }
        BackgroundThread.getHandler().post(sInstance::reload);
    }

    /** Returns the instance, or null if {@link #init} has not run yet (treated as disabled). */
    public static @Nullable MockLocationHider peek() {
        return sInstance;
    }

    /**
     * Sanitizes a location result for delivery to {@code identity} (and any attributed client in
     * {@code workSource}, e.g. when a fused location proxy requests on behalf of an app).
     */
    public static @Nullable LocationResult maybeSanitize(@NonNull CallerIdentity identity,
            @Nullable WorkSource workSource, @Nullable LocationResult result) {
        MockLocationHider hider = sInstance;
        if (result == null || hider == null || !hider.shouldHide(identity, workSource)) {
            return result;
        }
        return sanitize(result);
    }

    /** Sanitizes a single location for delivery to {@code identity}, if required. */
    public static @Nullable Location maybeSanitize(@NonNull CallerIdentity identity,
            @Nullable Location location) {
        MockLocationHider hider = sInstance;
        if (location == null || hider == null
                || !hider.shouldHide(identity.getUid(), identity.getPackageName())) {
            return location;
        }
        return sanitize(location);
    }

    /**
     * Returns true if a {@code checkOp(OP_MOCK_LOCATION, ...)} issued by {@code callingUid}
     * should be answered with MODE_ERRORED.
     */
    public static boolean shouldHideMockOpFrom(int callingUid) {
        MockLocationHider hider = sInstance;
        return hider != null && hider.shouldHideForUid(callingUid);
    }

    private boolean shouldHide(@NonNull CallerIdentity identity, @Nullable WorkSource workSource) {
        if (!mEnabled || UserHandle.getAppId(identity.getUid()) < Process.FIRST_APPLICATION_UID) {
            return false;
        }
        if (mMode == MODE_ALL) {
            return true;
        }
        String packageName = identity.getPackageName();
        if (packageName != null && mPackages.contains(packageName)) {
            return true;
        }
        return workSource != null && matchesWorkSource(workSource);
    }

    private boolean shouldHide(int uid, @Nullable String packageName) {
        if (!mEnabled || UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID) {
            return false;
        }
        if (mMode == MODE_ALL) {
            return true;
        }
        return packageName != null && mPackages.contains(packageName);
    }

    private boolean matchesWorkSource(@NonNull WorkSource workSource) {
        Set<String> packages = mPackages;
        if (packages.isEmpty()) {
            return false;
        }
        int count = workSource.size();
        for (int i = 0; i < count; i++) {
            String pkg = workSource.getPackageName(i);
            if (pkg != null) {
                if (packages.contains(pkg)) {
                    return true;
                }
            } else if (shouldHideForUid(workSource.getUid(i))) {
                return true;
            }
        }
        List<WorkSource.WorkChain> chains = workSource.getWorkChains();
        if (chains != null) {
            for (int i = 0; i < chains.size(); i++) {
                int attrUid = chains.get(i).getAttributionUid();
                if (attrUid >= 0 && shouldHideForUid(attrUid)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean shouldHideForUid(int uid) {
        if (!mEnabled || UserHandle.getAppId(uid) < Process.FIRST_APPLICATION_UID) {
            return false;
        }
        if (mMode == MODE_ALL) {
            return true;
        }
        Set<String> packages = mPackages;
        if (packages.isEmpty()) {
            return false;
        }
        String[] uidPackages;
        final long token = Binder.clearCallingIdentity();
        try {
            uidPackages = mContext.getPackageManager().getPackagesForUid(uid);
        } catch (RuntimeException e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        if (uidPackages == null) {
            return false;
        }
        for (String pkg : uidPackages) {
            if (packages.contains(pkg)) {
                return true;
            }
        }
        return false;
    }

    private static @NonNull LocationResult sanitize(@NonNull LocationResult result) {
        boolean hasMock = false;
        for (int i = 0; i < result.size(); i++) {
            if (result.get(i).isMock()) {
                hasMock = true;
                break;
            }
        }
        if (!hasMock) {
            return result;
        }
        LocationResult copy = result.deepCopy();
        for (int i = 0; i < copy.size(); i++) {
            copy.get(i).setMock(false);
        }
        return copy;
    }

    private static @NonNull Location sanitize(@NonNull Location location) {
        if (!location.isMock()) {
            return location;
        }
        Location copy = new Location(location);
        copy.setMock(false);
        return copy;
    }

    private void registerObserver() {
        ContentObserver observer = new ContentObserver(BackgroundThread.getHandler()) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri) {
                reload();
            }
        };
        ContentResolver resolver = mContext.getContentResolver();
        for (String key : new String[] {KEY_ENABLED, KEY_MODE, KEY_PACKAGES}) {
            resolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer,
                    UserHandle.USER_ALL);
        }
    }

    private void reload() {
        try {
            ContentResolver resolver = mContext.getContentResolver();
            boolean enabled = Settings.Global.getInt(resolver, KEY_ENABLED, 0) == 1;
            int mode = Settings.Global.getInt(resolver, KEY_MODE, MODE_SELECTED);
            String raw = Settings.Global.getString(resolver, KEY_PACKAGES);

            ArraySet<String> packages = new ArraySet<>();
            if (!TextUtils.isEmpty(raw)) {
                for (String pkg : raw.split(",")) {
                    String trimmed = pkg.trim();
                    if (!trimmed.isEmpty()) {
                        packages.add(trimmed);
                    }
                }
            }

            mPackages = Collections.unmodifiableSet(packages);
            mMode = mode == MODE_ALL ? MODE_ALL : MODE_SELECTED;
            mEnabled = enabled;
            AppOpsManager.invalidateAppOpModeCache();
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to load mock location hide settings", e);
        }
    }
}
