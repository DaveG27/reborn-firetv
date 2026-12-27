package app.reborn.iptv;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.graphics.Color;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;
import android.content.SharedPreferences;
import java.util.Locale;
import androidx.media3.common.TrackSelectionParameters;

import androidx.media3.datasource.HttpDataSource;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;

/**
 * Native full-screen player. Plays HLS (.m3u8), MPEG-TS (.ts), MKV, MP4 etc.
 * Dolby audio is passed through to the TV/soundbar when the device supports it.
 */
public class PlayerActivity extends Activity {

    public static final String EXTRA_URL = "url";
    public static final String EXTRA_LIST = "channels";   // JSON [{name,url},...] for channel up/down
    public static final String EXTRA_INDEX = "index";

    private org.json.JSONArray channels;
    private int chIndex = -1;
    private TextView banner;
    private View errorView;

    private ExoPlayer player;
    private PlayerView view;
    private String url;
    private int retries = 0;

    /** Pause for live TV (null for films/series or if the provider won't allow it). */
    private Timeshift timeshift;
    private boolean timeshiftOff = false;
    private TextView liveTag;
    private final java.util.concurrent.atomic.AtomicLong bytesIn = new java.util.concurrent.atomic.AtomicLong();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        url = getIntent().getStringExtra(EXTRA_URL);
        if (url == null) { finish(); return; }
        try {
            String list = getIntent().getStringExtra(EXTRA_LIST);
            if (list != null) channels = new org.json.JSONArray(list);
            chIndex = getIntent().getIntExtra(EXTRA_INDEX, -1);
        } catch (Exception e) {
            channels = null;
        }

        view = new PlayerView(this);
        view.setKeepScreenOn(true);
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        view.setControllerShowTimeoutMs(3000);
        view.setControllerAutoShow(false);
        view.setShowSubtitleButton(true);
        setContentView(view);
        // The gear on the on-screen controls opens our menu (Audio sync, Subtitles) - works on any remote
        View gear = view.findViewById(androidx.media3.ui.R.id.exo_settings);
        if (gear != null) {
            gear.setVisibility(View.VISIBLE);
            gear.setOnClickListener(v -> showPlayerMenu());
        }

        // Channel number + name banner (top-left), shown briefly after switching
        banner = new TextView(this);
        banner.setTextColor(Color.WHITE);
        banner.setTextSize(22);
        banner.setPadding(28, 16, 28, 16);
        banner.setBackgroundColor(Color.parseColor("#CC111316"));
        banner.setVisibility(View.GONE);
        android.widget.FrameLayout.LayoutParams bp = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        bp.setMargins(48, 40, 0, 0);
        ((ViewGroup) view.getParent()).addView(banner, bp);

        liveTag = new TextView(this);
        liveTag.setTextColor(Color.WHITE);
        liveTag.setTextSize(16);
        liveTag.setPadding(24, 12, 24, 12);
        android.graphics.drawable.GradientDrawable lb = new android.graphics.drawable.GradientDrawable();
        lb.setColor(Color.parseColor("#CC111316"));
        lb.setCornerRadius(20);
        liveTag.setBackground(lb);
        liveTag.setVisibility(View.GONE);
        android.widget.FrameLayout.LayoutParams lt = new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        lt.setMargins(0, 40, 48, 0);
        ((ViewGroup) view.getParent()).addView(liveTag, lt);
        hideHandler.post(liveTick);

