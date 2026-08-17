/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.tv.watchdogservice;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.app.ActivityManager;
import android.app.StatsManager;
import android.automotive.watchdog.IoOveruseStats;
import android.automotive.watchdog.PerStateBytes;
import android.automotive.watchdog.internal.PackageIoOveruseStats;
import android.os.Handler;
import android.os.PowerManager;
import android.os.UserHandle;
import android.testing.AndroidTestingRunner;
import android.testing.TestableContext;
import android.testing.TestableLooper;
import android.util.SparseArray;

import androidx.test.platform.app.InstrumentationRegistry;

import com.android.server.FgThread;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;

import java.lang.reflect.Field;
import java.util.Collections;

@RunWith(AndroidTestingRunner.class)
@TestableLooper.RunWithLooper
@SuppressWarnings("WakelockReleasedDangerously")
public class IoOveruseHandlerTest {

    // 0s delay + 5s execution buffer
    private static final long EXPECTED_WAKELOCK_TIMEOUT_MS = 5000L;

    @Mock private IoOveruseHandler.IoOveruseHelper mMockIoOveruseHelper;
    @Mock private CarWatchdogDaemonHelper mMockDaemonHelper;
    @Mock private PackageInfoHandler mMockPackageInfoHandler;
    @Mock private WatchdogStorage mMockWatchdogStorage;
    @Mock private TimeSource mMockTimeSource;
    @Mock private PowerManager.WakeLock mMockWakeLock;

    @org.junit.Rule
    public final TestableContext mContext =
            new TestableContext(InstrumentationRegistry.getInstrumentation().getTargetContext());

    private TestableLooper mTestableLooper;
    private PowerManager mMockPowerManager;
    private IoOveruseHandler mIoOveruseHandler;
    private StatsManager mMockStatsManager;
    private Handler mTestHandler;
    private org.mockito.MockitoSession mMockitoSession;

    @After
    public void tearDown() {
        if (mMockitoSession != null) {
            mMockitoSession.finishMocking();
        }
    }

    @Before
    public void setUp() throws Exception {
        mMockitoSession =
                com.android.dx.mockito.inline.extended.ExtendedMockito.mockitoSession()
                        .initMocks(this)
                        .strictness(org.mockito.quality.Strictness.LENIENT)
                        .startMocking();

        mTestableLooper = TestableLooper.get(this);
        mTestHandler = new Handler(mTestableLooper.getLooper());

        when(mMockTimeSource.getCurrentDate())
                .thenReturn(java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault()));

        mMockPowerManager = mock(PowerManager.class);
        when(mMockPowerManager.newWakeLock(anyInt(), anyString())).thenReturn(mMockWakeLock);
        mContext.addMockSystemService(PowerManager.class, mMockPowerManager);

        mMockStatsManager = mock(StatsManager.class);
        mContext.addMockSystemService(StatsManager.class, mMockStatsManager);

        try {
            Field fgHandlerField = FgThread.class.getDeclaredField("mHandler");
            fgHandlerField.setAccessible(true);
            fgHandlerField.set(FgThread.get(), mTestHandler);
        } catch (Exception e) {
            throw new RuntimeException("Failed to inject FgThread handler", e);
        }

        mIoOveruseHandler =
                new IoOveruseHandler(
                        mContext,
                        mMockIoOveruseHelper,
                        mMockDaemonHelper,
                        mMockPackageInfoHandler,
                        mMockWatchdogStorage,
                        mMockTimeSource,
                        3,
                        500 * 1024 * 1024,
                        90,
                        2,
                        0,
                        mTestHandler);

        Field mainHandlerField = IoOveruseHandler.class.getDeclaredField("mMainHandler");
        mainHandlerField.setAccessible(true);
        mainHandlerField.set(mIoOveruseHandler, mTestHandler);

        mIoOveruseHandler.init();
        mTestableLooper.processAllMessages();

