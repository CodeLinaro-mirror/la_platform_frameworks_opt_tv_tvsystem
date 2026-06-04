/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.tv.watchdogservice;

import static android.content.Intent.ACTION_PACKAGE_CHANGED;
import static android.content.Intent.ACTION_PACKAGE_REMOVED;
import static android.content.Intent.ACTION_SHUTDOWN;
import static android.content.Intent.ACTION_USER_REMOVED;
import static android.content.Intent.ACTION_USER_SWITCHED;
import static android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED;

import static com.android.server.tv.watchdogservice.IoOveruseHandler.RETURN_CODE_ERROR;
import static com.android.server.tv.watchdogservice.TvWatchdogHelper.ACTION_NOTIFICATION_DISMISSED;
import static com.android.server.tv.watchdogservice.TvWatchdogHelper.EXTRA_NOTIFICATION_ID;

import android.annotation.EnforcePermission;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.NotificationManager;
import android.automotive.watchdog.internal.GarageMode;
import android.automotive.watchdog.internal.ICarWatchdogServiceForSystem;
import android.automotive.watchdog.internal.PackageInfo;
import android.automotive.watchdog.internal.PowerCycle;
import android.automotive.watchdog.internal.ResourceStats;
import android.automotive.watchdog.internal.StateType;
import android.automotive.watchdog.internal.UserState;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.media.tv.flags.Flags;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.ArraySet;
import android.util.Log;
import android.util.Pair;
import android.util.SparseArray;
import android.util.proto.ProtoOutputStream;
import android.view.Display;

import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.util.IndentingPrintWriter;
import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.utils.Slogf;
import com.android.tv.resources.R;
import com.android.tv.tvservices.client.watchdog.IResourceOveruseListener;
import com.android.tv.tvservices.client.watchdog.ITvWatchdogService;
import com.android.tv.tvservices.client.watchdog.IoOveruseConfiguration;
import com.android.tv.tvservices.client.watchdog.PackageKillableState;
import com.android.tv.tvservices.client.watchdog.PerStateBytes;
import com.android.tv.tvservices.client.watchdog.ResourceOveruseConfiguration;
import com.android.tv.tvservices.client.watchdog.ResourceOveruseStats;

import java.io.File;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * TV Watchdog Service.
 *
 * <p>This service runs in the System Server to monitor system health, focusing on I/O overuse, and
 * interacts with a native watchdog daemon. It replaces CarWatchdogService for the TV platform.
 */
public class TvWatchdogService extends SystemService implements TvWatchdogHelper.Callback {

    static final String TAG = "TvWatchdogService";
    static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    private static final String TV_WATCHDOG_SERVICE_NAME = "tv_watchdog";
    private static final String PERMISSION_CONTROL_TV_WATCHDOG_CONFIG =
            "com.android.tv.permission.CONTROL_TV_WATCHDOG_CONFIG";
    private static final String PERMISSION_COLLECT_TV_WATCHDOG_METRICS =
            "com.android.tv.permission.COLLECT_TV_WATCHDOG_METRICS";
    private static final String HANDLER_THREAD_NAME = "TvWatchdogServiceHandler";
    private static final String WATCHDOG_DIR_NAME = "tv_watchdog";

    public static final String NOTIFICATION_CHANNEL_ID = "tv_watchdog_channel";
    public static final int RESOURCE_OVERUSE_NOTIFICATION_BASE_ID = 1100000;
    public static final int RESOURCE_OVERUSE_NOTIFICATION_MAX_OFFSET = 1000;

    private final Context mContext;
    final Object mLock = new Object();
    HandlerThread mHandlerThread;
    ICarWatchdogServiceForSystemImpl mWatchdogServiceForSystem;

    Handler mServiceHandler;
    @Nullable NotificationManager mNotificationManager;
    @Nullable IoOveruseHandler mIoOveruseHandler;
    @Nullable PackageInfoHandler mPackageInfoHandler;
    @Nullable CarWatchdogDaemonHelper mWatchdogDaemonHelper;
    @Nullable WatchdogStorage mWatchdogStorage;
    @Nullable TvWatchdogHelper mTvWatchdogHelper;

    DisplayManager.DisplayListener mDisplayListener;
    BroadcastReceiver mBroadcastReceiver;

    @GuardedBy("mLock")
    boolean mIsConnectedToDaemon;

    @GuardedBy("mLock")
    boolean mIsDeviceIdle = false;

    @GuardedBy("mLock")
    boolean mIsUserEnabled = true;

    @GuardedBy("mLock")
    int mDisplayState = Display.STATE_UNKNOWN;

    @GuardedBy("mLock")
    final SparseArray<String> mActiveUserNotificationsByNotificationId = new SparseArray<>();

    @GuardedBy("mLock")
    final ArraySet<String> mActiveUserNotifications = new ArraySet<>();

    @GuardedBy("mLock")
    private int mCurrentOveruseNotificationIdOffset;

    private final Injector mInjector;
    private android.database.ContentObserver mSettingsObserver;

    @VisibleForTesting
    public interface ServicePublisher {
        void publish(String name, IBinder service);
    }

    @VisibleForTesting
    public static class Injector {
        private final Context mContext;

        public Injector(Context context) {
            mContext = context;
        }

        public Context getContext() {
            return mContext;
        }

        public int getDefaultDisplayState() {
            DisplayManager dm = mContext.getSystemService(DisplayManager.class);
            if (dm == null) return Display.STATE_UNKNOWN;
            Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
            return (display != null) ? display.getState() : Display.STATE_UNKNOWN;
        }

        public HandlerThread createHandlerThread(String name) {
            return new HandlerThread(name);
        }

        public void registerDisplayListener(
                DisplayManager.DisplayListener listener, Handler handler) {
            DisplayManager dm = mContext.getSystemService(DisplayManager.class);
            if (dm != null) {
                dm.registerDisplayListener(listener, handler);
            }
        }

        public void unregisterDisplayListener(DisplayManager.DisplayListener listener) {
            DisplayManager dm = mContext.getSystemService(DisplayManager.class);
            if (dm != null) {
                dm.unregisterDisplayListener(listener);
            }
        }

        public boolean isDeviceIdleMode() {
            PowerManager pm = mContext.getSystemService(PowerManager.class);
            return pm != null && pm.isDeviceIdleMode();
        }
    }

    public TvWatchdogService(Context context) {
        this(context, new Injector(context), new HandlerThread(HANDLER_THREAD_NAME));
    }

    @VisibleForTesting
    public TvWatchdogService(Context context, Injector injector, HandlerThread handlerThread) {
        super(context);
        mContext = context;
        mInjector = injector;
        mHandlerThread = handlerThread;
        mWatchdogServiceForSystem = new ICarWatchdogServiceForSystemImpl(this);
    }

