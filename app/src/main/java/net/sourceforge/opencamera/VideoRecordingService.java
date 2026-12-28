package net.sourceforge.opencamera;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/** Foreground service used to keep video recording alive when Open Camera goes into the
 *  background or the screen turns off.
 *  Uses foreground service types camera and microphone (the latter only if RECORD_AUDIO has been
 *  granted), plus a partial wake lock to keep the CPU running while the screen is off.
 */
public class VideoRecordingService extends Service {
    private static final String TAG = "VideoRecordingService";

    private static final String CHANNEL_ID = "opencamera_video_recording";
    private static final int NOTIFICATION_ID = 2;

    public static final String ACTION_START = "net.sourceforge.opencamera.action.START_VIDEO_RECORDING";
    public static final String ACTION_STOP = "net.sourceforge.opencamera.action.STOP_VIDEO_RECORDING";
    private static final String EXTRA_STOP_FROM_NOTIFICATION = "stop_from_notification";

    public interface StopRecordingCallback {
        void onStopRecordingRequested();
    }

    // n.b., strong reference (not WeakReference) - an anonymous callback object has no other strong
    // reference and would otherwise be garbage collected. Cleared in MainActivity.onDestroy().
    private static StopRecordingCallback stop_callback;
    private static volatile boolean service_running;

    private PowerManager.WakeLock wake_lock;

    public static void setStopRecordingCallback(@Nullable StopRecordingCallback callback) {
        stop_callback = callback;
    }

    /** Clears the stop callback only if it is still the given callback (so that an old
     *  MainActivity being destroyed doesn't clear a newer activity's callback).
     */
    public static void clearStopRecordingCallback(@Nullable StopRecordingCallback callback) {
        if( stop_callback == callback ) {
            stop_callback = null;
        }
    }

    /** Starts the foreground service (or does nothing if it is already running).
     *  Should be called while the app is in the foreground.
     */
    public static void startRecording(Context context) {
        if( service_running ) {
            if( MyDebug.LOG )
                Log.d(TAG, "startRecording: service already running");
            return;
        }
        if( MyDebug.LOG )
            Log.d(TAG, "startRecording");
        Intent intent = new Intent(context, VideoRecordingService.class);
        intent.setAction(ACTION_START);
        try {
            ContextCompat.startForegroundService(context, intent);
        }
        catch(RuntimeException e) {
            // e.g., BackgroundServiceStartNotAllowedException on Android 12+ if called from background
            MyDebug.logStackTrace(TAG, "failed to start foreground service", e);
        }
    }

    /** Stops the foreground service, removing the notification and releasing the wake lock.
     */
    public static void stopRecording(Context context) {
        if( MyDebug.LOG )
            Log.d(TAG, "stopRecording");
        Intent intent = new Intent(context, VideoRecordingService.class);
        try {
            context.stopService(intent);
        }
        catch(RuntimeException e) {
            MyDebug.logStackTrace(TAG, "failed to stop foreground service", e);
        }
    }

    public static boolean isRunning() {
        return service_running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if( MyDebug.LOG )
            Log.d(TAG, "onCreate");
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if( MyDebug.LOG )
            Log.d(TAG, "onStartCommand");
        String action = intent != null ? intent.getAction() : ACTION_START;

        if( ACTION_STOP.equals(action) ) {
            boolean from_notification = intent != null && intent.getBooleanExtra(EXTRA_STOP_FROM_NOTIFICATION, false);
            if( from_notification ) {
                // Ask the app to stop recording; the service will then be stopped by the app
                // once recording has been stopped. If there is no callback, stop the service now.
                if( !notifyStopCallback() ) {
                    stopForegroundCompat();
                    stopSelf();
                }
            }
            else {
                stopForegroundCompat();
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        // ACTION_START
        if( !startForegroundCompat() ) {
            // If we can't run as a foreground service, there's no point keeping the service
            // alive, and recording won't be able to continue in the background.
            notifyStopCallback();
            stopSelf();
            return START_NOT_STICKY;
        }
        service_running = true;
        acquireWakeLock();
        return START_NOT_STICKY;
    }

    private boolean startForegroundCompat() {
        try {
            Notification notification = buildNotification();
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                if( ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ) {
                    types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIFICATION_ID, notification, types);
            }
            else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        }
        catch(RuntimeException e) {
            // e.g., SecurityException on Android 14+ if while-in-use permissions / FGS types aren't allowed
            MyDebug.logStackTrace(TAG, "failed to start foreground", e);
            return false;
        }
    }

    private void stopForegroundCompat() {
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        else {
            //noinspection deprecation
            stopForeground(true);
        }
    }

    private boolean notifyStopCallback() {
        StopRecordingCallback callback = stop_callback;
        if( callback == null ) {
            return false;
        }
        new Handler(Looper.getMainLooper()).post(callback::onStopRecordingRequested);
        return true;
    }

    private void acquireWakeLock() {
        if( wake_lock == null ) {
            PowerManager power_manager = (PowerManager)getSystemService(Context.POWER_SERVICE);
            if( power_manager == null ) {
                return;
            }
            wake_lock = power_manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCamera:VideoRecording");
            wake_lock.setReferenceCounted(false);
        }
        if( !wake_lock.isHeld() ) {
            if( MyDebug.LOG )
                Log.d(TAG, "acquire wake lock");
            wake_lock.acquire();
        }
    }

    private void releaseWakeLock() {
        if( wake_lock != null && wake_lock.isHeld() ) {
            if( MyDebug.LOG )
                Log.d(TAG, "release wake lock");
            try {
                wake_lock.release();
            }
            catch(RuntimeException e) {
                MyDebug.logStackTrace(TAG, "failed to release wake lock", e);
            }
        }
    }

    private void createNotificationChannel() {
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ) {
            NotificationManager notification_manager = getSystemService(NotificationManager.class);
            if( notification_manager == null || notification_manager.getNotificationChannel(CHANNEL_ID) != null ) {
                return;
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.video_recording_notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.video_recording_notification_channel_description));
            channel.setShowBadge(false);
            notification_manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent launch_intent = new Intent(this, MainActivity.class);
        launch_intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pending_intent_flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content_intent = PendingIntent.getActivity(this, 0, launch_intent, pending_intent_flags);

        Intent stop_intent = new Intent(this, VideoRecordingService.class);
        stop_intent.setAction(ACTION_STOP);
        stop_intent.putExtra(EXTRA_STOP_FROM_NOTIFICATION, true);
        PendingIntent stop_intent_pending = PendingIntent.getService(this, 1, stop_intent, pending_intent_flags);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_notify_take_photo)
                .setContentTitle(getString(R.string.video_recording_notification_title))
                .setContentText(getString(R.string.video_recording_notification_text))
                .setContentIntent(content_intent)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(R.drawable.ic_stat_notify_take_photo, getString(R.string.video_recording_notification_stop), stop_intent_pending);
        return builder.build();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if( MyDebug.LOG )
            Log.d(TAG, "onDestroy");
        service_running = false;
        releaseWakeLock();
        stopForegroundCompat();
        super.onDestroy();
    }
}
