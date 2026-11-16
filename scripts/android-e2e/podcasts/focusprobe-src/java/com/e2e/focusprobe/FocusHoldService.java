package com.e2e.focusprobe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/** Holds an AUDIOFOCUS_GAIN_TRANSIENT request like a silent leak / ringing
 *  app / dictation. Modes via intent extras (action "hold"):
 *  audible=true -> also plays a looping tone (ACTIVE playback config);
 *  mic=true     -> also holds an AudioRecord (dictation replica);
 *  abandon_after_ms=N -> abandon focus N ms after taking it (short holder).
 *  action "release" -> give everything back. */
public class FocusHoldService extends Service {
    static final String TAG = "FocusProbe";
    private static final String CH = "probe";

    private AudioFocusRequest afr;
    private AudioTrack track;
    private AudioRecord record;
    private Thread micThread;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final AudioManager.OnAudioFocusChangeListener listener = change ->
        Log.i(TAG, "focus change: " + change);

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : "hold";
        if ("release".equals(action)) {
            releaseAll();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground();
        boolean audible = intent.getBooleanExtra("audible", false);
        boolean mic = intent.getBooleanExtra("mic", false);
        long abandonAfter = intent.getLongExtra("abandon_after_ms", -1);

        AudioManager am = getSystemService(AudioManager.class);
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();
        afr = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(listener)
            .build();
        int res = am.requestAudioFocus(afr);
        Log.i(TAG, "requestAudioFocus(GAIN_TRANSIENT) -> " + res);

        if (audible) startTone();
        if (mic) startMic();
        if (abandonAfter >= 0) {
            h.postDelayed(this::releaseFocus, abandonAfter);
            Log.i(TAG, "will abandon focus after " + abandonAfter + "ms");
        }
        return START_STICKY;
    }

    private void startForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CH, "probe", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
        Notification n = new Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic)
            .setContentTitle("FocusProbe holding")
            .build();
        startForeground(1, n);
    }

    private void startTone() {
        stopTone();
        int sr = 44100;
        int buf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).build(),
            new AudioFormat.Builder().setSampleRate(sr)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            buf, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
        double freq = 440.0;
        short[] samples = new short[sr / 10];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (Math.sin(2 * Math.PI * i * freq / sr) * 8000);
        }
        track.play();
        Thread t = new Thread(() -> {
            while (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                track.write(samples, 0, samples.length);
            }
        }, "probe-tone");
        t.start();
        Log.i(TAG, "tone playing");
    }

    private void startMic() {
        stopMic();
        int sr = 16000;
        int buf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT);
        record = new AudioRecord(android.media.MediaRecorder.AudioSource.MIC, sr,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf);
        record.startRecording();
        micThread = new Thread(() -> {
            byte[] b = new byte[4096];
            while (record != null && record.getState() == AudioRecord.STATE_INITIALIZED
                    && record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                record.read(b, 0, b.length);
            }
        }, "probe-mic");
        micThread.start();
        Log.i(TAG, "mic recording");
    }

    private void releaseFocus() {
        if (afr != null) {
            AudioManager am = getSystemService(AudioManager.class);
            am.abandonAudioFocusRequest(afr);
            Log.i(TAG, "focus abandoned");
            afr = null;
        }
    }

    private void stopTone() {
        if (track != null) {
            track.stop();
            track.release();
            track = null;
            Log.i(TAG, "tone stopped");
        }
    }

    private void stopMic() {
        if (record != null) {
            record.stop();
            record.release();
            record = null;
            Log.i(TAG, "mic stopped");
        }
    }

    private void releaseAll() {
        h.removeCallbacksAndMessages(null);
        releaseFocus();
        stopTone();
        stopMic();
        Log.i(TAG, "released all");
    }

    @Override
    public void onDestroy() {
        releaseAll();
        super.onDestroy();
    }
}