    @Override
    public void onStart() {
        if (!Flags.enableTvWatchdogEmmcProtection()) {
            Slogf.i(TAG, "eMMC protection feature is disabled. Registering stub service.");
            registerLocalService(new TvWatchdogServiceInternalStub());
            return;
        }

        if (!mHandlerThread.isAlive()) {
            mHandlerThread.start();
        }
        mServiceHandler = new Handler(mHandlerThread.getLooper());
        initializeListeners();
        init();

        publishService(TV_WATCHDOG_SERVICE_NAME, new TvWatchdogBinder(this));
        registerLocalService(new TvWatchdogServiceInternal());
    }

    @Override
    public void onBootPhase(int phase) {
        if (!Flags.enableTvWatchdogEmmcProtection()) {
            return;
        }
        if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            Slogf.d(TAG, "Boot completed. Initializing TV Watchdog IO Overuse handler.");

            mSettingsObserver =
                    new android.database.ContentObserver(mServiceHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            boolean isEnabled =
                                    Settings.Global.getInt(
                                                    mContext.getContentResolver(),
                                                    TvWatchdogSettings.Global
                                                            .KEY_TV_WATCHDOG_ENABLED,
                                                    1)
                                            == 1;
                            onWatchdogEnabledStateChanged(isEnabled);
                        }
                    };
            mContext.getContentResolver()
                    .registerContentObserver(
                            Settings.Global.getUriFor(
                                    TvWatchdogSettings.Global.KEY_TV_WATCHDOG_ENABLED),
                            false,
                            mSettingsObserver,
                            UserHandle.USER_ALL);

            // Init state
            boolean isEnabled =
                    Settings.Global.getInt(
                                    mContext.getContentResolver(),
                                    TvWatchdogSettings.Global.KEY_TV_WATCHDOG_ENABLED,
                                    1)
                            == 1;
            synchronized (mLock) {
                // Force state change evaluation on boot
                mIsUserEnabled = !isEnabled;
            }
            onWatchdogEnabledStateChanged(isEnabled);

