package app.bloodbrowser;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;

/** Shows that agent access is on, for as long as it is. */
public final class AgentService extends Service {
    @Override
    public int onStartCommand(Intent i, int flags, int start) {
        Notification n = new Notification.Builder(this, App.WORKING).setSmallIcon(R.drawable.ic_agent).setContentTitle("Agent access is on")
                .setContentText("Tools on a connected computer can use a separate browser here").setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stop), "Turn off",
                        PendingIntent.getService(this, 1, new Intent(this, AgentService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)).build()).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(2, n);
        if (i == null || "stop".equals(i.getAction()) || !App.of(this).agent.isOn()) App.of(this).agent.stop();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
