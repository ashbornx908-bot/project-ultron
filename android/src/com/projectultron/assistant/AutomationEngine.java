package com.projectultron.assistant;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.AlarmClock;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Safe Android device automation engine (Blueprint Part 4 & 5):
 * - Device telemetry (battery, storage, network, audio, model)
 * - Torch / flashlight toggle, volume & ringer control
 * - App launcher & installed app discovery
 * - Safe OS Settings shortcuts (Wi-Fi, Bluetooth, Display, Battery, Sound, Apps)
 * - Alarms, countdown timers, clipboard read/copy
 * - Safe user-confirmed Dial / SMS / Email / Maps / YouTube / Browser intents
 * - Live DuckDuckGo web search wrapped in <external_data> tags (SEC-01)
 */
public class AutomationEngine {
    private final Context ctx;
    private boolean torchOn = false;
    private String torchCameraId = null;

    public AutomationEngine(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public boolean isTorchOn() {
        return torchOn;
    }

    private String findFlashCameraId() {
        if (torchCameraId != null) return torchCameraId;
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer lens = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && lens != null && lens == CameraCharacteristics.LENS_FACING_BACK) {
                    torchCameraId = id;
                    return id;
                }
            }
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                if (Boolean.TRUE.equals(cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    torchCameraId = id;
                    return id;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public String setFlashlight(boolean enable) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String id = findFlashCameraId();
            if (cm == null || id == null) {
                return "No camera flash hardware detected on this device.";
            }
            cm.setTorchMode(id, enable);
            torchOn = enable;
            return enable ? "Flashlight turned ON, Boss." : "Flashlight turned OFF.";
        } catch (Exception e) {
            return "Could not toggle flashlight: " + e.getMessage();
        }
    }

    public String toggleFlashlight() {
        return setFlashlight(!torchOn);
    }

