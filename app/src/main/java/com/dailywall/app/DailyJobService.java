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
 * Network work in the background: catches up on the daily change if the midnight alarm could not
 * do it, and downloads tomorrow's picture ahead of time. Most runs do nothing.
 */
public class DailyJobService extends JobService {

    private static final int JOB_PERIODIC = 1, JOB_SOON = 2;

    /** Safety net: every few hours while daily changes are on. */
    static void schedule(Context c, boolean enabled) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (!enabled) {
            js.cancel(JOB_PERIODIC);
            js.cancel(JOB_SOON);
            return;
        }
        if (js.getPendingJob(JOB_PERIODIC) != null) return;
        submit(js, new JobInfo.Builder(JOB_PERIODIC, new ComponentName(c, DailyJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(TimeUnit.HOURS.toMillis(6))
                .setPersisted(true)
                .build());
    }

    /** One run as soon as there is a connection. */
    static void runSoon(Context c) {
        if (!WallpaperRepo.autoChange(c)) return;
        submit(c.getSystemService(JobScheduler.class),
                new JobInfo.Builder(JOB_SOON, new ComponentName(c, DailyJobService.class))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .build());
    }

    private static void submit(JobScheduler js, JobInfo job) {
        try {
            js.schedule(job);
        } catch (RuntimeException e) {
            // Never let a scheduler problem crash the app; the midnight alarm and the app still work.
            Log.w("DailyWall", "could not schedule job " + job.getId(), e);
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            boolean retry = false;
            try {
                WallpaperRepo.daily(this);
            } catch (Exception e) {
                Log.w("DailyWall", "daily job failed", e);
                retry = true;
            }
            WallpaperRepo.prepareNext(this);
            jobFinished(params, retry);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
