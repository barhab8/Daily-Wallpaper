package com.dailywall.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

import java.util.concurrent.TimeUnit;

/**
 * Runs a few times a day when the network is available. It downloads and applies
 * a new wallpaper only when the date has changed, so most runs do nothing.
 */
public class DailyJobService extends JobService {

    private static final int JOB_ID = 1;

    static void schedule(Context c, boolean enabled) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (!enabled) {
            js.cancel(JOB_ID);
            return;
        }
        if (js.getPendingJob(JOB_ID) != null) return;
        try {
            js.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(c, DailyJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(TimeUnit.HOURS.toMillis(6))
                    .setPersisted(true)
                    .build());
        } catch (RuntimeException e) {
            // Never let a scheduler problem crash the app; the manual button still works.
            Log.w("DailyWall", "could not schedule daily job", e);
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            boolean retry = false;
            try {
                WallpaperRepo.refresh(this);
                String today = WallpaperRepo.today();
                if (!today.equals(WallpaperRepo.prefs(this).getString("applied", null))) {
                    WallpaperRepo.apply(this);
                }
            } catch (Exception e) {
                Log.w("DailyWall", "daily job failed", e);
                retry = true;
            }
            jobFinished(params, retry);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
