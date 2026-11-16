package com.e2e.focusprobe;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Starts the focus-hold service with intent extras. Modes:
 *  hold (silent leak), hold+audible, hold+mic (dictation replica),
 *  abandon_after_ms (short holder), release. */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dispatch(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        dispatch(i);
    }

    private void dispatch(Intent i) {
        if (i == null) return;
        Intent s = new Intent(this, FocusHoldService.class);
        String mode = i.getStringExtra("mode");
        if ("release".equals(mode)) {
            s.setAction("release");
        } else {
            s.setAction("hold");
            s.putExtras(i);
        }
        startForegroundService(s);
        finish();
    }
}