            if (mIoOveruseHandler != null) {
                mServiceHandler.post(mIoOveruseHandler::init);
            }
            mServiceHandler.post(this::subscribeToDisplayChanges);
            mServiceHandler.post(this::subscribeBroadcastReceiver);
        }
    }

    @VisibleForTesting
    void onWatchdogEnabledStateChanged(boolean isEnabled) {
        synchronized (mLock) {
            if (mIsUserEnabled == isEnabled) {
                return;
            }
            mIsUserEnabled = isEnabled;
        }

        Slogf.i(TAG, "TV Watchdog enabled state changed to: " + isEnabled);

        if (mIoOveruseHandler != null) {
            mIoOveruseHandler.setWatchdogEnabled(isEnabled);
        }

        if (isEnabled) {
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.connect();
            }
        } else {
            unregisterFromDaemon();
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.disconnect();
            }

            List<Pair<String, Integer>> notificationsToCancel = new ArrayList<>();
            synchronized (mLock) {
                for (int i = mActiveUserNotificationsByNotificationId.size() - 1; i >= 0; i--) {
                    int notificationId = mActiveUserNotificationsByNotificationId.keyAt(i);
                    String userPackageUniqueId =
                            mActiveUserNotificationsByNotificationId.valueAt(i);
                    if (userPackageUniqueId != null) {
                        int separatorIndex =
                                userPackageUniqueId.indexOf(
                                        IoOveruseHandler.USER_PACKAGE_SEPARATOR);
                        if (separatorIndex != -1) {
                            String packageName = userPackageUniqueId.substring(separatorIndex + 1);
                            notificationsToCancel.add(new Pair<>(packageName, notificationId));
                        }
                    }
                }
                mActiveUserNotificationsByNotificationId.clear();
                mActiveUserNotifications.clear();
            }

            if (!notificationsToCancel.isEmpty()) {
                NotificationManager notificationManager =
                        mContext.getSystemService(NotificationManager.class);
                if (notificationManager != null) {
                    for (Pair<String, Integer> info : notificationsToCancel) {
                        notificationManager.cancelAsUser(info.first, info.second, UserHandle.ALL);
                    }
                }
            }
        }
    }

    @VisibleForTesting
    void publishService(String name, IBinder service) {
        publishBinderService(name, service);
    }

    @VisibleForTesting
    void registerLocalService(TvWatchdogServiceInternal service) {
        LocalServices.addService(TvWatchdogServiceInternal.class, service);
    }

    void initializeListeners() {
        mDisplayListener =
                new DisplayManager.DisplayListener() {
                    @Override
                    public void onDisplayAdded(int id) {}

                    @Override
                    public void onDisplayRemoved(int id) {}

                    @Override
                    public void onDisplayChanged(int id) {
                        if (id == Display.DEFAULT_DISPLAY) {
                            mServiceHandler.post(TvWatchdogService.this::onDisplayStateChanged);
                        }
                    }
                };

        mBroadcastReceiver =
                new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        handleBroadcast(intent);
                    }
                };
    }

    @VisibleForTesting
    void init() {
        if (DEBUG) Slogf.d(TAG, "Initializing TvWatchdogService");

        mNotificationManager = mContext.getSystemService(NotificationManager.class);
        mPackageInfoHandler = new PackageInfoHandler(mContext.getPackageManager());
        mWatchdogDaemonHelper = new CarWatchdogDaemonHelper(TAG, mHandlerThread.getLooper());
        mWatchdogStorage =
                new WatchdogStorage(
                        mContext,
                        new TimeSource() {
                            @Override
                            public Instant now() {
                                return Instant.now();
                            }
                        });

        android.content.res.Resources resources;
        try {
            Context resourceContext = mContext.createPackageContext("com.android.tv.resources", 0);
            resources = resourceContext.getResources();
        } catch (PackageManager.NameNotFoundException e) {
            Slogf.e(TAG, "Failed to load TV resources package. Service cannot start.", e);
            return; // Abort init gracefully rather than crashing the System Server
        }

        int uidIoUsageSummaryTopCount =
                resources.getInteger(R.integer.config_tvWatchdogUidIoUsageSummaryTopCount);
        int ioUsageSummaryMinSystemTotalWrittenBytes =
                resources.getInteger(
                        R.integer.config_tvWatchdogIoUsageSummaryMinSystemTotalWrittenBytes);
        int packageKillableStateResetDays =
                resources.getInteger(R.integer.config_tvWatchdogUserPackageSettingsResetDays);
        int recurringOverusePeriodInDays =
                resources.getInteger(R.integer.config_tvWatchdogRecurringOverusePeriodInDays);
        int recurringOveruseTimes =
                resources.getInteger(R.integer.config_tvWatchdogRecurringOveruseTimes);

        mTvWatchdogHelper = new TvWatchdogHelper(mContext, this, DEBUG);

        mIoOveruseHandler =
                new IoOveruseHandler(
                        mContext,
                        mTvWatchdogHelper, // IoOveruseHandler.IoOveruseHelper implementation
                        mWatchdogDaemonHelper,
                        mPackageInfoHandler,
                        mWatchdogStorage,
                        new TimeSource() {
                            @Override
                            public Instant now() {
                                return Instant.now();
                            }
                        },
                        uidIoUsageSummaryTopCount,
                        ioUsageSummaryMinSystemTotalWrittenBytes,
                        packageKillableStateResetDays,
                        recurringOverusePeriodInDays,
                        recurringOveruseTimes,
                        mServiceHandler);

        syncDisabledUserPackages();

        mWatchdogDaemonHelper.addOnConnectionChangeListener(this::onDaemonConnectionChange);
    }

    void release() {
        if (mSettingsObserver != null) {
            mContext.getContentResolver().unregisterContentObserver(mSettingsObserver);
            mSettingsObserver = null;
        }
        if (mBroadcastReceiver != null) {
            mContext.unregisterReceiver(mBroadcastReceiver);
            mBroadcastReceiver = null;
        }
        unsubscribeFromDisplayChanges();
        if (mWatchdogStorage != null) {
            mWatchdogStorage.release();
        }
        if (mWatchdogDaemonHelper != null) {
            unregisterFromDaemon();
            mWatchdogDaemonHelper.disconnect();
        }
    }

    private void handleBroadcast(Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        switch (intent.getAction()) {
            case ACTION_DEVICE_IDLE_MODE_CHANGED -> onIdleModeChanged();
            case ACTION_SHUTDOWN -> {
                Slogf.i(TAG, "System is shutting down. Releasing TvWatchdogService resources.");
                onPowerState(PowerCycle.POWER_CYCLE_SHUTDOWN_ENTER);
                if (mServiceHandler != null) {
                    release();
                }
            }
            case ACTION_USER_REMOVED -> {
                UserHandle userHandle =
                        intent.getParcelableExtra(Intent.EXTRA_USER, UserHandle.class);
                if (userHandle != null) {
                    int userId = userHandle.getIdentifier();
                    notifyUserStateChange(userId, UserState.USER_STATE_REMOVED);
                    if (mIoOveruseHandler != null) {
                        mIoOveruseHandler.deleteUser(userId);
                    }
                    if (mTvWatchdogHelper != null) {
                        mTvWatchdogHelper.onUserRemoved(userId);
                    }
                    if (mPackageInfoHandler != null) {
                        mPackageInfoHandler.onUserRemoved(userId);
                    }

                    // Parse ID locally to avoid private method access in IoOveruseHandler.
                    List<Pair<String, Integer>> notificationsToCancel = new ArrayList<>();
                    String userPrefix = userId + IoOveruseHandler.USER_PACKAGE_SEPARATOR;

                    synchronized (mLock) {
                        for (int i = mActiveUserNotifications.size() - 1; i >= 0; i--) {
                            String userPackageUniqueId = mActiveUserNotifications.valueAt(i);
                            if (userPackageUniqueId != null
                                    && userPackageUniqueId.startsWith(userPrefix)) {
                                mActiveUserNotifications.removeAt(i);
                            }
                        }

                        for (int i = mActiveUserNotificationsByNotificationId.size() - 1;
                                i >= 0;
                                i--) {
                            String userPackageUniqueId =
                                    mActiveUserNotificationsByNotificationId.valueAt(i);
                            if (userPackageUniqueId != null
                                    && userPackageUniqueId.startsWith(userPrefix)) {
                                int notificationId =
                                        mActiveUserNotificationsByNotificationId.keyAt(i);
                                mActiveUserNotificationsByNotificationId.removeAt(i);

                                // Extract the package name by stripping the "userId:" prefix
                                String packageName =
                                        userPackageUniqueId.substring(userPrefix.length());
                                notificationsToCancel.add(new Pair<>(packageName, notificationId));
                            }
                        }
                    }

                    // Execute IPC calls safely outside of mLock
                    if (!notificationsToCancel.isEmpty()) {
                        if (mNotificationManager != null) {
                            for (Pair<String, Integer> info : notificationsToCancel) {
                                mNotificationManager.cancelAsUser(
                                        info.first, info.second, UserHandle.of(userId));
                            }
                        }
                    }
                }
            }
            case ACTION_USER_SWITCHED -> {
                int newUserId = intent.getIntExtra(Intent.EXTRA_USER_HANDLE, UserHandle.USER_NULL);
                if (newUserId != UserHandle.USER_NULL) {
                    notifyUserStateChange(newUserId, UserState.USER_STATE_SWITCHING);
                }
            }
            case ACTION_PACKAGE_CHANGED -> {
                if (mIoOveruseHandler != null) {
                    mIoOveruseHandler.processActionPackageChanged(intent);
                }
            }
            case ACTION_PACKAGE_REMOVED -> {
                if (intent.getData() != null) {
                    String packageName = intent.getData().getSchemeSpecificPart();
                    boolean isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                    if (!isReplacing) {
                        int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
                        boolean isFullyRemoved =
                                intent.getBooleanExtra(Intent.EXTRA_REMOVED_FOR_ALL_USERS, false);
                        if (uid != -1) {
                            int userId = UserHandle.getUserHandleForUid(uid).getIdentifier();

                            if (mTvWatchdogHelper != null) {
                                mTvWatchdogHelper.onPackageRemoved(packageName, userId);
                            }
                            if (mPackageInfoHandler != null) {
                                mPackageInfoHandler.onPackageRemoved(
                                        packageName, uid, isFullyRemoved);
                            }

                            // Clean up abandoned notification slots
                            String targetId =
                                    userId + IoOveruseHandler.USER_PACKAGE_SEPARATOR + packageName;
                            int notificationIdToCancel = -1;
                            synchronized (mLock) {
                                mActiveUserNotifications.remove(targetId);
                                for (int i = mActiveUserNotificationsByNotificationId.size() - 1;
                                        i >= 0;
                                        i--) {
                                    if (targetId.equals(
                                            mActiveUserNotificationsByNotificationId.valueAt(i))) {
                                        notificationIdToCancel =
                                                mActiveUserNotificationsByNotificationId.keyAt(i);
                                        mActiveUserNotificationsByNotificationId.removeAt(i);
                                    }
                                }
                            }
                            if (notificationIdToCancel != -1) {
                                if (mNotificationManager != null) {
                                    mNotificationManager.cancelAsUser(
                                            packageName,
                                            notificationIdToCancel,
                                            UserHandle.of(userId));
                                }
                            }
                        }
                    }
                }
            }
            case ACTION_NOTIFICATION_DISMISSED -> {
                int notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1);
                if (notificationId != -1) {
                    onNotificationDismissed(notificationId);
                }
            }
        }
    }

    @VisibleForTesting
    void onDaemonConnectionChange(boolean isConnected) {
        mServiceHandler.post(
                () -> {
                    Slogf.i(
                            TAG,
                            "Watchdog daemon connection state changed: "
                                    + (isConnected ? "connected" : "disconnected"));
                    synchronized (mLock) {
                        mIsConnectedToDaemon = isConnected;
                    }
                    if (isConnected) {
                        registerToDaemon();
                    }
                    if (mIoOveruseHandler != null) {
                        mIoOveruseHandler.onDaemonConnectionChange(isConnected);
                    }
                });
    }

    void onPowerState(int powerCycle) {
        switch (powerCycle) {
            case PowerCycle.POWER_CYCLE_SHUTDOWN_PREPARE -> {
                Slogf.i(TAG, "Handling shutdown prepare: writing metadata file.");
                if (mIoOveruseHandler != null) {
                    mIoOveruseHandler.writeMetadataFile();
                }
            }
            case PowerCycle.POWER_CYCLE_SHUTDOWN_ENTER -> {
                Slogf.i(TAG, "Handling shutdown enter: writing to database.");
                if (mIoOveruseHandler != null) {
                    mIoOveruseHandler.writeToDatabase();
                }
            }
        }
        notifyPowerCycleChange(powerCycle);
    }

    private void onDisplayStateChanged() {
        int newState;
        synchronized (mLock) {
            int oldState = mDisplayState;
            newState = mInjector.getDefaultDisplayState();
            if (oldState == newState) return;
            mDisplayState = newState;
        }
        if (DEBUG) Slogf.d(TAG, "Display state changed to: " + Display.stateToString(newState));

        if (mIoOveruseHandler != null) {
            if (newState == Display.STATE_OFF) {
                mIoOveruseHandler.processUxStateChange(IoOveruseHandler.UX_STATE_NO_INTERACTION);
            } else {
                mIoOveruseHandler.processUxStateChange(IoOveruseHandler.UX_STATE_USER_NOTIFICATION);
            }
        }
    }

    void onIdleModeChanged() {
        boolean isIdle = mInjector.isDeviceIdleMode();
        synchronized (mLock) {
            mIsDeviceIdle = isIdle;
        }
        if (DEBUG) Slogf.d(TAG, "Device idle mode changed. Is idle: " + isIdle);

        if (isIdle && mWatchdogStorage != null) {
            Slogf.i(TAG, "Device is idle, shrinking watchdog database.");
            mWatchdogStorage.shrinkDatabase();
        }

        notifyIdleModeChange();
    }

    void registerToDaemon() {
        synchronized (mLock) {
            if (!mIsConnectedToDaemon) return;
        }
        try {
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.registerCarWatchdogService(mWatchdogServiceForSystem);
                if (DEBUG) Slogf.d(TAG, "Successfully registered to watchdog daemon");
                notifyAllUserStates();
                notifyIdleModeChange();
            }
        } catch (RemoteException | RuntimeException e) {
            Slogf.e(TAG, "Cannot register to watchdog daemon", e);
        }
    }

    void unregisterFromDaemon() {
        try {
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.unregisterCarWatchdogService(mWatchdogServiceForSystem);
            }
        } catch (RemoteException | RuntimeException e) {
            Slogf.w(TAG, "Cannot unregister from watchdog daemon", e);
        }
    }

    void notifyUserStateChange(int userId, int userState) {
        try {
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.notifySystemStateChange(
                        StateType.USER_STATE, userId, userState);
            }
        } catch (RemoteException | RuntimeException e) {
            Slogf.w(TAG, "Failed to notify daemon of user state change", e);
        }
    }

    void notifyAllUserStates() {
        if (mWatchdogDaemonHelper == null) return;
        final UserManager userManager = mContext.getSystemService(UserManager.class);
        if (userManager == null) return;
        final long identity = Binder.clearCallingIdentity();
        try {
            List<UserHandle> users = userManager.getUserHandles(false);
            for (UserHandle user : users) {
                int userState =
                        userManager.isUserRunning(user)
                                ? UserState.USER_STATE_STARTED
                                : UserState.USER_STATE_STOPPED;
                notifyUserStateChange(user.getIdentifier(), userState);
            }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    void notifyPowerCycleChange(@PowerCycle int powerCycle) {
        try {
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.notifySystemStateChange(
                        StateType.POWER_CYCLE, powerCycle, -1);
            }
        } catch (RemoteException | RuntimeException e) {
            Slogf.w(TAG, "Failed to notify daemon of power cycle change", e);
        }
    }

    // NOTE: GarageMode is an automotive-specific concept and not a valid state for TVs. However,
    // since TvWatchdogService reuses the ICarWatchdogServiceForSystem interface for daemon
    // communication, we map the device idle state to GarageMode.
    void notifyIdleModeChange() {
        int garageMode = isDeviceIdle() ? GarageMode.GARAGE_MODE_ON : GarageMode.GARAGE_MODE_OFF;
        try {
            if (mWatchdogDaemonHelper != null) {
                mWatchdogDaemonHelper.notifySystemStateChange(
                        StateType.GARAGE_MODE, garageMode, -1);
            }
        } catch (RemoteException | RuntimeException e) {
            Slogf.w(TAG, "Failed to notify daemon of idle mode change", e);
        }
    }

    private void subscribeToDisplayChanges() {
        mInjector.registerDisplayListener(mDisplayListener, mServiceHandler);
        onDisplayStateChanged();
    }

    private void unsubscribeFromDisplayChanges() {
        mInjector.unregisterDisplayListener(mDisplayListener);
    }

    @VisibleForTesting
    void subscribeBroadcastReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_DEVICE_IDLE_MODE_CHANGED);
        filter.addAction(ACTION_SHUTDOWN);
        filter.addAction(ACTION_USER_REMOVED);
        filter.addAction(ACTION_USER_SWITCHED);
        filter.addAction(ACTION_NOTIFICATION_DISMISSED);
        mContext.registerReceiverForAllUsers(
                mBroadcastReceiver, filter, null, mServiceHandler, Context.RECEIVER_NOT_EXPORTED);

        IntentFilter packageFilter = new IntentFilter(ACTION_PACKAGE_CHANGED);
        packageFilter.addAction(ACTION_PACKAGE_REMOVED);
        packageFilter.addDataScheme("package");
        mContext.registerReceiverForAllUsers(
                mBroadcastReceiver,
                packageFilter,
                null,
                mServiceHandler,
                Context.RECEIVER_NOT_EXPORTED);
    }

    static File getWatchdogDirFile() {
        File dataDir = android.os.Environment.getDataSystemDirectory();
        File watchdogDir = new File(dataDir, WATCHDOG_DIR_NAME);
        if (!watchdogDir.exists()) {
            if (!watchdogDir.mkdirs()) {
                Slogf.w(
                        TAG,
                        "Failed to create watchdog directory: " + watchdogDir.getAbsolutePath());
            }
        }
        return watchdogDir;
    }

    @VisibleForTesting
    void syncDisabledUserPackages() {
        mServiceHandler.post(
                () -> {
                    if (mIoOveruseHandler == null) return;
                    int[] userIds = mIoOveruseHandler.getAliveUserIds();
                    SparseArray<ArraySet<String>> disabledUserPackagesByUserId =
                            new SparseArray<>();
                    for (int userId : userIds) {
                        ContentResolver contentResolverForUser;
                        try {
                            contentResolverForUser =
                                    mContext.createContextAsUser(UserHandle.of(userId), 0)
                                            .getContentResolver();
                        } catch (Exception e) {
                            Slogf.w(
                                    TAG,
                                    "Could not create context for user %d: %s",
                                    userId,
                                    e.getMessage());
                            continue;
                        }

                        String settingsValue =
                                Settings.Secure.getString(
                                        contentResolverForUser,
                                        TvWatchdogSettings.Secure
                                                .KEY_PACKAGES_DISABLED_ON_RESOURCE_OVERUSE);
                        ArraySet<String> packages = IoOveruseHandler.extractPackages(settingsValue);

                        if (!packages.isEmpty()) {
                            disabledUserPackagesByUserId.put(userId, packages);
                        }
                    }
                    mIoOveruseHandler.setDisabledUserPackagesByUserId(disabledUserPackagesByUserId);
                    if (DEBUG) {
                        Slogf.d(
                                TAG,
                                "Synced disabled user packages from Settings.Secure to cache.");
                    }
                });
    }

    @Override
    public boolean isDeviceIdle() {
        synchronized (mLock) {
            return mIsDeviceIdle;
        }
    }

    @Override
    public int reserveNotificationSlot(String userPackageUniqueId) {
        synchronized (mLock) {
            if (mActiveUserNotifications.contains(userPackageUniqueId)) {
                Slogf.w(TAG, "Dropping duplicate notification request for " + userPackageUniqueId);
                return -1;
            }

            final int initialOffset = mCurrentOveruseNotificationIdOffset;
            while (true) {
                final int notificationId =
                        TvWatchdogService.RESOURCE_OVERUSE_NOTIFICATION_BASE_ID
                                + mCurrentOveruseNotificationIdOffset;
                if (mActiveUserNotificationsByNotificationId.get(notificationId) == null) {
                    mActiveUserNotifications.add(userPackageUniqueId);
                    mActiveUserNotificationsByNotificationId.put(
                            notificationId, userPackageUniqueId);
                    mCurrentOveruseNotificationIdOffset =
                            (mCurrentOveruseNotificationIdOffset + 1)
                                    % TvWatchdogService.RESOURCE_OVERUSE_NOTIFICATION_MAX_OFFSET;
                    return notificationId;
                }

                mCurrentOveruseNotificationIdOffset =
                        (mCurrentOveruseNotificationIdOffset + 1)
                                % TvWatchdogService.RESOURCE_OVERUSE_NOTIFICATION_MAX_OFFSET;
                if (mCurrentOveruseNotificationIdOffset == initialOffset) {
                    Slogf.e(
                            TAG,
                            "All "
                                    + TvWatchdogService.RESOURCE_OVERUSE_NOTIFICATION_MAX_OFFSET
                                    + " notification slots are in use. Cannot post for "
                                    + userPackageUniqueId);
                    return -1;
                }
            }
        }
    }

    @Override
    public void cancelNotificationSlot(String userPackageUniqueId, int notificationId) {
        synchronized (mLock) {
            // Verify that the notification ID actually belongs to the package requesting the
            // cancellation.
            String owner = mActiveUserNotificationsByNotificationId.get(notificationId);

            if (Objects.equals(userPackageUniqueId, owner)) {
                mActiveUserNotifications.remove(userPackageUniqueId);
                mActiveUserNotificationsByNotificationId.remove(notificationId);
                if (DEBUG) {
                    Slogf.d(
                            TAG,
                            "Cancelled notification slot "
                                    + notificationId
                                    + " for "
                                    + userPackageUniqueId);
                }
            } else {
                // This handles the race condition: The slot was already reassigned
                // or cleared, so we do nothing to avoid corrupting the new state.
                Slogf.w(
                        TAG,
                        "Attempted to cancel notification slot "
                                + notificationId
                                + " for "
                                + userPackageUniqueId
                                + ", but it is currently owned by "
                                + (owner == null ? "null" : owner));
            }
        }
    }

    @Override
    public void onNotificationDismissed(int notificationId) {
        synchronized (mLock) {
            String userPackageUniqueId =
                    mActiveUserNotificationsByNotificationId.get(notificationId);
            if (userPackageUniqueId != null) {
                mActiveUserNotificationsByNotificationId.remove(notificationId);
                mActiveUserNotifications.remove(userPackageUniqueId);
                if (DEBUG) {
                    Slogf.d(TAG, "Cleared dismissed notification state for " + userPackageUniqueId);
                }
            }
        }
    }

    static final class ICarWatchdogServiceForSystemImpl extends ICarWatchdogServiceForSystem.Stub {
        private final WeakReference<TvWatchdogService> mServiceRef;

        ICarWatchdogServiceForSystemImpl(TvWatchdogService service) {
            mServiceRef = new WeakReference<>(service);
        }

        private TvWatchdogService getService() {
            return mServiceRef.get();
        }

        @Override
        public void checkIfAlive(int sessionId, int timeout) {
            // Health checking not supported in TV.
        }

        @Override
        public void prepareProcessTermination() {
            // Health checking not supported in TV.
        }

        @Override
        public void requestAidlVhalPid() {
            throw new UnsupportedOperationException("VHAL not supported in TV");
        }

        @Override
        public List<PackageInfo> getPackageInfosForUids(int[] uids, List<String> prefixes) {
            TvWatchdogService s = getService();
            return (s == null || s.mPackageInfoHandler == null)
                    ? Collections.emptyList()
                    : s.mPackageInfoHandler.getPackageInfosForUids(uids, prefixes);
        }

        @Override
        public void onLatestResourceStats(List<ResourceStats> stats) {
            TvWatchdogService service = getService();
            if (service == null || service.mIoOveruseHandler == null) return;
            for (ResourceStats resourceStats : stats) {
                if (resourceStats.resourceOveruseStats != null) {
                    service.mIoOveruseHandler.latestIoOveruseStats(
                            resourceStats.resourceOveruseStats.packageIoOveruseStats);
                }
            }
        }

        @Override
        public void resetResourceOveruseStats(List<String> packageNames) {
            TvWatchdogService s = getService();
            if (s != null && s.mIoOveruseHandler != null) {
                s.mIoOveruseHandler.resetResourceOveruseStats(new ArraySet<>(packageNames));
            }
        }

        @Override
        public void requestTodayIoUsageStats() {
            TvWatchdogService s = getService();
            if (s != null && s.mIoOveruseHandler != null) {
                s.mIoOveruseHandler.asyncSendTodayIoUsageStatsToDaemon();
            }
        }
    }

    public class TvWatchdogServiceInternal {
        public boolean performResourceOveruseKill(String packageName, @UserIdInt int userId) {
            mContext.enforceCallingOrSelfPermission(PERMISSION_CONTROL_TV_WATCHDOG_CONFIG, TAG);
            return (mIoOveruseHandler != null)
                    && mIoOveruseHandler.disablePackageForUser(packageName, userId);
        }

        public void injectPowerState(int powerCycle) {
            mContext.enforceCallingOrSelfPermission(PERMISSION_CONTROL_TV_WATCHDOG_CONFIG, TAG);
            onPowerState(powerCycle);
        }
    }

    static class TvWatchdogBinder extends ITvWatchdogService.Stub {
        private final WeakReference<TvWatchdogService> mServiceRef;

        TvWatchdogBinder(TvWatchdogService service) {
            mServiceRef = new WeakReference<>(service);
        }

        @Override
        public void dump(@NonNull FileDescriptor fd, @NonNull PrintWriter writer, String[] args) {
            TvWatchdogService service = mServiceRef.get();
            if (service == null) return;

            if (service.mContext.checkCallingOrSelfPermission(android.Manifest.permission.DUMP)
                    != PackageManager.PERMISSION_GRANTED) {
                writer.println("Permission Denial: Requester does not have DUMP permission.");
                return;
            }

            boolean isProto = false;
            if (args != null) {
                for (String arg : args) {
                    if ("--proto".equals(arg)) {
                        isProto = true;
                        break;
                    }
                }
            }

            if (isProto) {
                final ProtoOutputStream proto = new ProtoOutputStream(fd);
                if (service.mIoOveruseHandler != null) {
                    service.mIoOveruseHandler.dumpProto(proto);
                }
                proto.flush();
            } else {
                IndentingPrintWriter pw = new IndentingPrintWriter(writer, "  ");
                pw.println("*" + TvWatchdogService.class.getSimpleName() + "*");
                pw.increaseIndent();
                synchronized (service.mLock) {
                    pw.println("Display state: " + Display.stateToString(service.mDisplayState));
                    pw.println("Device idle (Garage Mode): " + service.mIsDeviceIdle);
                    pw.println("Connected to daemon: " + service.mIsConnectedToDaemon);
                    pw.println("Active notifications: " + service.mActiveUserNotifications.size());
                }
                if (service.mIoOveruseHandler != null) {
                    service.mIoOveruseHandler.dump(pw);
                }
                pw.decreaseIndent();
            }
        }

        @Override
        public ResourceOveruseStats getResourceOveruseStats(
                int resourceOveruseFlag, int maxStatsPeriod) {
            TvWatchdogService service = mServiceRef.get();
            if (service == null || service.mIoOveruseHandler == null) return null;
            return service.mIoOveruseHandler.getResourceOveruseStats(
                    resourceOveruseFlag, maxStatsPeriod);
        }

        @Override
        @EnforcePermission(PERMISSION_COLLECT_TV_WATCHDOG_METRICS)
        public List<ResourceOveruseStats> getAllResourceOveruseStats(
                int resourceOveruseFlag, int minimumStatsFlag, int maxStatsPeriod) {
            getAllResourceOveruseStats_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service != null) {
                if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID
                        && Binder.getCallingUid() != android.os.Process.ROOT_UID) {
                    service.mContext.enforceCallingPermission(
                            android.Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                            "Not authorized to query cross-user IO stats");
                }
                if (service.mIoOveruseHandler != null) {
                    return service.mIoOveruseHandler.getAllResourceOveruseStats(
                            resourceOveruseFlag, minimumStatsFlag, maxStatsPeriod);
                }
            }
            return Collections.emptyList();
        }

        @Override
        @EnforcePermission(PERMISSION_COLLECT_TV_WATCHDOG_METRICS)
        public ResourceOveruseStats getResourceOveruseStatsForUserPackage(
                @NonNull String packageName,
                @NonNull UserHandle userHandle,
                int resourceOveruseFlag,
                int maxStatsPeriod) {
            getResourceOveruseStatsForUserPackage_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service != null) {
                if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID
                        && Binder.getCallingUid() != android.os.Process.ROOT_UID
                        && android.os.UserHandle.getUserId(Binder.getCallingUid())
                                != userHandle.getIdentifier()) {
                    service.mContext.enforceCallingPermission(
                            android.Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                            "Not authorized to query cross-user IO stats");
                }
                if (service.mIoOveruseHandler != null) {
                    return service.mIoOveruseHandler.getResourceOveruseStatsForUserPackage(
                            packageName, userHandle, resourceOveruseFlag, maxStatsPeriod);
                }
            }
            return null;
        }

        @Override
        public void addResourceOveruseListener(
                int resourceOveruseFlag, @NonNull IResourceOveruseListener listener) {
            TvWatchdogService service = mServiceRef.get();
            if (service != null && service.mIoOveruseHandler != null) {
                service.mIoOveruseHandler.addResourceOveruseListener(resourceOveruseFlag, listener);
            }
        }

        @Override
        public void removeResourceOveruseListener(@NonNull IResourceOveruseListener listener) {
            TvWatchdogService service = mServiceRef.get();
            if (service != null && service.mIoOveruseHandler != null) {
                service.mIoOveruseHandler.removeResourceOveruseListener(listener);
            }
        }

        @Override
        @EnforcePermission(PERMISSION_COLLECT_TV_WATCHDOG_METRICS)
        public void addResourceOveruseListenerForSystem(
                int resourceOveruseFlag, @NonNull IResourceOveruseListener listener) {
            addResourceOveruseListenerForSystem_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service != null && service.mIoOveruseHandler != null) {
                service.mIoOveruseHandler.addResourceOveruseListenerForSystem(
                        resourceOveruseFlag, listener);
            }
        }

        @Override
        @EnforcePermission(PERMISSION_COLLECT_TV_WATCHDOG_METRICS)
        public void removeResourceOveruseListenerForSystem(
                @NonNull IResourceOveruseListener listener) {
            removeResourceOveruseListenerForSystem_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service != null && service.mIoOveruseHandler != null) {
                service.mIoOveruseHandler.removeResourceOveruseListenerForSystem(listener);
            }
        }

        @Override
        @EnforcePermission(PERMISSION_CONTROL_TV_WATCHDOG_CONFIG)
        public void setKillablePackageAsUser(
                String packageName, UserHandle userHandle, boolean isKillable) {
            setKillablePackageAsUser_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service != null) {
                if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID
                        && Binder.getCallingUid() != android.os.Process.ROOT_UID
                        && android.os.UserHandle.getUserId(Binder.getCallingUid())
                                != userHandle.getIdentifier()) {
                    service.mContext.enforceCallingPermission(
                            android.Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                            "Not authorized to modify cross-user IO stats");
                }
                if (service.mIoOveruseHandler != null) {
                    service.mIoOveruseHandler.setKillablePackageAsUser(
                            packageName, userHandle, isKillable);
                }
            }
        }

        @Override
        @NonNull
        @EnforcePermission(PERMISSION_CONTROL_TV_WATCHDOG_CONFIG)
        public List<PackageKillableState> getPackageKillableStatesAsUser(UserHandle user) {
            getPackageKillableStatesAsUser_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service != null) {
                if (Binder.getCallingUid() != android.os.Process.SYSTEM_UID
                        && Binder.getCallingUid() != android.os.Process.ROOT_UID
                        && android.os.UserHandle.getUserId(Binder.getCallingUid())
                                != user.getIdentifier()) {
                    service.mContext.enforceCallingPermission(
                            android.Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                            "Not authorized to query cross-user IO stats");
                }
                if (service.mIoOveruseHandler != null) {
                    return service.mIoOveruseHandler.getPackageKillableStatesAsUser(user);
                }
            }
            return Collections.emptyList();
        }

        @Override
        @EnforcePermission(PERMISSION_CONTROL_TV_WATCHDOG_CONFIG)
        public int setResourceOveruseConfigurations(
                List<ResourceOveruseConfiguration> configurations, int resourceOveruseFlag)
                throws RemoteException {
            setResourceOveruseConfigurations_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service == null || service.mIoOveruseHandler == null) return RETURN_CODE_ERROR;
            return service.mIoOveruseHandler.setResourceOveruseConfigurations(
                    configurations, resourceOveruseFlag);
        }

        @Override
        @NonNull
        @EnforcePermission(
                anyOf = {
                    PERMISSION_COLLECT_TV_WATCHDOG_METRICS,
                    PERMISSION_CONTROL_TV_WATCHDOG_CONFIG
                })
        public List<ResourceOveruseConfiguration> getResourceOveruseConfigurations(
                int resourceOveruseFlag) {
            getResourceOveruseConfigurations_enforcePermission();
            TvWatchdogService service = mServiceRef.get();
            if (service == null || service.mIoOveruseHandler == null)
                return Collections.emptyList();
            return service.mIoOveruseHandler.getResourceOveruseConfigurations(resourceOveruseFlag);
        }

        @Override
        public void onShellCommand(
                @Nullable FileDescriptor in,
                @Nullable FileDescriptor out,
                @Nullable FileDescriptor err,
                @NonNull String[] args,
                @Nullable android.os.ShellCallback callback,
                @NonNull android.os.ResultReceiver resultReceiver) {
            TvWatchdogService service = mServiceRef.get();
            if (service != null) {
                int callingUid = Binder.getCallingUid();
                if (callingUid != android.os.Process.SHELL_UID
                        && callingUid != android.os.Process.ROOT_UID) {
                    service.mContext.enforceCallingOrSelfPermission(
                            PERMISSION_CONTROL_TV_WATCHDOG_CONFIG, "onShellCommand");
                }
            }
            new TvWatchdogShellCommand(mServiceRef.get())
                    .exec(this, in, out, err, args, callback, resultReceiver);
        }
    }

    static class TvWatchdogShellCommand extends android.os.ShellCommand {
        private final TvWatchdogService mService;

        TvWatchdogShellCommand(TvWatchdogService service) {
            mService = service;
        }

        @Override
        public int onCommand(String cmd) {
            if (cmd == null) {
                return handleDefaultCommands(cmd);
            }
            if (mService == null) {
                return -1;
            }
            PrintWriter pw = getOutPrintWriter();
            final long identity = Binder.clearCallingIdentity();
            try {
                return switch (cmd) {
                    case "watchdog-resource-overuse-kill" -> {
                        performResourceOveruseKill(pw);
                        yield 0;
                    }
                    case "watchdog-io-set-3p-foreground-bytes" -> {
                        setWatchdogIoThirdPartyForegroundBytes(pw);
                        yield 0;
                    }
                    case "watchdog-io-get-3p-foreground-bytes" -> {
                        getWatchdogIoThirdPartyForegroundBytes(pw);
                        yield 0;
                    }
                    case "watchdog-inject-power-state" -> {
                        setWatchdogPowerState(pw);
                        yield 0;
                    }
                    case "watchdog-inject-ux-state" -> {
                        setWatchdogUxState(pw);
                        yield 0;
                    }
                    default -> handleDefaultCommands(cmd);
                };
            } catch (Exception e) {
                pw.println("Error: " + e);
                return -1;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }

        @Override
        public void onHelp() {
            PrintWriter pw = getOutPrintWriter();
            pw.println("TvWatchdogService commands:");
            pw.println("  help");
            pw.println("    Print this help text.");
            pw.println("  watchdog-resource-overuse-kill <packageName> [--user <userId>]");
            pw.println("  watchdog-io-set-3p-foreground-bytes <bytes>");
            pw.println("  watchdog-io-get-3p-foreground-bytes");
            pw.println("  watchdog-inject-power-state <shutdown-prepare|shutdown-enter>");
            pw.println(
                    "  watchdog-inject-ux-state <no-distraction|user-notification|no-interaction>");
        }

        private void performResourceOveruseKill(PrintWriter writer) {
            if (mService.mIoOveruseHandler == null) {
                writer.println("TV Watchdog Service is disabled or initializing.");
                return;
            }
            String packageName = getNextArgRequired();
            int userId = android.app.ActivityManager.getCurrentUser();
            String opt = getNextArg();
            if ("--user".equals(opt)) {
                userId = Integer.parseInt(getNextArgRequired());
            }

            boolean isKilled =
                    mService.mIoOveruseHandler.disablePackageForUser(packageName, userId);
            if (isKilled) {
                writer.printf(
                        "Successfully killed package '%s' for user %d\n", packageName, userId);
            } else {
                writer.printf("Failed to kill package '%s' for user %d\n", packageName, userId);
            }
        }

        private void setWatchdogIoThirdPartyForegroundBytes(PrintWriter writer) {
            if (mService.mIoOveruseHandler == null) {
                writer.println("TV Watchdog Service is disabled or initializing.");
                return;
            }
            String bytesStr = getNextArgRequired();
            try {
                long newForegroundModeBytes = Long.parseLong(bytesStr);
                int flag = IoOveruseHandler.FLAG_RESOURCE_OVERUSE_IO;
                List<ResourceOveruseConfiguration> configs =
                        mService.mIoOveruseHandler.getResourceOveruseConfigurations(flag);
                ResourceOveruseConfiguration thirdPartyConfig = null;
                for (ResourceOveruseConfiguration config : configs) {
                    if (config.getComponentType()
                            == ResourceOveruseConfiguration.COMPONENT_TYPE_THIRD_PARTY) {
                        thirdPartyConfig = config;
                        break;
                    }
                }
                if (thirdPartyConfig == null) {
                    writer.println("Failed to get third-party resource overuse configurations.");
                    return;
                }

                IoOveruseConfiguration ioConfig = thirdPartyConfig.getIoOveruseConfiguration();
                PerStateBytes thresholds = ioConfig.getComponentLevelThresholds();

                ResourceOveruseConfiguration newConfiguration =
                        new ResourceOveruseConfiguration.Builder(
                                        thirdPartyConfig.getComponentType(),
                                        thirdPartyConfig.getSafeToKillPackages(),
                                        thirdPartyConfig.getVendorPackagePrefixes(),
                                        thirdPartyConfig.getPackagesToAppCategoryTypes())
                                .setIoOveruseConfiguration(
                                        new IoOveruseConfiguration.Builder(
                                                        new PerStateBytes(
                                                                newForegroundModeBytes,
                                                                thresholds.getBackgroundModeBytes(),
                                                                thresholds.getGarageModeBytes()),
                                                        ioConfig.getPackageSpecificThresholds(),
                                                        ioConfig.getAppCategorySpecificThresholds(),
                                                        ioConfig.getSystemWideThresholds())
                                                .build())
                                .build();

                int result =
                        mService.mIoOveruseHandler.setResourceOveruseConfigurations(
                                Collections.singletonList(newConfiguration), flag);
                if (result == IoOveruseHandler.RETURN_CODE_SUCCESS) {
                    writer.printf(
                            "Successfully set third-party I/O overuse foreground threshold. {"
                                    + " foregroundModeBytes = %d } \n",
                            newForegroundModeBytes);
                } else {
                    writer.println("Failed to set third-party I/O overuse foreground threshold.");
                }
            } catch (Exception e) {
                writer.println(
                        "Failed to set third-party I/O overuse foreground threshold: "
                                + e.getMessage());
            }
        }

        private void getWatchdogIoThirdPartyForegroundBytes(PrintWriter writer) {
            if (mService.mIoOveruseHandler == null) {
                writer.println("TV Watchdog Service is disabled or initializing.");
                return;
            }
            try {
                int flag = IoOveruseHandler.FLAG_RESOURCE_OVERUSE_IO;
                List<ResourceOveruseConfiguration> configs =
                        mService.mIoOveruseHandler.getResourceOveruseConfigurations(flag);
                for (ResourceOveruseConfiguration config : configs) {
                    if (config.getComponentType()
                            == ResourceOveruseConfiguration.COMPONENT_TYPE_THIRD_PARTY) {
                        long foregroundBytes =
                                config.getIoOveruseConfiguration()
                                        .getComponentLevelThresholds()
                                        .getForegroundModeBytes();
                        writer.printf("foregroundModeBytes = %d \n", foregroundBytes);
                        return;
                    }
                }
                writer.println("Failed to get third-party I/O overuse foreground threshold.");
            } catch (Exception e) {
                writer.println("Failed to get third-party I/O overuse foreground threshold.");
            }
        }

        private void setWatchdogPowerState(PrintWriter writer) {
            String powerState = getNextArgRequired();
            if ("shutdown-prepare".equals(powerState)) {
                mService.onPowerState(PowerCycle.POWER_CYCLE_SHUTDOWN_PREPARE);
            } else if ("shutdown-enter".equals(powerState)) {
                mService.onPowerState(PowerCycle.POWER_CYCLE_SHUTDOWN_ENTER);
            } else {
                writer.printf(
                        "Invalid power state received (%s). Valid arguments: \"shutdown-prepare\" |"
                                + " \"shutdown-enter\"\n",
                        powerState);
            }
        }

        private void setWatchdogUxState(PrintWriter writer) {
            if (mService.mIoOveruseHandler == null) {
                writer.println("TV Watchdog Service is disabled or initializing.");
                return;
            }
            String uxState = getNextArgRequired();
            if ("no-distraction".equals(uxState)) {
                mService.mIoOveruseHandler.processUxStateChange(
                        IoOveruseHandler.UX_STATE_NO_DISTRACTION);
            } else if ("user-notification".equals(uxState)) {
                mService.mIoOveruseHandler.processUxStateChange(
                        IoOveruseHandler.UX_STATE_USER_NOTIFICATION);
            } else if ("no-interaction".equals(uxState)) {
                mService.mIoOveruseHandler.processUxStateChange(
                        IoOveruseHandler.UX_STATE_NO_INTERACTION);
            } else {
                writer.printf(
                        "Invalid ux state received (%s). Valid arguments: \"no-distraction\" |"
                                + " \"user-notification\" | \"no-interaction\"\n",
                        uxState);
            }
        }
    }

    private class TvWatchdogServiceInternalStub extends TvWatchdogServiceInternal {
        @Override
        public boolean performResourceOveruseKill(String packageName, int userId) {
            return false; // Safe default
        }

        @Override
        public void injectPowerState(int powerCycle) {
            // No-op
        }
    }
}