        mIoOveruseHandler.processUxStateChange(IoOveruseHandler.UX_STATE_NO_INTERACTION);
    }

    private void triggerOveruse(int overuses) {
        int currentUser = ActivityManager.getCurrentUser();
        int testUid = UserHandle.getUid(currentUser, 10001);

        SparseArray<String> names = new SparseArray<>();
        names.put(testUid, "test.package");
        when(mMockPackageInfoHandler.getNamesForUids(any())).thenReturn(names);

        PackageIoOveruseStats stats = new PackageIoOveruseStats();
        stats.uid = testUid;
        stats.shouldNotify = true;
        stats.ioOveruseStats = new IoOveruseStats();
        stats.ioOveruseStats.killableOnOveruse = true;
        stats.ioOveruseStats.writtenBytes = new PerStateBytes();
        stats.ioOveruseStats.remainingWriteBytes = new PerStateBytes();
        stats.ioOveruseStats.totalOveruses = overuses;
        stats.forgivenWriteBytes = new PerStateBytes();

        mIoOveruseHandler.latestIoOveruseStats(Collections.singletonList(stats));
    }

    @Test
    public void testRevertAllWatchdogActions() throws Exception {
        mIoOveruseHandler.init();

        // Mock a disabled package
        android.util.SparseArray<android.util.ArraySet<String>> disabledPackages =
                new android.util.SparseArray<>();
        android.util.ArraySet<String> packages = new android.util.ArraySet<>();
        packages.add("com.test.app");
        disabledPackages.put(10, packages);

        mIoOveruseHandler.setDisabledUserPackagesByUserId(disabledPackages);

        mIoOveruseHandler.revertAllWatchdogActions();

        verify(mMockIoOveruseHelper)
                .setApplicationEnabledSettingForUser(
                        eq("com.test.app"),
                        eq(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT),
                        eq(0),
                        eq(10),
                        anyString());
    }

    @Test
    public void testWatchdogEnabledShortCircuit_skipsHandling() throws Exception {
        mIoOveruseHandler.setWatchdogEnabled(false);
        triggerOveruse(3);
        mTestableLooper.processAllMessages();

        // Ensure no user notifications were sent and no packages were disabled
        verify(mMockIoOveruseHelper, never()).sendUserNotifications(anyInt(), any());
        verify(mMockIoOveruseHelper, never()).onPackageDisabledLocked(anyString(), anyInt());
    }

    @Test
    public void testReadFromDatabase() {
        verify(mMockWatchdogStorage, atLeastOnce()).getUserPackageSettings();
        verify(mMockWatchdogStorage, atLeastOnce()).getTodayIoUsageStats();
    }

    @Test
    public void testWriteToDatabase() {
        when(mMockWatchdogStorage.startWrite()).thenReturn(true);
        mIoOveruseHandler.writeToDatabase();
        verify(mMockWatchdogStorage, atLeastOnce()).saveUserPackageSettings(anyList());
        verify(mMockWatchdogStorage, atLeastOnce()).endWrite();
    }

    @Test
    public void testOnDaemonConnectionChange() throws Exception {
        mIoOveruseHandler.onDaemonConnectionChange(true);
        mTestableLooper.processAllMessages();
        verify(mMockDaemonHelper, atLeastOnce()).getResourceOveruseConfigurations();
    }

    @Test
    public void testLatestIoOveruseStatsCalculatesWakeLockMathCorrectly() throws Exception {
        triggerOveruse(3);
        mTestableLooper.processAllMessages();
        verify(mMockWakeLock, atLeastOnce()).acquire(EXPECTED_WAKELOCK_TIMEOUT_MS);
        verify(mMockWatchdogStorage, atLeastOnce()).markDirty();
    }

    @Test
    public void testWakeLockAcquisitionAndDebouncing() throws Exception {
        mIoOveruseHandler = org.mockito.Mockito.spy(mIoOveruseHandler);
        org.mockito.Mockito.doReturn(true).when(mIoOveruseHandler).isEnforceAppDisablement();

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        verify(mMockPowerManager, atLeastOnce())
                .newWakeLock(eq(PowerManager.PARTIAL_WAKE_LOCK), anyString());

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        verify(mMockWakeLock, times(2)).acquire(EXPECTED_WAKELOCK_TIMEOUT_MS);
    }

    @Test
    public void testProcessUxStateChangeTriggersWakeLockScheduler() throws Exception {
        mIoOveruseHandler.processUxStateChange(IoOveruseHandler.UX_STATE_NO_DISTRACTION);
        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        reset(mMockWakeLock);

        mIoOveruseHandler.processUxStateChange(IoOveruseHandler.UX_STATE_NO_INTERACTION);
        when(mMockWakeLock.isHeld()).thenReturn(true);
        mTestableLooper.processAllMessages();

        verify(mMockWakeLock, atLeastOnce()).acquire(EXPECTED_WAKELOCK_TIMEOUT_MS);
        verify(mMockWakeLock, times(1)).release();
    }

    @Test
    public void testTokenPreventsGhostRunnableExecution() throws Exception {
        when(mMockPowerManager.isInteractive()).thenReturn(false);
        when(mMockWakeLock.isHeld()).thenReturn(true);

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        Field pendingField = IoOveruseHandler.class.getDeclaredField("mIsMitigationPending");
        pendingField.setAccessible(true);
        pendingField.set(mIoOveruseHandler, false);

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        verify(mMockIoOveruseHelper, times(1))
                .logKillStatsReported(anyInt(), anyInt(), anyInt(), anyInt(), any(), any());
    }

    @Test
    public void testWakeLockNaturalTimeoutLogsError() throws Exception {
        when(mMockPowerManager.isInteractive()).thenReturn(false);
        when(mMockWakeLock.isHeld()).thenReturn(false);

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        verify(mMockWakeLock, never()).release();

        Field pendingField = IoOveruseHandler.class.getDeclaredField("mIsMitigationPending");
        pendingField.setAccessible(true);
        assertFalse((boolean) pendingField.get(mIoOveruseHandler));
    }

    @Test
    public void testHandlerPostDelayedFails_ResetsStateAndReleasesLock() throws Exception {
        Handler mockHandler = mock(Handler.class);
        when(mockHandler.postDelayed(any(Runnable.class), anyLong())).thenReturn(false);

        Field mainHandlerField = IoOveruseHandler.class.getDeclaredField("mMainHandler");
        mainHandlerField.setAccessible(true);
        mainHandlerField.set(mIoOveruseHandler, mockHandler);

        when(mMockWakeLock.isHeld()).thenReturn(true);

        try {
            triggerOveruse(5);
            mTestableLooper.processAllMessages();

            verify(mMockWakeLock, atLeastOnce()).release();

            Field pendingField = IoOveruseHandler.class.getDeclaredField("mIsMitigationPending");
            pendingField.setAccessible(true);
            assertFalse((boolean) pendingField.get(mIoOveruseHandler));
        } finally {
            mainHandlerField.set(mIoOveruseHandler, mTestHandler);
        }
    }

    @Test
    public void testEnforcementMode_enforcesDisablement() throws Exception {
        mIoOveruseHandler = spy(mIoOveruseHandler);
        doReturn(true).when(mIoOveruseHandler).isEnforceAppDisablement();

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        verify(mMockIoOveruseHelper, atLeastOnce())
                .setApplicationEnabledSettingForUser(
                        anyString(), anyInt(), anyInt(), anyInt(), anyString());
    }

    @Test
    public void testMonitoringMode_bypassesDisablement() throws Exception {
        mIoOveruseHandler = spy(mIoOveruseHandler);
        doReturn(false).when(mIoOveruseHandler).isEnforceAppDisablement();

        triggerOveruse(5);
        mTestableLooper.processAllMessages();

        verify(mMockIoOveruseHelper, never())
                .setApplicationEnabledSettingForUser(
                        anyString(), anyInt(), anyInt(), anyInt(), anyString());
    }
}
