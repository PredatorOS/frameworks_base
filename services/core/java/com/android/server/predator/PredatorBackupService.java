/*
 * Copyright (C) 2026 The PredatorOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.predator;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.ServiceSpecificException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.server.SystemService;
import com.android.server.pm.Installer;
import com.predator.backup.IPredatorBackupService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Privileged system service backing PredatorWings rootless app + data backup & restore.
 *
 * <p>Strictly restricted to {@code com.predator.wings} holding
 * {@code com.predator.permission.PREDATOR_BACKUP}.
 */
public final class PredatorBackupService extends SystemService {
    private static final String TAG = "PredatorBackupService";
    public static final String SERVICE_NAME = "predator_backup";

    private static final String PERMISSION_PREDATOR_BACKUP =
            "com.predator.permission.PREDATOR_BACKUP";
    private static final String ALLOWED_CALLER_PACKAGE = "com.predator.wings";

    private static final String METHOD_GET_SSAID = "PREDATOR_GET_SSAID";
    private static final String METHOD_SET_SSAID = "PREDATOR_SET_SSAID";

    private final Context mContext;
    private final Installer mInstaller;

    public PredatorBackupService(Context context, Installer installer) {
        super(context);
        mContext = context;
        mInstaller = installer;
    }

    @Override
    public void onStart() {
        publishBinderService(SERVICE_NAME, new BinderService());
    }

