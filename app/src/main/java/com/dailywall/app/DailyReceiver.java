package com.dailywall.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import java.util.Calendar;

/**
 * Changes the wallpaper at midnight, and re-arms the midnight alarm after a reboot, an app update
 * or a clock change. A spoofed broadcast is harmless: the change only happens once per date.
 */
public class DailyReceiver extends BroadcastReceiver {

    static final String ACTION_MIDNIGHT = "com.dailywall.app.MIDNIGHT";

    /** Arms (or, with daily changes off, cancels) the alarm for the coming midnight. */
    static void scheduleMidnight(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0,
                new Intent(c, DailyReceiver.class).setAction(ACTION_MIDNIGHT),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (!WallpaperRepo.autoChange(c)) {
            am.cancel(pi);
            return;
        }
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_MONTH, 1);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 1);
        cal.set(Calendar.MILLISECOND, 0);
        long at = cal.getTimeInMillis();
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setWindow(AlarmManager.RTC_WAKEUP, at, 10 * 60 * 1000L, pi);
            }
        } catch (RuntimeException e) {
            Log.w("DailyWall", "could not set the midnight alarm", e);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        Context c = context.getApplicationContext();
        if (!ACTION_MIDNIGHT.equals(intent.getAction())) {
            // Boot, app update or clock change: alarms are gone or point at the wrong time.
            scheduleMidnight(c);
            DailyJobService.schedule(c, WallpaperRepo.autoChange(c));
            return;
        }
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                Log.i("DailyWall", "midnight alarm");
                // The prepared picture needs no network. If none is ready, a job fetches one as
                // soon as there is a connection; it also prepares tomorrow's picture.
                WallpaperRepo.midnight(c);
                DailyJobService.runSoon(c);
            } finally {
                scheduleMidnight(c);
                result.finish();
            }
        }).start();
    }
}
