package app.dfumac;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/** Foreground service that keeps the process alive (USB, downloads, restore). */
public class EngineService extends Service {
    private static final String CHANNEL = "engine";
    private static final int ID = 1;

    static void start(Context ctx) {
        ctx.startForegroundService(new Intent(ctx, EngineService.class));
    }

    static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, EngineService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "DFU Mac", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("DFU Mac")
                .setContentText("Ready to restore your Mac. Keep the app open during the process.")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        Core.get(this);
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!Core.get(this).isBusy()) stopSelf();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
