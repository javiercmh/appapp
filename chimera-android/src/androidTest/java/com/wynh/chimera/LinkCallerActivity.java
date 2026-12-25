package com.wynh.chimera;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Another app that opens a chimera link without NEW_TASK, so the page starts inside its task. Runs in
 * the test APK's own UID without dependencies supplied by the target APK.
 */
public class LinkCallerActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // Recents can restore this screen without its extras.
        if (state != null || !getIntent().hasExtra("target")) return;
        String target = getIntent().getStringExtra("target");
        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(getIntent().getStringExtra("link")))
                .setClassName(target, "com.wynh.chimera.ChimeraMainActivity"));
    }
}
