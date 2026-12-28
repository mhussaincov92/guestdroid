package io.github.aaron_gh.guestdroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.TimeUnit;

/** Optional host-side VirGL server test. This alone does not accelerate the guest. */
public final class VirglRendererService extends Service {
    static final String ACTION_START = "io.github.aaron_gh.guestdroid.action.VIRGL_START";
    static final String ACTION_STOP = "io.github.aaron_gh.guestdroid.action.VIRGL_STOP";
    static final String PREFS = "guestdroid_virgl_renderer";
    static final String KEY_STATE = "state";
    static final String KEY_MESSAGE = "message";
    private static final String TAG = "GuestDroidVirGL";
    private static final String CHANNEL = "virgl_renderer";
    private static final int NOTIFICATION_ID = 71;

    private volatile Process server;
    private volatile File socket;
    private volatile File log;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopServer();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID,
                notification(getString(R.string.display_gpu_service_starting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        if (server == null || !server.isAlive()) startServer();
        return START_NOT_STICKY;
    }

    private void startServer() {
        File home = new File(getFilesDir(), "gd");
        if (!home.isDirectory() && !home.mkdirs()) {
            fail("Cannot create GuestDroid's private runtime directory.");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        File executable = new File(getApplicationInfo().nativeLibraryDir, "libvirgl-server.so");
        if (!executable.isFile() || !executable.canExecute()) {
            fail("The VirGL server is not included in this APK.");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        socket = new File(home, "virgl.sock");
        log = new File(home, "virgl.log");
        socket.delete();
        Process launched = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(executable.getAbsolutePath(),
                    "--use-egl-surfaceless", "--use-gles", "--socket-path", socket.getAbsolutePath());
            builder.redirectErrorStream(true);
            builder.redirectOutput(log);
            launched = builder.start();
            // The renderer has no stdin protocol; close the unused pipe just as its reference
            // Android implementation does.
            launched.getOutputStream().close();
        } catch (Exception e) {
            if (launched != null) launched.destroyForcibly();
            Log.e(TAG, "Cannot start the VirGL host renderer", e);
            fail(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        server = launched;
        publish("starting", getString(R.string.display_gpu_service_starting));
        final Process started = launched;
        new Thread(() -> awaitSocket(started), "GuestDroidVirGLMonitor").start();
    }

    private void awaitSocket(Process started) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        boolean listening = false;
        while (System.nanoTime() < deadline && started.isAlive()) {
            if (server != started) return;
            File path = socket;
            if (path != null && path.exists()) {
                listening = true;
                break;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (server != started) return;

        if (!listening) {
            boolean alive = started.isAlive();
            if (alive) {
                started.destroy();
                try {
                    if (!started.waitFor(1, TimeUnit.SECONDS)) started.destroyForcibly();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    started.destroyForcibly();
                }
            }
            if (server != started) return;
            server = null;
            File path = socket;
            socket = null;
            if (path != null) path.delete();
            String details = readLogTail(log);
            String reason = alive
                    ? "The renderer did not create its socket within 12 seconds; the process was stopped."
                    : "The renderer process exited with code " + started.exitValue();
            String message = fail(reason + (details.isEmpty() ? "" : ". " + details));
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(message));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }

        String message = getString(R.string.display_gpu_service_listening);
        publish("listening", message);
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(message));

        // Keep watching the child. A stale "listening" message is misleading if it exits later.
        final int exitCode;
        try {
            exitCode = started.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (server != started) return;

        server = null;
        File path = socket;
        socket = null;
        if (path != null) path.delete();
        String details = readLogTail(log);
        String failure = fail("The renderer exited unexpectedly with code " + exitCode
                + (details.isEmpty() ? "" : ". " + details));
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(failure));
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private String fail(String details) {
        String message = getString(R.string.display_gpu_service_failed, details);
        publish("failed", message);
        return message;
    }

    private String readLogTail(File file) {
        if (file == null || !file.isFile()) return "";
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long length = input.length(), start = Math.max(0, length - 2048);
            byte[] bytes = new byte[(int) (length - start)];
            input.seek(start);
            input.readFully(bytes);
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "Renderer log could not be read: " + e.getMessage();
        }
    }

    private Notification notification(String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.display_gpu_service_channel), NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, VirglRendererService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(getString(R.string.display_gpu_service_title))
                .setContentText(text).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null,
                        getString(R.string.display_gpu_service_stop), stop).build())
                .setOngoing(true).build();
    }

    private void publish(String state, String message) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_STATE, state).putString(KEY_MESSAGE, message).apply();
    }

    private void stopServer() {
        Process p = server;
        boolean hadServer = p != null || socket != null;
        server = null;
        if (p != null && p.isAlive()) {
            p.destroy();
            try { if (!p.waitFor(1, TimeUnit.SECONDS)) p.destroyForcibly(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); p.destroyForcibly(); }
        }
        File path = socket;
        socket = null;
        if (path != null) path.delete();
        if (hadServer) publish("stopped", getString(R.string.display_gpu_service_stopped));
    }

    @Override
    public void onDestroy() {
        stopServer();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
