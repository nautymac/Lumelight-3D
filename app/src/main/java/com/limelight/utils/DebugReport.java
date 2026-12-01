package com.limelight.utils;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.preference.PreferenceManager;

import com.limelight.BuildConfig;
import com.limelight.R;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * One button that answers "it doesn't work" with something to read.
 *
 * Nobody testing a 3D build has adb to hand, and the part that goes wrong on these panels --
 * whether CNSDK came up, whether the head tracking service gave up its camera, what the
 * panel reported about itself -- is written to the log and nowhere else. So this collects
 * the app's own log together with what the device is, what the build is and what the panel's
 * system apps are, and hands it over: either as a GitHub issue filled in ready to submit, or
 * as a file to send through anything else.
 *
 * An app may read its own log without any permission (logd only hands back the calling uid's
 * entries), so no adb and nothing privileged is involved. A crash is the one thing the log
 * cannot be asked for after the fact, so {@link #installCrashHandler} writes the stack trace
 * to a file first and the next launch offers to send it.
 */
public final class DebugReport {

    private static final String TAG = "DebugReport";

    /** Where the issue goes. The repository the 3D builds are released from. */
    private static final String REPO = "nautymac/Lumelight-3D";

    private static final String CRASH_FILE = "last-crash.txt";

    /**
     * Log tags worth lifting to the top of the report. Everything is included further down,
     * but a GitHub issue body has to fit in a URL, and these are the lines that say whether
     * the panel came up.
     */
    private static final String[] INTERESTING = {
            "PanelDriver", "LumePad1View", "Stereo3DRenderer", "GlassSbsRenderer", "GlassLens",
            "StreamContainer", "LeiaSDK", "leia", "Leia", "CNSDK", "cnsdk", "MediaCodec",
            "AndroidRuntime", "Game", "limelight", "Limelight", "MoonBridge", "SurfaceView",
    };

    /** Settings keys that say something about the viewer rather than the problem. */
    private static final String SKIP_PREFS =
            "(?i).*(address|hostname|host_|uuid|mac|serial|token|password|cookie|email|account|pin).*";

    /**
     * Tags asked of logcat directly, so that the lines which say whether the panel came up
     * are not lost. The sieve below works on the tail of the whole log, and a streaming app
     * fills that in well under a minute: the first report back from a Lume Pad 2 panel
     * carried fifty seconds and not one line of the panel's startup. Asked for by tag, the
     * same lines survive for as long as the buffer holds them. No --pid here on purpose --
     * Leia's own services log the other half of this story.
     */
    private static final String[] PANEL_TAGS = {
            "PanelDriver", "GlassPanel", "LumePad1View", "LeiaSDK", "LeiaSDKJNI",
            "LeiaMediaSDK", "LeiaDisplayManager", "leia", "Leia", "leiaSDK", "CNSDK",
            "Core", "Core-Loader", "serv", "HTS-Client", "HTS-Server",
    };

    private static final int PANEL_CHARS = 12000;
    private static final int FILTERED_CHARS = 24000;
    private static final int FULL_CHARS = 150000;
    /** A GitHub issue arrives as a query string, and a very long URL is simply refused. */
    private static final int URL_BUDGET = 6000;

    /** onResume runs again every time the dialog is answered, so the offer is made once. */
    private static boolean crashPrompted;

    private DebugReport() {
    }

    // ---------------------------------------------------------------- crashes

    /** Call once from the Application. Keeps whatever handler is already there. */
    public static void installCrashHandler(Context context) {
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    StringWriter trace = new StringWriter();
                    error.printStackTrace(new PrintWriter(trace));
                    StringBuilder text = new StringBuilder();
                    text.append(now()).append('\n');
                    text.append("thread: ").append(thread.getName()).append('\n');
                    text.append("build: ").append(BuildConfig.APPLICATION_ID)
                            .append(' ').append(BuildConfig.VERSION_NAME)
                            .append(" (").append(BuildConfig.FLAVOR).append(")\n\n");
                    text.append(trace);
                    writeText(new File(app.getFilesDir(), CRASH_FILE), text.toString());
                } catch (Throwable ignored) {
                    // Nothing useful can be done while the process is going down.
                }
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                }
            }
        });
    }

    public static boolean hasPendingCrash(Context context) {
        return new File(context.getFilesDir(), CRASH_FILE).exists();
    }

    public static void clearPendingCrash(Context context) {
        //noinspection ResultOfMethodCallIgnored
        new File(context.getFilesDir(), CRASH_FILE).delete();
    }

    /** Offered once at launch after the app went down on its own. */
    public static void promptAfterCrash(final Activity activity) {
        if (crashPrompted || !hasPendingCrash(activity)) {
            return;
        }
        crashPrompted = true;
        new AlertDialog.Builder(activity)
                .setTitle(R.string.debug_report_crash_title)
                .setMessage(R.string.debug_report_crash_message)
                .setPositiveButton(R.string.debug_report_crash_send, (dialog, which) -> send(activity))
                .setNegativeButton(R.string.debug_report_crash_dismiss,
                        (dialog, which) -> clearPendingCrash(activity))
                .setCancelable(false)
                .show();
    }

    // ---------------------------------------------------------------- the button

    /**
     * Collects off the main thread (reading the log takes a moment), then asks where it
     * should go.
     */
    public static void send(final Activity activity) {
        final Context app = activity.getApplicationContext();
        Toast.makeText(activity, R.string.debug_report_collecting, Toast.LENGTH_SHORT).show();

        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String report;
            File file = null;
            String downloadName = null;
            try {
                report = collect(app);
                String name = "lumelight-debug-"
                        + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date())
                        + ".txt";
                File dir = new File(app.getCacheDir(), "reports");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                file = new File(dir, name);
                writeText(file, report);
                downloadName = copyToDownloads(app, name, report);
            } catch (Throwable error) {
                Log.e(TAG, "Could not build the report", error);
                report = null;
            }

            final String finalReport = report;
            final File finalFile = file;
            final String finalDownload = downloadName;
            main.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (finalReport == null) {
                    Toast.makeText(activity, R.string.debug_report_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                clearPendingCrash(activity);
                offer(activity, finalReport, finalFile, finalDownload);
            });
        }, "debug-report").start();
    }

    private static void offer(final Activity activity, final String report, final File file,
                              String downloadName) {
        String where = downloadName != null
                ? Environment.DIRECTORY_DOWNLOADS + "/" + downloadName
                : activity.getString(R.string.debug_report_saved_in_app);

        AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.debug_report_dialog_title)
                .setMessage(activity.getString(R.string.debug_report_dialog_message, where))
                .setPositiveButton(R.string.debug_report_github,
                        (d, which) -> openIssue(activity, report));
        if (BuildConfig.REPORT_EMAIL.isEmpty()) {
            dialog.setNeutralButton(R.string.debug_report_share,
                    (d, which) -> shareFile(activity, file));
            dialog.setNegativeButton(R.string.debug_report_close, null);
        } else {
            dialog.setNeutralButton(R.string.debug_report_mail,
                    (d, which) -> sendMail(activity, file, report));
            dialog.setNegativeButton(R.string.debug_report_share,
                    (d, which) -> shareFile(activity, file));
        }
        dialog.show();
    }

    /**
     * Straight to the address this build was given, which is not in the repository (see
     * app/build.gradle). Nothing is sent by this app: the device's own mail app sends it from
     * the tester's own account, so no server of ours is involved -- and a device with no mail
     * account set up has nothing to open, which is what the other two paths are for.
     */
    private static void sendMail(Activity activity, File file, String report) {
        Intent mail = new Intent(Intent.ACTION_SEND);
        mail.putExtra(Intent.EXTRA_EMAIL, new String[]{BuildConfig.REPORT_EMAIL});
        mail.putExtra(Intent.EXTRA_SUBJECT, issueTitle());
        mail.putExtra(Intent.EXTRA_TEXT, mailBody(report));
        if (file != null && file.exists()) {
            try {
                Uri uri = FileProvider.getUriForFile(activity,
                        activity.getPackageName() + ".fileprovider", file);
                mail.putExtra(Intent.EXTRA_STREAM, uri);
                mail.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable error) {
                // The body still carries what the device and the build are.
                Log.w(TAG, "Could not attach the report", error);
            }
        }

        // message/rfc822 keeps the chooser to mail apps. Not every device has one that
        // claims it, so plain text is the second try.
        String[] types = {"message/rfc822", "text/plain"};
        for (String type : types) {
            mail.setType(type);
            try {
                activity.startActivity(Intent.createChooser(mail,
                        activity.getString(R.string.debug_report_mail)));
                return;
            } catch (android.content.ActivityNotFoundException error) {
                // Try the next one.
            }
        }
        Toast.makeText(activity, R.string.debug_report_no_mail, Toast.LENGTH_LONG).show();
    }

    /** What the mail says before the attachment: the ask, then the head of the report. */
    private static String mailBody(String report) {
        return "무엇을 하면 그렇게 되는지 한두 줄 적어 주세요."
                + "\nA line or two about what happens, please.\n\n\n"
                + "----\n"
                + cut(report, "-- 3D log --");
    }

    private static void openIssue(Activity activity, String report) {
        // The body travels in the URL, so only the head of the report and the lines that
        // matter most go in it. The whole thing goes on the clipboard and into the file, and
        // the body asks for that file to be attached.
        String url = issueUrl(report);
        copyToClipboard(activity, report);
        try {
            Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            browser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(browser);
            Toast.makeText(activity, R.string.debug_report_after_github, Toast.LENGTH_LONG).show();
        } catch (android.content.ActivityNotFoundException error) {
            Toast.makeText(activity, R.string.debug_report_no_browser, Toast.LENGTH_LONG).show();
        }
    }

    private static void shareFile(Activity activity, File file) {
        if (file == null || !file.exists()) {
            Toast.makeText(activity, R.string.debug_report_failed, Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".fileprovider", file);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, issueTitle());
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(send,
                    activity.getString(R.string.debug_report_share)));
        } catch (Throwable error) {
            Log.e(TAG, "Could not share the report", error);
            Toast.makeText(activity, R.string.debug_report_failed, Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- the report

    /** The whole report, as it goes into the file. */
    public static String collect(Context context) {
        StringBuilder out = new StringBuilder(64 * 1024);
        out.append("== Lumelight 3D debug report ==\n");
        out.append("when     : ").append(now()).append('\n');
        out.append("package  : ").append(BuildConfig.APPLICATION_ID).append('\n');
        out.append("version  : ").append(BuildConfig.VERSION_NAME)
                .append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
        out.append("build    : ").append(BuildConfig.FLAVOR)
                .append(' ').append(BuildConfig.BUILD_TYPE)
                .append("  LEIA_BUILD=").append(BuildConfig.LEIA_BUILD)
                .append("  FORCE_MAX_BRIGHTNESS=").append(BuildConfig.FORCE_MAX_BRIGHTNESS)
                .append('\n');
        out.append("device   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("  (").append(Build.DEVICE).append('/').append(Build.PRODUCT).append(")\n");
        out.append("android  : ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        out.append("build id : ").append(Build.FINGERPRINT).append('\n');
        out.append("abis     : ").append(join(Build.SUPPORTED_ABIS)).append('\n');
        out.append("locale   : ").append(Locale.getDefault()).append('\n');
        out.append("connector: ").append(connector(context)).append('\n');
        out.append(display(context));
        out.append('\n');

        out.append("-- panel driver --\n").append(PanelDriver.status()).append('\n');
        out.append("-- panel system apps --\n").append(panelApps(context)).append('\n');
        out.append("-- permissions --\n").append(permissions(context)).append('\n');
        out.append("-- settings --\n").append(settings(context)).append('\n');

        String crash = readText(new File(context.getFilesDir(), CRASH_FILE));
        if (crash != null) {
            out.append("-- last crash --\n").append(crash).append("\n\n");
        }

        String logcat = readLogcat();
        out.append("-- 3D log --\n").append(panelLog())
                .append(tail(filter(logcat), FILTERED_CHARS)).append("\n\n");
        out.append("-- full log --\n").append(tail(logcat, FULL_CHARS)).append('\n');
        return out.toString();
    }

    private static String display(Context context) {
        StringBuilder out = new StringBuilder();
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            Display display = wm != null ? wm.getDefaultDisplay() : null;
            if (display == null) {
                return "display  : (unknown)\n";
            }
            DisplayMetrics real = new DisplayMetrics();
            display.getRealMetrics(real);
            out.append("display  : ").append(real.widthPixels).append('x').append(real.heightPixels)
                    .append(" @ ").append(String.format(Locale.US, "%.2f", display.getRefreshRate()))
                    .append("Hz  density ").append(real.density)
                    .append("  rotation ").append(display.getRotation()).append('\n');
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Display.Mode[] modes = display.getSupportedModes();
                out.append("modes    : ");
                for (Display.Mode mode : modes) {
                    out.append(mode.getPhysicalWidth()).append('x').append(mode.getPhysicalHeight())
                            .append('@').append(Math.round(mode.getRefreshRate())).append(' ');
                }
                out.append('\n');
            }
        } catch (Throwable error) {
            out.append("display  : (").append(error).append(")\n");
        }
        return out.toString();
    }

    /**
     * The three packages the panel's 3D depends on. Their presence and version is the first
     * thing to check when a build that works on one device does nothing on another.
     */
    private static String panelApps(Context context) {
        String[] packages = {
                "com.leia.headtrackingservice",
                "com.leialoft.display.config",
                "com.leiainc.media.service",
        };
        StringBuilder out = new StringBuilder();
        for (String name : packages) {
            out.append("  ").append(name).append(" : ");
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(name, 0);
                out.append(info.versionName).append(" (").append(info.versionCode).append(')');
                if (info.applicationInfo != null) {
                    out.append(info.applicationInfo.enabled ? " enabled" : " DISABLED");
                }
            } catch (Throwable error) {
                out.append("not found");
            }
            out.append('\n');
        }
        try {
            String[] shared = context.getPackageManager().getSystemSharedLibraryNames();
            if (shared != null) {
                StringBuilder leia = new StringBuilder();
                for (String name : shared) {
                    if (name != null && name.toLowerCase(Locale.US).contains("leia")) {
                        leia.append(name).append(' ');
                    }
                }
                out.append("  shared libraries : ")
                        .append(leia.length() == 0 ? "(none named leia)" : leia.toString())
                        .append('\n');
            }
        } catch (Throwable ignored) {
            // Not worth a line of its own.
        }
        return out.toString();
    }

    private static String settings(Context context) {
        StringBuilder out = new StringBuilder();
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            Map<String, ?> all = new TreeMap<>(prefs.getAll());
            for (Map.Entry<String, ?> entry : all.entrySet()) {
                if (entry.getKey().matches(SKIP_PREFS)) {
                    continue;
                }
                out.append("  ").append(entry.getKey()).append(" = ").append(entry.getValue())
                        .append('\n');
            }
        } catch (Throwable error) {
            out.append("  (").append(error).append(")\n");
        }
        return out.toString();
    }

    /**
     * The CNSDK connector built into this APK, which is not the version of anything on the
     * device. The 0.8 and 0.10 connectors are a loader and little else: the core itself is
     * taken from the device's own com.leialoft.display.config, so this number is only any
     * use next to that app's version above. The 0.6 connector carries its own core and does
     * not care what the device has.
     */
    private static String connector(Context context) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                context.getAssets().open("cnsdk.version"), StandardCharsets.UTF_8))) {
            String version = reader.readLine();
            return version == null || version.trim().isEmpty() ? "(unnamed)" : version.trim();
        } catch (Throwable t) {
            return "none in this build";
        }
    }

    /**
     * What this app has been granted. The camera is the one that matters here: face tracking
     * is a camera client, and a panel whose tracker cannot open the camera can stay flat
     * without a word on screen.
     */
    private static String permissions(Context context) {
        StringBuilder out = new StringBuilder();
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(
                    context.getPackageName(), android.content.pm.PackageManager.GET_PERMISSIONS);
            String[] names = info.requestedPermissions;
            int[] flags = info.requestedPermissionsFlags;
            if (names != null) {
                for (int i = 0; i < names.length; i++) {
                    boolean granted = flags != null && i < flags.length
                            && (flags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
                    out.append("  ").append(granted ? "yes " : "NO  ")
                            .append(names[i].replace("android.permission.", ""))
                            .append('\n');
                }
            }
            if (Build.VERSION.SDK_INT >= 23) {
                out.append("  ").append(android.provider.Settings.System.canWrite(context)
                        ? "yes " : "NO  ").append("WRITE_SETTINGS (brightness, special)\n");
            }
        } catch (Throwable t) {
            out.append("  (could not be read: ").append(t).append(")\n");
        }
        return out.length() == 0 ? "  (none)\n" : out.toString();
    }

    /** Panel lines asked of logcat by tag: see {@link #PANEL_TAGS}. */
    private static String panelLog() {
        List<String> command = new ArrayList<>();
        command.add("logcat");
        command.add("-d");
        command.add("-v");
        command.add("time");
        for (String tag : PANEL_TAGS) {
            command.add(tag + ":V");
        }
        command.add("*:S");
        String out = exec(command.toArray(new String[0]));
        if (out == null || out.trim().isEmpty()) {
            return "(nothing under the panel's own log tags)\n\n";
        }
        return "(panel tags, as far back as the log goes)\n" + tail(out, PANEL_CHARS) + "\n";
    }

    private static String readLogcat() {
        String out = exec("logcat", "-d", "-v", "time", "--pid=" + android.os.Process.myPid());
        if (out == null || out.trim().isEmpty()) {
            // --pid is newer than the oldest device this app runs on, and some ROMs refuse
            // it. Without it logd still hands back only this app's own entries.
            out = exec("logcat", "-d", "-v", "time");
        }
        if (out == null || out.trim().isEmpty()) {
            return "(the log could not be read on this device -- adb logcat is the way in)";
        }
        return out;
    }

    private static String exec(String... command) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder(64 * 1024);
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                    if (out.length() > 4 * FULL_CHARS) {
                        // Keep the tail: trim the front and carry on reading.
                        out.delete(0, out.length() - 2 * FULL_CHARS);
                    }
                }
            }
            return out.toString();
        } catch (Throwable error) {
            Log.w(TAG, "Could not run " + command[0], error);
            return null;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /** Only the lines whose tag is one of {@link #INTERESTING}. */
    private static String filter(String logcat) {
        StringBuilder out = new StringBuilder();
        for (String line : logcat.split("\n")) {
            for (String tag : INTERESTING) {
                if (line.contains(tag)) {
                    out.append(line).append('\n');
                    break;
                }
            }
        }
        return out.length() == 0 ? "(nothing from the 3D path in the log)" : out.toString();
    }

    // ---------------------------------------------------------------- GitHub

    private static String issueTitle() {
        return "[report] " + Build.MANUFACTURER + " " + Build.MODEL
                + " / " + BuildConfig.FLAVOR + " " + BuildConfig.VERSION_NAME;
    }

    /**
     * A new-issue URL with the report already in it. GitHub refuses a very long URL, so the
     * body carries the head of the report and as much of the 3D log as fits, and asks for
     * the file.
     */
    static String issueUrl(String report) {
        String base = "https://github.com/" + REPO + "/issues/new"
                + "?labels=report&title=" + Uri.encode(issueTitle()) + "&body=";
        int room = URL_BUDGET - base.length();

        // What the device and the build are comes first and is never dropped; it is the log
        // that is long, and its oldest lines are the ones worth losing.
        String head = cut(report, "-- 3D log --");
        String log = section(report, "-- 3D log --", "-- full log --");

        String body = body(head, log);
        while (Uri.encode(body).length() > room && log.length() > 400) {
            log = "(earlier lines cut)\n" + log.substring(log.length() / 3);
            body = body(head, log);
        }
        while (Uri.encode(body).length() > room && head.length() > 900) {
            // Only a settings dump of unusual length gets this far.
            head = head.substring(0, head.length() * 3 / 4) + "\n(cut)\n";
            body = body(head, log);
        }
        return base + Uri.encode(body);
    }

    private static String body(String head, String log) {
        return "### 무엇을 하면 그렇게 되나요 / What happens\n"
                + "<!-- 한두 줄로 적어 주세요 / a line or two is plenty -->\n\n\n"
                + "### 전체 로그 / Full log\n"
                + "아래 자동 수집분은 잘려 있습니다. 기기 Download 폴더의 "
                + "`lumelight-debug-*.txt` 파일을 이 글에 첨부해 주세요.\n"
                + "The text below is cut short -- please attach the "
                + "`lumelight-debug-*.txt` file from the device's Download folder.\n\n"
                + "### 자동 수집 / Collected automatically\n"
                + "```\n" + head + "\n" + log + "\n```\n";
    }

    private static String cut(String text, String marker) {
        int at = text.indexOf(marker);
        return at < 0 ? text : text.substring(0, at);
    }

    private static String section(String text, String from, String to) {
        int start = text.indexOf(from);
        if (start < 0) {
            return "";
        }
        int end = text.indexOf(to, start);
        return end < 0 ? text.substring(start) : text.substring(start, end);
    }

    private static void copyToClipboard(Context context, String report) {
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(issueTitle(), report));
            }
        } catch (Throwable ignored) {
            // The file and the issue body are the paths that matter.
        }
    }

    // ---------------------------------------------------------------- files

    /** @return the file name under Download, or null when it could not be put there. */
    private static String copyToDownloads(Context context, String name, String report) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Writing there needs a storage permission on older Android, and this app has no
            // other reason to ask for one.
            return null;
        }
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri target = context.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                return null;
            }
            try (OutputStream stream = context.getContentResolver().openOutputStream(target)) {
                if (stream == null) {
                    return null;
                }
                stream.write(report.getBytes(StandardCharsets.UTF_8));
            }
            return name;
        } catch (Throwable error) {
            Log.w(TAG, "Could not write to Download", error);
            return null;
        }
    }

    private static void writeText(File file, String text) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readText(File file) {
        if (!file.exists()) {
            return null;
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                out.append(line).append('\n');
            }
            return out.toString();
        } catch (Throwable error) {
            return null;
        }
    }

    // ---------------------------------------------------------------- odds and ends

    private static String tail(String text, int max) {
        return text.length() <= max ? text
                : "(earlier lines cut)\n" + text.substring(text.length() - max);
    }

    private static String join(String[] parts) {
        if (parts == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            out.append(part).append(' ');
        }
        return out.toString().trim();
    }

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date());
    }
}
