// This class name is the JNI entry point of the app build's silent WireGuard library.
package com.wireguard.android.backend;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import com.wireguard.config.Config;
import com.wireguard.config.InetNetwork;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.PrintWriter;

public final class GoBackend extends VpnService {
    private static native int wgTurnOn(String name, int fd, String settings);
    private static native int wgGetSocketV4(int handle);
    private static native int wgGetSocketV6(int handle);
    private static native void wgTurnOff(int handle);
    private volatile int handle = -1;
    private boolean closed;

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "vpn")
                .setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("External VPN fixture").build());
        new Thread(this::connect).start();
    }

    private void connect() {
        File pipe = new File(getFilesDir(), "config.pipe");
        try (FileInputStream input = new FileInputStream(pipe)) {
            pipe.delete();
            Config config = Config.parse(input);
            if (prepare(this) != null) throw new IllegalStateException();
            System.loadLibrary("wg-go");
            String settings = config.toWgUserspaceString();
            Builder vpn = new Builder().setSession("external").setBlocking(true)
                    .setMtu(config.getInterface().getMtu().orElse(1280))
                    .addRoute("10.77.0.1", 32);
            for (InetNetwork address : config.getInterface().getAddresses()) {
                vpn.addAddress(address.getAddress(), address.getMask());
            }
            synchronized (this) {
                if (closed) return;
                try (ParcelFileDescriptor tun = vpn.establish()) {
                    handle = wgTurnOn("external", tun.detachFd(), settings);
                }
                if (handle < 0) throw new IllegalStateException();
                protect(wgGetSocketV4(handle));
                protect(wgGetSocketV6(handle));
            }
        } catch (Exception | LinkageError ignored) {
            // Parser exceptions can contain the input. Report failure by stopping only.
            stopSelf();
        }
    }

    @Override protected void dump(FileDescriptor fd, PrintWriter out, String[] args) {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (handle >= 0 && caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                && caps.getOwnerUid() == Process.myUid()) out.println("EXTERNAL_VPN_UP");
    }

    @Override public synchronized void onDestroy() {
        closed = true;
        if (handle >= 0) wgTurnOff(handle);
        handle = -1;
        super.onDestroy();
    }
}
