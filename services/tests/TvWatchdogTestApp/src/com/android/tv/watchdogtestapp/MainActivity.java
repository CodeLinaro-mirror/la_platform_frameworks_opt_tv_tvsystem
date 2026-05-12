/*
 * Copyright 2026 The Android Open Source Project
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

package com.android.tv.watchdogtestapp;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

public class MainActivity extends Activity {
    private static final String TAG = "TvWatchdogTestApp";
    private static final int TARGET_MB = 3584; // 3.5 GiB
    private static final int BUFFER_SIZE = 1024 * 1024; // 1 MB

    private TextView mStatusText;
    private ProgressBar mProgressBar;
    private Button mThrashButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        mStatusText = findViewById(R.id.status_text);
        mProgressBar = findViewById(R.id.progress_bar);
        mThrashButton = findViewById(R.id.thrash_button);

        mThrashButton.setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        mThrashButton.setEnabled(false);
                        startThrashing();
                    }
                });
    }

    private void startThrashing() {
        Log.i(TAG, "Started continuous block overwrite to trigger Watchdog...");
        new Thread(
                        new Runnable() {
                            @Override
                            public void run() {
                                long remainingBytes = (long) TARGET_MB * 1024 * 1024;
                                long totalBytesWritten = 0;
                                long chunkSize = 200 * 1024 * 1024L; // Write in 200 MB chunks
                                Runtime runtime = Runtime.getRuntime();

                                while (remainingBytes > 0) {
                                    long bytesToWrite = Math.min(chunkSize, remainingBytes);
                                    // Use unique files to prevent VFS mapping locks
                                    File uniqueFile =
                                            new File(
                                                    getCacheDir(),
                                                    Long.toString(System.nanoTime()));

                                    try (FileOutputStream fos = new FileOutputStream(uniqueFile)) {
                                        long chunkRemaining = bytesToWrite;
                                        while (chunkRemaining > 0) {
                                            // Calculate heap-safe memory allocation (using / 2)
                                            long totalFreeMemory =
                                                    runtime.maxMemory()
                                                            - runtime.totalMemory()
                                                            + runtime.freeMemory();
                                            int writeBytes =
                                                    (int)
                                                            Math.min(
                                                                    totalFreeMemory / 2,
                                                                    chunkRemaining);

                                            // Safe fallback if the heap is incredibly tight
                                            if (writeBytes <= 0) {
                                                writeBytes = BUFFER_SIZE;
                                            }

                                            try {
                                                fos.write(new byte[writeBytes]);
                                            } catch (IOException e) {
                                                Log.e(
                                                        TAG,
                                                        "I/O exception while writing to disk",
                                                        e);
                                                break;
                                            }
                                            chunkRemaining -= writeBytes;
                                        }

                                        // Sync EXACTLY ONCE per chunk/file to prevent I/O bus
                                        // freeze
                                        fos.getFD().sync();

                                    } catch (IOException e) {
                                        Log.e(TAG, "Error writing payload", e);
                                        break;
                                    }

                                    // Delete the file immediately to free up NAND blocks
                                    uniqueFile.delete();
                                    totalBytesWritten += bytesToWrite;
                                    remainingBytes -= bytesToWrite;

                                    final int currentMb = (int) (totalBytesWritten / (1024 * 1024));
                                    runOnUiThread(
                                            new Runnable() {
                                                @Override
                                                public void run() {
                                                    mStatusText.setText(
                                                            "Writing: "
                                                                    + currentMb
                                                                    + " MB / "
                                                                    + TARGET_MB
                                                                    + " MB");
                                                    mProgressBar.setProgress(currentMb);
                                                }
                                            });

                                    // CRITICAL: Give system_server and eMMC controller time to
                                    // breathe
                                    try {
                                        Thread.sleep(1500);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        break;
                                    }
                                }

                                Log.i(TAG, "Finished writing " + TARGET_MB + " MB.");
                                runOnUiThread(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                mStatusText.setText(
                                                        "Finished! Waiting for Watchdog...");
                                            }
                                        });
                            }
                        })
                .start();
    }
}