    public String getDeviceStatusJson() {
        try {
            JSONObject out = new JSONObject();
            // Battery
            IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent batt = ctx.registerReceiver(null, ifilter);
            if (batt != null) {
                int level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int pct = (level >= 0 && scale > 0) ? (int) ((level * 100f) / scale) : -1;
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
                int tempTenths = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                out.put("battery_percent", pct);
                out.put("charging", charging);
                out.put("battery_temp_c", tempTenths / 10.0);
            }
            // Storage
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            long availGb = stat.getAvailableBytes() / (1024L * 1024L * 1024L);
            long totalGb = stat.getTotalBytes() / (1024L * 1024L * 1024L);
            out.put("storage_free_gb", availGb);
            out.put("storage_total_gb", totalGb);

            // Network
            String netType = "offline";
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network n = cm.getActiveNetwork();
                if (n != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                    if (caps != null) {
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) netType = "Wi-Fi";
                        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) netType = "Mobile Data";
                        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) netType = "Ethernet";
                        else netType = "Connected";
                    }
                }
            }
            out.put("network", netType);

            // Audio volume
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                out.put("media_volume_pct", max > 0 ? Math.round((cur * 100f) / max) : 0);
            }
            out.put("flashlight", torchOn ? "ON" : "OFF");
            out.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            out.put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            return out.toString(2);
        } catch (Exception e) {
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    public String getBatterySummary() {
        try {
            JSONObject d = new JSONObject(getDeviceStatusJson());
            int pct = d.optInt("battery_percent", -1);
            boolean chg = d.optBoolean("charging", false);
            double temp = d.optDouble("battery_temp_c", 0);
            long free = d.optLong("storage_free_gb", 0);
            long tot = d.optLong("storage_total_gb", 0);
            String net = d.optString("network", "unknown");
            int vol = d.optInt("media_volume_pct", 0);
            return "Battery: " + pct + "% (" + (chg ? "charging" : "discharging") + ", " + temp + "°C)\n" +
                "Storage: " + free + " GB free / " + tot + " GB\n" +
                "Network: " + net + " · Volume: " + vol + "% · Torch: " + d.optString("flashlight") + "\n" +
                "Device: " + d.optString("device") + " · Android " + d.optString("android");
        } catch (Exception e) {
            return getDeviceStatusJson();
        }
    }

    public String setMediaVolumePercent(int pct) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return "AudioManager unavailable.";
        int clamped = Math.max(0, Math.min(100, pct));
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int target = Math.round((clamped / 100f) * max);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
        return "Media volume set to " + clamped + "%.";
    }

    public String adjustMediaVolume(boolean up) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return "AudioManager unavailable.";
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        );
        int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return "Media volume: " + Math.round((cur * 100f) / Math.max(1, max)) + "%.";
    }

    public String openSystemSettings(String which) {
        String action = Settings.ACTION_SETTINGS;
        String label = "Settings";
        String w = which == null ? "" : which.toLowerCase(Locale.ROOT);
        if (w.contains("wifi") || w.contains("wi-fi")) { action = Settings.ACTION_WIFI_SETTINGS; label = "Wi-Fi Settings"; }
        else if (w.contains("blue")) { action = Settings.ACTION_BLUETOOTH_SETTINGS; label = "Bluetooth Settings"; }
        else if (w.contains("disp") || w.contains("bright")) { action = Settings.ACTION_DISPLAY_SETTINGS; label = "Display Settings"; }
        else if (w.contains("batt") || w.contains("power")) { action = Settings.ACTION_BATTERY_SAVER_SETTINGS; label = "Battery Settings"; }
        else if (w.contains("sound") || w.contains("audio") || w.contains("vol")) { action = Settings.ACTION_SOUND_SETTINGS; label = "Sound Settings"; }
        else if (w.contains("loc") || w.contains("gps")) { action = Settings.ACTION_LOCATION_SOURCE_SETTINGS; label = "Location Settings"; }
        else if (w.contains("app")) { action = Settings.ACTION_APPLICATION_SETTINGS; label = "Apps Settings"; }
        else if (w.contains("air")) { action = Settings.ACTION_AIRPLANE_MODE_SETTINGS; label = "Airplane Mode Settings"; }

        Intent i = new Intent(action);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(i);
            return "Opened " + label + ".";
        } catch (Exception e) {
            return "Could not open " + label + ": " + e.getMessage();
        }
    }

    public JSONArray listLaunchableAppsJson() {
        JSONArray arr = new JSONArray();
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
        for (ResolveInfo ri : apps) {
            try {
                String label = ri.loadLabel(pm).toString();
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(ctx.getPackageName())) continue;
                arr.put(new JSONObject().put("name", label).put("package", pkg));
            } catch (Exception ignored) {}
        }
        return arr;
    }

    public String launchAppByName(String query) {
        String target = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (target.isEmpty()) return "Tell me which app to open, Boss.";
        if (target.equals("settings")) return openSystemSettings("settings");
        if (target.contains("wifi")) return openSystemSettings("wifi");
        if (target.contains("bluetooth")) return openSystemSettings("bluetooth");

        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);

        ResolveInfo best = null;
        for (ResolveInfo ri : apps) {
            String label = ri.loadLabel(pm).toString().toLowerCase(Locale.ROOT);
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            if (label.equals(target)) { best = ri; break; }
            if (best == null && (label.contains(target) || pkg.contains(target))) {
                best = ri;
            }
        }
        if (best == null) {
            return "Couldn't find an installed app matching '" + query + "'. Tap APPS in Automate tab to browse.";
        }
        try {
            Intent launch = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(launch);
                return "Opening " + best.loadLabel(pm) + ", Boss.";
            }
            return "App found but has no launchable activity.";
        } catch (Exception e) {
            return "Failed to launch app: " + e.getMessage();
        }
    }

    public String setAlarm(int hour, int minute, String label) {
        try {
            Intent i = new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, Math.max(0, Math.min(23, hour)))
                .putExtra(AlarmClock.EXTRA_MINUTES, Math.max(0, Math.min(59, minute)))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label == null || label.isEmpty() ? "Ultron Alarm" : label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return String.format(Locale.US, "Alarm request opened for %02d:%02d.", hour, minute);
        } catch (Exception e) {
            return "Could not open Alarm app: " + e.getMessage();
        }
    }

    public String setTimer(int seconds, String label) {
        try {
            Intent i = new Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, Math.max(1, seconds))
                .putExtra(AlarmClock.EXTRA_MESSAGE, label == null || label.isEmpty() ? "Ultron Timer" : label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, false);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Timer opened for " + seconds + " seconds.";
        } catch (Exception e) {
            return "Could not open Timer app: " + e.getMessage();
        }
    }

    public String openUrl(String url) {
        try {
            String fixed = url.startsWith("http") ? url : "https://" + url;
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(fixed));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Opened " + fixed;
        } catch (Exception e) {
            return "Could not open URL: " + e.getMessage();
        }
    }

    public String openDialer(String number) {
        // Safe ACTION_DIAL: user manually presses Call (Tier 3 safety)
        try {
            String clean = number.replaceAll("[^0-9+*#]", "");
            Intent i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + clean));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Opened dialer with " + clean + " (press Call to confirm).";
        } catch (Exception e) {
            return "Could not open dialer: " + e.getMessage();
        }
    }

    public String composeSms(String number, String message) {
        // Safe ACTION_SENDTO: user manually presses Send (Tier 3 safety)
        try {
            String clean = number.replaceAll("[^0-9+*#]", "");
            Intent i = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + clean));
            if (message != null && !message.isEmpty()) i.putExtra("sms_body", message);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Opened SMS draft to " + clean + " (press Send to confirm).";
        } catch (Exception e) {
            return "Could not open SMS app: " + e.getMessage();
        }
    }

    /** Open WhatsApp chat pre-filled with a message draft (user taps Send — Tier 3 safety). */
    public String composeWhatsApp(String number, String message) {
        try {
            String digits = number == null ? "" : number.replaceAll("[^0-9]", "");
            if (digits.length() == 10) digits = "91" + digits; // default India country code for bare 10-digit mobile
            if (digits.isEmpty()) return "Provide a valid phone number or contact name for WhatsApp.";
            String enc = URLEncoder.encode(message == null ? "" : message, "UTF-8");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + digits + "?text=" + enc));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Opened WhatsApp draft to +" + digits + " (tap Send to confirm).";
        } catch (Exception e) {
            return "Could not open WhatsApp: " + e.getMessage();
        }
    }

    /** Open Android Share Sheet to send text via Telegram, Email, WhatsApp, etc. */
    public String shareText(String text) {
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
            Intent chooser = Intent.createChooser(i, "Send message via...");
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(chooser);
            return "Opened share sheet to send your text.";
        } catch (Exception e) {
            return "Could not open share sheet: " + e.getMessage();
        }
    }

    /**
     * Read-only contact search by name (requires READ_CONTACTS runtime permission).
     * Returns up to 5 deduplicated matches ranked: exact -> prefix -> contains.
     */
    public JSONArray lookupContacts(String query) {
        JSONArray results = new JSONArray();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return results;

        java.util.List<JSONObject> exact = new java.util.ArrayList<>();
        java.util.List<JSONObject> prefix = new java.util.ArrayList<>();
        java.util.List<JSONObject> partial = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        String[] projection = new String[]{
            android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
            android.provider.ContactsContract.CommonDataKinds.Phone.TYPE
        };
        android.database.Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                new String[]{"%" + q + "%"},
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
            );
            if (c != null) {
                while (c.moveToNext()) {
                    String name = c.getString(0);
                    String num = c.getString(1);
                    int type = c.getInt(2);
                    if (name == null || num == null) continue;
                    String cleanNum = num.replaceAll("[^0-9+*#]", "");
                    if (cleanNum.isEmpty()) continue;
                    String key = name.toLowerCase(Locale.ROOT) + "|" + cleanNum;
                    if (!seen.add(key)) continue;

                    String typeLabel = String.valueOf(
                        android.provider.ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                            ctx.getResources(), type, "Phone"
                        )
                    );
                    JSONObject item = new JSONObject()
                        .put("name", name)
                        .put("number", num.trim())
                        .put("type", typeLabel);

                    String nLow = name.trim().toLowerCase(Locale.ROOT);
                    if (nLow.equals(q)) exact.add(item);
                    else if (nLow.startsWith(q)) prefix.add(item);
                    else partial.add(item);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }

        for (JSONObject o : exact) { if (results.length() < 5) results.put(o); }
        for (JSONObject o : prefix) { if (results.length() < 5) results.put(o); }
        for (JSONObject o : partial) { if (results.length() < 5) results.put(o); }
        return results;
    }

    public String openMapsNavigation(String destination) {
        try {
            String q = URLEncoder.encode(destination, "UTF-8");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + q));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Opening Maps for: " + destination;
        } catch (Exception e) {
            return openUrl("https://www.google.com/maps/search/?api=1&query=" + destination);
        }
    }

    public String openYouTubeSearch(String query) {
        try {
            String q = URLEncoder.encode(query, "UTF-8");
            return openUrl("https://www.youtube.com/results?search_query=" + q);
        } catch (Exception e) {
            return "Could not search YouTube: " + e.getMessage();
        }
    }

    public String playYouTubeVideoId(String videoId) {
        String id = videoId == null ? "" : videoId.trim().replaceAll("[^a-zA-Z0-9_-]", "");
        if (id.isEmpty()) return "Invalid YouTube video ID.";
        return openUrl("https://www.youtube.com/watch?v=" + id);
    }

    public String playYouTubeMusicSearch(String query) {
        try {
            String q = URLEncoder.encode(query, "UTF-8");
            return openUrl("https://music.youtube.com/search?q=" + q);
        } catch (Exception e) {
            return "Could not open YouTube Music: " + e.getMessage();
        }
    }

    public String playSpotifySearch(String query) {
        try {
            String encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + encoded));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Opening Spotify search for: " + query;
        } catch (Exception appMissing) {
            try {
                String q = URLEncoder.encode(query, "UTF-8");
                return openUrl("https://open.spotify.com/search/" + q);
            } catch (Exception e) {
                return "Could not open Spotify: " + e.getMessage();
            }
        }
    }

    /**
     * Search phone storage via MediaStore (Audio or Video) by partial name and launch default player.
     * Returns null when no local file matches so caller can fall back to Spotify / YouTube.
     */
    public String findAndPlayLocalMedia(String query, String mode) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return null;
        boolean searchVideo = "video".equalsIgnoreCase(mode);
        boolean searchAudio = "music".equalsIgnoreCase(mode) || "audio".equalsIgnoreCase(mode);

        if (searchAudio || (!searchVideo && !searchAudio)) {
            String hit = queryAndPlayMediaStore(
                android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                android.provider.MediaStore.Audio.Media._ID,
                android.provider.MediaStore.Audio.Media.DISPLAY_NAME,
                android.provider.MediaStore.Audio.Media.TITLE,
                "audio/*",
                q
            );
            if (hit != null) return hit;
        }
        if (searchVideo || (!searchVideo && !searchAudio)) {
            String hit = queryAndPlayMediaStore(
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                android.provider.MediaStore.Video.Media._ID,
                android.provider.MediaStore.Video.Media.DISPLAY_NAME,
                android.provider.MediaStore.Video.Media.TITLE,
                "video/*",
                q
            );
            if (hit != null) return hit;
        }
        return null;
    }

    private String queryAndPlayMediaStore(Uri collection, String idCol, String nameCol, String titleCol, String mimeFallback, String qLow) {
        android.database.Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                collection,
                new String[]{idCol, nameCol, titleCol},
                null,
                null,
                nameCol + " ASC"
            );
            if (c == null) return null;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String name = c.getString(1) == null ? "" : c.getString(1);
                String title = c.getString(2) == null ? "" : c.getString(2);
                if (name.toLowerCase(Locale.ROOT).contains(qLow) || title.toLowerCase(Locale.ROOT).contains(qLow)) {
                    Uri itemUri = android.content.ContentUris.withAppendedId(collection, id);
                    Intent view = new Intent(Intent.ACTION_VIEW);
                    view.setDataAndType(itemUri, mimeFallback);
                    view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    ctx.startActivity(view);
                    String label = title.isEmpty() ? name : title;
                    return "Playing local file: " + label;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    /** Send system media transport keys (play, pause, toggle, next, previous, stop) without root/Accessibility. */
    public String sendMediaKey(String action) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return "AudioManager unavailable.";
        String a = action == null ? "toggle" : action.trim().toLowerCase(Locale.ROOT);
        int keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        String label = "Play/Pause";
        if (a.contains("next")) { keyCode = android.view.KeyEvent.KEYCODE_MEDIA_NEXT; label = "Next track"; }
        else if (a.contains("prev")) { keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS; label = "Previous track"; }
        else if (a.contains("stop")) { keyCode = android.view.KeyEvent.KEYCODE_MEDIA_STOP; label = "Stopped media"; }
        else if (a.equals("pause")) { keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PAUSE; label = "Paused media"; }
        else if (a.equals("play") || a.equals("resume")) { keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PLAY; label = "Resumed media"; }

        long now = android.os.SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0));
        return "Media: " + label + ".";
    }

    /** Toggle Android Do Not Disturb (requires Notification Policy Access granted once by user). */
    public String setDoNotDisturb(boolean enable) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return "NotificationManager unavailable.";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !nm.isNotificationPolicyAccessGranted()) {
                Intent i = new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return "Grant Do Not Disturb access to Project Ultron, then try again.";
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.setInterruptionFilter(enable
                    ? android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    : android.app.NotificationManager.INTERRUPTION_FILTER_ALL);
            }
            return enable ? "Do Not Disturb ON." : "Do Not Disturb OFF.";
        } catch (Exception e) {
            return "DND error: " + e.getMessage();
        }
    }

    /** Set screen brightness percentage (0-100; opens WRITE_SETTINGS grant screen if needed). */
    public String setScreenBrightnessPercent(int pct) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(ctx)) {
                Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
                return "Grant 'Modify system settings' permission to adjust brightness.";
            }
            int clamped = Math.max(5, Math.min(100, pct));
            int val = Math.round((clamped / 100f) * 255f);
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, val);
            return "Screen brightness set to " + clamped + "%.";
        } catch (Exception e) {
            return "Brightness error: " + e.getMessage();
        }
    }

    public String openBatteryUnrestrictedSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return "Set Project Ultron to 'Unrestricted' so Android never kills background alerts.";
        } catch (Exception e) {
            return openSystemSettings("battery");
        }
    }

    public String copyToClipboard(String text) {
        ClipboardManager cb = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb == null) return "Clipboard unavailable.";
        cb.setPrimaryClip(ClipData.newPlainText("Ultron", text));
        return "Copied to clipboard.";
    }

    public String readClipboardSafe() {
        ClipboardManager cb = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb == null || !cb.hasPrimaryClip() || cb.getPrimaryClip() == null) return "Clipboard is empty.";
        CharSequence cs = cb.getPrimaryClip().getItemAt(0).coerceToText(ctx);
        String text = cs == null ? "" : cs.toString();
        if (SafetyGate.containsSecret(text)) {
            return "Clipboard appears to contain a secret/API key — redacted for safety (SEC-02).";
        }
        return text;
    }

    /** Live web search via DuckDuckGo Instant Answer API, wrapped in <external_data> tags (SEC-01). */
    public String webSearchWrapped(String query) {
        try {
            String q = URLEncoder.encode(query, "UTF-8");
            String urlStr = "https://api.duckduckgo.com/?q=" + q + "&format=json&no_html=1&skip_disambig=1";
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "ProjectUltronAndroid/2.0");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);

            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();

            JSONObject data = new JSONObject(sb.toString());
            StringBuilder results = new StringBuilder();
            int count = 0;
            String abs = data.optString("AbstractText", "").trim();
            if (!abs.isEmpty()) {
                results.append("[1] (").append(data.optString("AbstractSource", "Web")).append(") ")
                    .append(abs).append("\n");
                count++;
            }
            JSONArray related = data.optJSONArray("RelatedTopics");
            if (related != null) {
                for (int i = 0; i < related.length() && count < 5; i++) {
                    JSONObject t = related.optJSONObject(i);
                    if (t != null && t.has("Text")) {
                        results.append("[").append(count + 1).append("] ").append(t.optString("Text")).append("\n");
                        count++;
                    }
                }
            }
            if (count == 0) {
                return "No instant snippets returned for '" + query + "'. Opening browser search fallback is available.";
            }
            return SafetyGate.wrapUntrustedData(results.toString().trim(), "web_search");
        } catch (Exception e) {
            return "Web search offline or failed: " + SafetyGate.redactSecrets(e.getMessage());
        }
    }
}
