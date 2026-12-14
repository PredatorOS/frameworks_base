/*
 * Copyright (C) 2026 The PredatorOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.predator.backup;

import android.os.ParcelFileDescriptor;

/** @hide */
interface IPredatorBackupService {
    void backupAppData(String packageName, int userId, int flags, in ParcelFileDescriptor outFd);
    void restoreAppData(String packageName, int userId, int flags, in ParcelFileDescriptor inFd);
    String getAppSsaid(String packageName, int userId);
    boolean setAppSsaid(String packageName, int userId, String ssaid);
    String[] getGrantedRuntimePermissions(String packageName, int userId);
    void grantRuntimePermissions(String packageName, int userId, in String[] permissions);
    void forceStopPackage(String packageName, int userId);
}