        hideSystemUi();
        start();
        if (channels != null && chIndex >= 0) showBanner();
    }

    private void start() {
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(20000);

        // Bigger audio buffer: Bluetooth headphones crackle or drop out when the default short
        // buffer runs dry for a moment while the box is busy recording live TV.
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this) {
            @Override
            protected androidx.media3.exoplayer.audio.AudioSink buildAudioSink(android.content.Context ctx, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
                androidx.media3.exoplayer.audio.AudioSink sink = new androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(ctx)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioTrackBufferSizeProvider(new androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider.Builder()
                                .setMinPcmBufferDurationUs(500_000)
                                .setMaxPcmBufferDurationUs(1_500_000)
                                .setPcmBufferMultiplicationFactor(8)
                                .build())
                        .build();
                // Audio sync: report the audio clock a little behind (or ahead) so the picture lines up
                // with what you hear — Bluetooth headphones play sound a fraction of a second late.
                return new androidx.media3.exoplayer.audio.ForwardingAudioSink(sink) {
                    @Override
                    public long getCurrentPositionUs(boolean sourceEnded) {
                        long pos = super.getCurrentPositionUs(sourceEnded);
                        if (pos == androidx.media3.exoplayer.audio.AudioSink.CURRENT_POSITION_NOT_SET) return pos;
                        return Math.max(0, pos - syncOffsetUs);
                    }
                };
            }
        }
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER);

        player = new ExoPlayer.Builder(this, renderers)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(http))
                // Tell Android this is film/TV audio (steady Bluetooth handling, pauses for calls)
                .setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(), true)
                // Keep Wi-Fi at full power while streaming (power-saving Wi-Fi fights Bluetooth on many boxes)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        player.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        loadSync();
        applySubtitles(subsOn());
        view.setPlayer(player);

        MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(url));
        String lower = url.toLowerCase();
        if (lower.contains(".m3u8") || lower.contains("output=m3u8") || lower.contains("output=hls")) {
            item.setMimeType(MimeTypes.APPLICATION_M3U8);
        }
        boolean live = url.contains("/live/") && !timeshiftOff;
        if (live) {
            // Live: record to the box and play from the recording, so Pause really pauses
            String ts = url.contains(".m3u8") ? url.replace(".m3u8", ".ts") : url;
            java.io.File dir = getExternalCacheDir() != null ? getExternalCacheDir() : getCacheDir();
            long free = dir.getUsableSpace() - 400L * 1024 * 1024;
            long cap = Math.max(200L * 1024 * 1024, Math.min(3L * 1024 * 1024 * 1024, free));
            try {
                timeshift = new Timeshift(ts, dir, cap, bytesIn);
                timeshift.start();
                androidx.media3.extractor.DefaultExtractorsFactory ex = new androidx.media3.extractor.DefaultExtractorsFactory()
                        .setTsExtractorFlags(androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
                                | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS);
                player.setMediaSource(new androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(timeshift.factory(), ex)
                        .createMediaSource(MediaItem.fromUri("timeshift://live")));
            } catch (Exception e) {
                if (timeshift != null) timeshift.release();
                timeshift = null;
                player.setMediaItem(item.build());
            }
        } else {
            player.setMediaItem(item.build());
        }

        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                // The provider won't serve the live channel in the recordable (.ts) form: play it the old way
                if (timeshift != null && (timeshift.failed() || timeshift.written() == 0)) {
                    timeshiftOff = true;
                    stopTimeshift();
                    player.release();
                    start();
                    return;
                }
                // Live streams drop now and then – retry a few times before giving up.
                if (retries < 3) {
                    retries++;
                    if (timeshift != null) { // start the recording again
                        stopTimeshift();
                        player.release();
                        start();
                        return;
                    }
                    // Live jumps to now; films and episodes reconnect at the same spot
                    if (!isVod() || player.isCurrentMediaItemLive()) player.seekToDefaultPosition();
                    player.prepare();
                    return;
                }
                // Live channel failed as .m3u8: many providers only serve .ts – try that once.
                String alt = fallbackUrl(url);
                if (alt != null) {
                    stopTimeshift();
                    url = alt;
                    retries = 0;
                    player.release();
                    start();
                    return;
                }
                showError(error);
            }

            // Remember if subtitles were switched on/off with the on-screen CC button.
            @Override
            public void onTrackSelectionParametersChanged(TrackSelectionParameters p) {
                boolean on = !p.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT);
                if (on != subsOn()) prefs().edit().putBoolean("subs_on", on).apply();
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (isPlaying) scheduleHide();
                else view.showController();
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) retries = 0;
                if (state == Player.STATE_ENDED) {
                    if (isVod()) playerPrefs().edit().remove(posKey()).apply();
                    if (timeshift != null) { backToLive(); return; } // recording limit reached: carry on live
                    finish();
                }
            }
        });

        // Films and episodes: carry on from where you stopped
        long saved = isVod() ? playerPrefs().getLong(posKey(), 0) : 0;
        if (saved > 60000) {
            player.seekTo(saved);
            player.setPlayWhenReady(false);
            player.prepare();
            final String at = clock(saved);
            new android.app.AlertDialog.Builder(this)
                    .setTitle("Carry on watching?")
                    .setPositiveButton("Resume from " + at, (d, w) -> { if (player != null) player.play(); })
                    .setNegativeButton("Start from the beginning", (d, w) -> {
                        if (player != null) { player.seekTo(0); player.play(); }
                    })
                    .setOnCancelListener(d -> { if (player != null) player.play(); })
                    .show();
        } else {
            player.setPlayWhenReady(true);
            player.prepare();
        }
        if (isVod()) hideHandler.postDelayed(savePos, 10000);
    }

    // ---------- resume for films and episodes ----------

    private boolean isVod() {
        return url != null && !url.contains("/live/") && channels == null;
    }

    /** The same film keeps the same key, whatever the login in its link. */
    private String posKey() {
        String id = url.replaceAll("^.*/(movie|series)/[^/]+/[^/]+/", "$1/");
        return "pos:" + id;
    }

    private android.content.SharedPreferences playerPrefs() {
        return getSharedPreferences("resume", MODE_PRIVATE);
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format(java.util.Locale.UK, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(java.util.Locale.UK, "%d:%02d", s / 60, s % 60);
    }

    private void savePosition() {
        if (player == null || !isVod()) return;
        long pos = player.getCurrentPosition(), dur = player.getDuration();
        android.content.SharedPreferences.Editor e = playerPrefs().edit();
        if (dur > 0 && pos > dur * 0.95) e.remove(posKey());       // finished: next time starts at the beginning
        else if (pos > 60000) e.putLong(posKey(), pos);
        e.apply();
    }

    private final Runnable savePos = new Runnable() {
        @Override public void run() {
            savePosition();
            hideHandler.postDelayed(this, 10000);
        }
    };

    private final android.os.Handler hideHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable hideRunnable = () -> {
        if (player != null && player.isPlaying() && view != null) view.hideController();
    };

    /** Hide the on-screen controls a few seconds after the last button press while playing. */
    private void scheduleHide() {
        hideHandler.removeCallbacks(hideRunnable);
        hideHandler.postDelayed(hideRunnable, 3500);
    }

    // ---------- Audio sync (lip sync) ----------
    /** Positive = sound arrives late (Bluetooth), so the picture is held back by this much. */
    private static volatile long syncOffsetUs = 0;

    /** Separate settings for Bluetooth headphones and the TV speakers, so each only needs setting once. */
    private boolean bluetoothOut() {
        if (android.os.Build.VERSION.SDK_INT < 23) return false;
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private String syncKey() { return bluetoothOut() ? "sync_bt_ms" : "sync_tv_ms"; }

    private void loadSync() { syncOffsetUs = prefs().getInt(syncKey(), 0) * 1000L; }

    private void showAudioSync() {
        final int[] steps = {-300, -200, -150, -100, -50, 0, 50, 100, 150, 200, 250, 300, 350, 400, 500, 600, 800};
        final String[] labels = new String[steps.length];
        int cur = prefs().getInt(syncKey(), 0), sel = 5;
        for (int i = 0; i < steps.length; i++) {
            int v = steps[i];
            labels[i] = v == 0 ? "In sync (no change)" : v > 0 ? "Sound is late: hold picture back " + v + " ms" : "Sound is early: move picture on " + (-v) + " ms";
            if (v == cur) sel = i;
        }
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Audio sync" + (bluetoothOut() ? " — Bluetooth" : " — TV speakers"))
                .setSingleChoiceItems(labels, sel, (d, i) -> {
                    prefs().edit().putInt(syncKey(), steps[i]).apply();
                    syncOffsetUs = steps[i] * 1000L;
                    Toast.makeText(this, steps[i] == 0 ? "Audio sync reset" : "Audio sync " + (steps[i] > 0 ? "+" : "") + steps[i] + " ms — saved", Toast.LENGTH_SHORT).show();
                })
                .setPositiveButton("Done", null)
                .show();
    }

    private void showPlayerMenu() {
        String[] items = {"Subtitles", "Audio sync (" + prefs().getInt(syncKey(), 0) + " ms)"};
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setItems(items, (d, i) -> { if (i == 0) toggleSubtitles(); else showAudioSync(); })
                .show();
    }

    // ---------- Subtitles ----------

    private SharedPreferences prefs() {
        return getSharedPreferences("player", MODE_PRIVATE);
    }

    private boolean subsOn() {
        return prefs().getBoolean("subs_on", false);
    }

    private void applySubtitles(boolean on) {
        String lang = Locale.getDefault().getLanguage();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on)
                .setPreferredTextLanguages(lang, "en")
                .setSelectUndeterminedTextLanguage(true)
                .setIgnoredTextSelectionFlags(0)
                .build());
    }

    private void toggleSubtitles() {
        if (!player.getCurrentTracks().containsType(C.TRACK_TYPE_TEXT)) {
            Toast.makeText(this, "No subtitles available for this", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean on = !subsOn();
        prefs().edit().putBoolean("subs_on", on).apply();
        applySubtitles(on);
        Toast.makeText(this, on ? "Subtitles on" : "Subtitles off", Toast.LENGTH_SHORT).show();
    }

    /** Stays on screen with the exact reason so it can be read from the sofa. Back closes it. */
    private void showError(PlaybackException error) {
        String detail = error.getErrorCodeName();
        Throwable c = error.getCause();
        while (c != null) {
            if (c instanceof HttpDataSource.InvalidResponseCodeException) {
                int code = ((HttpDataSource.InvalidResponseCodeException) c).responseCode;
                detail = "Provider refused the stream (HTTP " + code + ")";
                break;
            }
            if (c instanceof HttpDataSource.HttpDataSourceException && c.getCause() != null) {
                detail = "Network: " + c.getCause().getClass().getSimpleName() + " " + c.getCause().getMessage();
            }
            c = c.getCause();
        }
        String host = Uri.parse(url).getHost();
        String type = url.contains(".m3u8") ? "m3u8" : url.contains(".ts") ? "ts" : "file";

        TextView t = new TextView(this);
        t.setText("Couldn't play this stream\n\n" + detail + "\n\nServer: " + host + "   Type: " + type
                + "\n\nPress Back to return");
        t.setTextColor(Color.WHITE);
        t.setTextSize(24);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundColor(Color.parseColor("#E6000000"));
        if (errorView != null) ((ViewGroup) errorView.getParent()).removeView(errorView);
        errorView = t;
        if (channels != null) t.setText(t.getText() + "\n\nUp/Down to change channel");
        ((ViewGroup) view.getParent()).addView(t, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        stopTimeshift();
        if (player != null) player.stop();
    }

    // ---------- pause for live TV ----------

    private void stopTimeshift() {
        if (timeshift != null) {
            timeshift.release();
            timeshift = null;
        }
    }

    /** Drops the recording and plays the channel live again. */
    private void backToLive() {
        stopTimeshift();
        if (player != null) player.release();
        retries = 0;
        start();
        Toast.makeText(this, "Back to live", Toast.LENGTH_SHORT).show();
    }

    /** Top-right label: "Paused" / "2:31 behind live". */
    private final Runnable liveTick = new Runnable() {
        @Override
        public void run() {
            if (liveTag != null) {
                String t = "";
                if (timeshift != null && player != null) {
                    long behind = timeshift.secondsBehind(timeshift.lastReadPos);
                    if (!player.getPlayWhenReady()) t = "❚❚  Paused · press OK or Play to carry on";
                    else if (behind > 8) t = String.format(java.util.Locale.UK, "%d:%02d behind live  ·  ▶▶ Right for live", behind / 60, behind % 60);
                }
                liveTag.setText(t);
                liveTag.setVisibility(t.isEmpty() ? View.GONE : View.VISIBLE);
            }
            hideHandler.postDelayed(this, 1000);
        }
    };

    // ---------- Channel up/down ----------

    private final Runnable hideBanner = () -> banner.setVisibility(View.GONE);

    private void showBanner() {
        try {
            org.json.JSONObject ch = channels.getJSONObject(chIndex);
            banner.setText(ch.optInt("num", chIndex + 1) + "   " + ch.optString("name", ""));
            banner.setVisibility(View.VISIBLE);
            hideHandler.removeCallbacks(hideBanner);
            hideHandler.postDelayed(hideBanner, 3000);
        } catch (Exception ignored) { }
    }

    private boolean zap(int step) {
        if (channels == null || channels.length() < 2 || chIndex < 0) return false;
        int n = channels.length();
        chIndex = ((chIndex + step) % n + n) % n;
        try {
            url = channels.getJSONObject(chIndex).getString("url");
        } catch (Exception e) {
            return false;
        }
        if (errorView != null) {
            ((ViewGroup) errorView.getParent()).removeView(errorView);
            errorView = null;
        }
        retries = 0;
        timeshiftOff = false;
        stopTimeshift();
        if (player != null) player.release();
        start();
        showBanner();
        return true;
    }

    /** Next format to try after a stream fails, or null when there's nothing left. */
    private static String fallbackUrl(String u) {
        if (u.contains("/live/") && u.contains(".m3u8")) return u.replace(".m3u8", ".ts");
        if ((u.contains("/movie/") || u.contains("/series/")) && u.matches(".*\\.m3u8(\\?.*)?$")) {
            return u.replaceAll("\\.m3u8", ".mp4");
        }
        return null;
    }

    // Long press of OK opens the player menu (for remotes with no Menu button, like Homatics)
    private boolean okHeld = false, okLong = false;

    private final Runnable okLongPress = () -> {
        if (okHeld && !okLong) { okLong = true; showPlayerMenu(); }
    };

    private boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (player != null && isOk(event.getKeyCode())) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                okHeld = true; okLong = false;
                hideHandler.removeCallbacks(okLongPress);
                hideHandler.postDelayed(okLongPress, 700);   // held 0.7 s = long press
                return true;                        // wait: short press or long press?
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (okHeld && !okLong && event.getRepeatCount() >= 8) okLongPress.run();
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                hideHandler.removeCallbacks(okLongPress);
                boolean wasShort = okHeld && !okLong;
                okHeld = false; okLong = false;
                if (!wasShort) return true;
                if (shortOk()) return true;
                // OK on the gear: our menu (Audio sync, Subtitles), not the player's own speed menu
                View f = view.findFocus();
                if (f != null && f.getId() == androidx.media3.ui.R.id.exo_settings) {
                    showPlayerMenu();
                    return true;
                }
                // Not handled here: let the focused on-screen button get a normal press
                view.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, event.getKeyCode()));
                return view.dispatchKeyEvent(event) || super.dispatchKeyEvent(event);
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && player != null) {
            scheduleHide();
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_CHANNEL_UP:
                case KeyEvent.KEYCODE_PAGE_UP:
                    if (zap(+1)) return true;
                    break;
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    if (zap(-1)) return true;
                    break;
                case KeyEvent.KEYCODE_DPAD_UP:
                    // Up = channel above in the list, like moving up the channel list
                    if ((errorView != null || !view.isControllerFullyVisible()) && zap(-1)) return true;
                    break;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if ((errorView != null || !view.isControllerFullyVisible()) && zap(+1)) return true;
                    break;
                case KeyEvent.KEYCODE_MENU:
                    showPlayerMenu();
                    return true;
                case KeyEvent.KEYCODE_CAPTIONS:
                    toggleSubtitles();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (!view.isControllerFullyVisible() && player.isCurrentMediaItemSeekable()) {
                        player.seekTo(Math.max(0, player.getCurrentPosition() - 10000));
                        view.showController();
                        return true;
                    }
                    break;
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    // Behind live after a pause: Right jumps back to live
                    if (timeshift != null && !view.isControllerFullyVisible() && timeshift.secondsBehind(timeshift.lastReadPos) > 8) {
                        backToLive();
                        return true;
                    }
                    if (event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) break;
                    if (!view.isControllerFullyVisible() && player.isCurrentMediaItemSeekable()) {
                        player.seekTo(player.getCurrentPosition() + 10000);
                        view.showController();
                        return true;
                    }
                    break;
            }
        }
        return view.dispatchKeyEvent(event) || super.dispatchKeyEvent(event);
    }

    // A quick press of OK
    private boolean shortOk() {
        scheduleHide();
        // Paused live TV: OK carries on from where you paused
        if (timeshift != null && !player.getPlayWhenReady()) {
            player.play();
            return true;
        }
        if (!view.isControllerFullyVisible()) {
            player.setPlayWhenReady(!player.getPlayWhenReady());
            view.showController();
            return true;
        }
        return false;
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onStop() {
        super.onStop();
        savePosition();
        if (player != null) player.pause();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (player != null) player.play();
        hideSystemUi();
    }

    @Override
    protected void onDestroy() {
        hideHandler.removeCallbacks(hideRunnable);
        hideHandler.removeCallbacks(hideBanner);
        hideHandler.removeCallbacks(liveTick);
        hideHandler.removeCallbacks(savePos);
        stopTimeshift();
        if (player != null) {
            if (player.getPlaybackState() != Player.STATE_ENDED) savePosition();
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }
}