    private void enforceCaller() {
        mContext.enforceCallingOrSelfPermission(
                PERMISSION_PREDATOR_BACKUP, "Caller lacks " + PERMISSION_PREDATOR_BACKUP);

        final int callingUid = Binder.getCallingUid();
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) {
            return;
        }
        final String[] packages = mContext.getPackageManager().getPackagesForUid(callingUid);
        if (packages != null) {
            for (String pkg : packages) {
                if (ALLOWED_CALLER_PACKAGE.equals(pkg)) {
                    return;
                }
            }
        }
        throw new SecurityException("Unauthorized caller UID " + callingUid);
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd != null) {
            try {
                fd.close();
            } catch (IOException ignored) {
            }
        }
    }

    private final class BinderService extends IPredatorBackupService.Stub {

        @Override
        public void backupAppData(
                String packageName, int userId, int flags, ParcelFileDescriptor outFd) {
            enforceCaller();
            if (packageName == null || packageName.isEmpty() || outFd == null) {
                closeQuietly(outFd);
                throw new IllegalArgumentException("Invalid packageName or outFd");
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final PackageManager pm = mContext.getPackageManager();
                final ApplicationInfo appInfo = pm.getApplicationInfoAsUser(packageName, 0, userId);
                final ActivityManager am = mContext.getSystemService(ActivityManager.class);
                if (am != null && !ALLOWED_CALLER_PACKAGE.equals(packageName)) {
                    am.forceStopPackageAsUser(packageName, userId);
                }
                mInstaller.backupAppData(appInfo.volumeUuid, packageName, userId, flags, outFd);
            } catch (Exception e) {
                Slog.e(TAG, "backupAppData failed for " + packageName, e);
                throw new ServiceSpecificException(1, e.getMessage());
            } finally {
                closeQuietly(outFd);
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void restoreAppData(
                String packageName, int userId, int flags, ParcelFileDescriptor inFd) {
            enforceCaller();
            if (packageName == null || packageName.isEmpty() || inFd == null) {
                closeQuietly(inFd);
                throw new IllegalArgumentException("Invalid packageName or inFd");
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final PackageManager pm = mContext.getPackageManager();
                final ApplicationInfo appInfo = pm.getApplicationInfoAsUser(packageName, 0, userId);
                final ActivityManager am = mContext.getSystemService(ActivityManager.class);
                if (am != null && !ALLOWED_CALLER_PACKAGE.equals(packageName)) {
                    am.forceStopPackageAsUser(packageName, userId);
                }
                final int appId = UserHandle.getAppId(appInfo.uid);
                final String baseSeInfo = appInfo.seInfo != null ? appInfo.seInfo : "default";
                final String seInfoUser = appInfo.seInfoUser != null ? appInfo.seInfoUser : "";
                final String seInfo = baseSeInfo + seInfoUser;
                mInstaller.restoreAppData(
                        appInfo.volumeUuid, packageName, userId, appId, seInfo, flags, inFd);
            } catch (Exception e) {
                Slog.e(TAG, "restoreAppData failed for " + packageName, e);
                throw new ServiceSpecificException(1, e.getMessage());
            } finally {
                closeQuietly(inFd);
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public String getAppSsaid(String packageName, int userId) {
            enforceCaller();
            if (packageName == null || packageName.isEmpty()) {
                return null;
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final Bundle args = new Bundle();
                args.putString("package", packageName);
                args.putInt("user_id", userId);
                final Bundle result =
                        mContext.getContentResolver()
                                .call(Settings.AUTHORITY, METHOD_GET_SSAID, null, args);
                return result != null ? result.getString(Settings.NameValueTable.VALUE) : null;
            } catch (Exception e) {
                Slog.w(TAG, "getAppSsaid failed for " + packageName, e);
                return null;
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public boolean setAppSsaid(String packageName, int userId, String ssaid) {
            enforceCaller();
            if (packageName == null || packageName.isEmpty() || ssaid == null) {
                return false;
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final Bundle args = new Bundle();
                args.putString("package", packageName);
                args.putInt("user_id", userId);
                args.putString("value", ssaid);
                final Bundle result =
                        mContext.getContentResolver()
                                .call(Settings.AUTHORITY, METHOD_SET_SSAID, null, args);
                return result != null && result.getBoolean("success", false);
            } catch (Exception e) {
                Slog.w(TAG, "setAppSsaid failed for " + packageName, e);
                return false;
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public String[] getGrantedRuntimePermissions(String packageName, int userId) {
            enforceCaller();
            if (packageName == null || packageName.isEmpty()) {
                return new String[0];
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final PackageManager pm = mContext.getPackageManager();
                final PackageInfo pkgInfo =
                        pm.getPackageInfoAsUser(
                                packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pkgInfo.requestedPermissions == null
                        || pkgInfo.requestedPermissionsFlags == null) {
                    return new String[0];
                }
                final List<String> granted = new ArrayList<>();
                final int count =
                        Math.min(
                                pkgInfo.requestedPermissions.length,
                                pkgInfo.requestedPermissionsFlags.length);
                for (int i = 0; i < count; i++) {
                    if ((pkgInfo.requestedPermissionsFlags[i]
                                    & PackageInfo.REQUESTED_PERMISSION_GRANTED)
                            == 0) {
                        continue;
                    }
                    final String perm = pkgInfo.requestedPermissions[i];
                    try {
                        final PermissionInfo pi = pm.getPermissionInfo(perm, 0);
                        if (pi.getProtection() == PermissionInfo.PROTECTION_DANGEROUS) {
                            granted.add(perm);
                        }
                    } catch (PackageManager.NameNotFoundException ignored) {
                    }
                }
                return granted.toArray(new String[0]);
            } catch (Exception e) {
                Slog.w(TAG, "getGrantedRuntimePermissions failed for " + packageName, e);
                return new String[0];
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void grantRuntimePermissions(
                String packageName, int userId, String[] permissions) {
            enforceCaller();
            if (packageName == null || packageName.isEmpty() || permissions == null) {
                return;
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final PackageManager pm = mContext.getPackageManager();
                final UserHandle user = UserHandle.of(userId);
                for (String perm : permissions) {
                    if (perm == null || perm.isEmpty()) {
                        continue;
                    }
                    try {
                        pm.grantRuntimePermission(packageName, perm, user);
                    } catch (Exception ignored) {
                    }
                }
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void forceStopPackage(String packageName, int userId) {
            enforceCaller();
            if (packageName == null
                    || packageName.isEmpty()
                    || ALLOWED_CALLER_PACKAGE.equals(packageName)) {
                return;
            }
            final long token = Binder.clearCallingIdentity();
            try {
                final ActivityManager am = mContext.getSystemService(ActivityManager.class);
                if (am != null) {
                    am.forceStopPackageAsUser(packageName, userId);
                }
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
    }
}
