package com.lm3labs.externalvpn.ci;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import com.wireguard.android.backend.GoBackend;
import java.io.File;

public final class Start extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            Os.mkfifo(new File(getFilesDir(), "config.pipe").getPath(), 0600);
            startForegroundService(new Intent(this, GoBackend.class));
        } catch (ErrnoException ignored) {
            // Fail closed: never use a regular file for the configuration.
        }
        finish();
    }
}
