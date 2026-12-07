package com.limelight.utils;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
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
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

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

    /**
     * The panel's 3D is built on these, most important first. The nubia unit answers to the
     * same model name as a Lume Pad 2 and carries a different generation of them, which is
     * why the versions alone were not enough: a connector has to be built against what is
     * actually on the device, so the report brings the stack itself back.
     */
    private static final String[] PANEL_PACKAGES = {
            "com.leialoft.display.config",
            "com.leia.headtrackingservice",
            "com.leiainc.media.service",
    };

    /** Where a file of the panel's may sit outside any app. */
    private static final String[] SYSTEM_DIRS = {
            "/system/framework", "/system/etc/permissions", "/system/etc/sysconfig",
            "/system/etc", "/system/lib64", "/system/lib", "/system/vendor/lib64",
            "/vendor/lib64", "/vendor/lib", "/vendor/etc", "/vendor/etc/permissions",
            "/odm/etc", "/odm/etc/permissions", "/odm/lib64",
            "/product/etc/permissions", "/system_ext/etc/permissions",
            "/data/local/tmp", "/sdcard", "/sdcard/Android/data",
    };

    /**
     * The inventory stops here whatever is left, so nobody is left waiting on a black
     * screen. Hashing stops at half of it; the listing and the gathering at all of it.
     */
    private static final long HARVEST_BUDGET_MS = 60000L;
    /** And the bundle never grows past what a tablet can send. */
    private static final long HARVEST_BYTES = 200L * 1024 * 1024;
    /** A hash of something bigger than this is not worth the wait. */
    private static final long HASH_LIMIT = 96L * 1024 * 1024;
    /** Entries listed per app, and property lines, before the listing is cut short. */
    private static final int ENTRY_LINES = 400;
    /** How many of the files left out are named, so it is clear what is missing. */
    private static final int DROPPED_NAMES = 25;
    private static final int PROP_LINES = 120;

    /** While one report is being built: when the inventory and the hashing must be done. */
    private static long inventoryDeadline;
    private static long hashDeadline;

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
            File bundle = null;
            String downloadName = null;
            String bundleName = null;
            try {
                String when = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new Date());
                Harvest harvest = new Harvest();
                harvest.zipName = "lumelight-leia-" + when + ".zip";
                report = collect(app, harvest);
                // The zip carries the report too, and the report ends with what the zip holds.
                report += writeHarvest(app, harvest, report);
                bundle = harvest.zip;
                String name = "lumelight-debug-" + when + ".txt";
                File dir = new File(app.getCacheDir(), "reports");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                file = new File(dir, name);
                writeText(file, report);
                downloadName = copyToDownloads(app, name, report);
                if (bundle != null) {
                    bundleName = copyFileToDownloads(app, harvest.zipName, bundle);
                }
            } catch (Throwable error) {
                Log.e(TAG, "Could not build the report", error);
                report = null;
            }

            final String finalReport = report;
            final File finalFile = file;
            final File finalBundle = bundle;
            final String finalDownload = downloadName;
            final String finalBundleName = bundleName;
            main.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (finalReport == null) {
                    Toast.makeText(activity, R.string.debug_report_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                clearPendingCrash(activity);
                offer(activity, finalReport, finalFile, finalBundle, finalDownload,
                        finalBundleName);
            });
        }, "debug-report").start();
    }

    private static void offer(final Activity activity, final String report, final File file,
                              final File bundle, String downloadName, String bundleName) {
        String where = downloadName != null
                ? Environment.DIRECTORY_DOWNLOADS + "/" + downloadName
                : activity.getString(R.string.debug_report_saved_in_app);
        if (bundleName != null) {
            where = where + "\n" + Environment.DIRECTORY_DOWNLOADS + "/" + bundleName;
        }

        AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.debug_report_dialog_title)
                .setMessage(activity.getString(R.string.debug_report_dialog_message, where))
                .setPositiveButton(R.string.debug_report_github,
                        (d, which) -> openIssue(activity, report));
        if (BuildConfig.REPORT_EMAIL.isEmpty()) {
            dialog.setNeutralButton(R.string.debug_report_share,
                    (d, which) -> shareFile(activity, file, bundle));
            dialog.setNegativeButton(R.string.debug_report_close, null);
        } else {
            dialog.setNeutralButton(R.string.debug_report_mail,
                    (d, which) -> sendMail(activity, file, bundle, report));
            dialog.setNegativeButton(R.string.debug_report_share,
                    (d, which) -> shareFile(activity, file, bundle));
        }
        dialog.show();
    }

    /**
     * Straight to the address this build was given, which is not in the repository (see
     * app/build.gradle). Nothing is sent by this app: the device's own mail app sends it from
     * the tester's own account, so no server of ours is involved -- and a device with no mail
     * account set up has nothing to open, which is what the other two paths are for.
     */
    private static void sendMail(Activity activity, File file, File bundle, String report) {
        List<File> files = present(file, bundle);
        Intent mail = new Intent(files.size() > 1
                ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
        mail.putExtra(Intent.EXTRA_EMAIL, new String[]{BuildConfig.REPORT_EMAIL});
        mail.putExtra(Intent.EXTRA_SUBJECT, issueTitle());
        mail.putExtra(Intent.EXTRA_TEXT, mailBody(report));
        attach(activity, mail, files);

        // message/rfc822 keeps the chooser to mail apps. Not every device has one that
        // claims it, so something wider is the second try.
        String[] types = files.size() > 1
                ? new String[]{"message/rfc822", "*/*"}
                : new String[]{"message/rfc822", "text/plain"};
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

    private static void shareFile(Activity activity, File file, File bundle) {
        List<File> files = present(file, bundle);
        if (files.isEmpty()) {
            Toast.makeText(activity, R.string.debug_report_failed, Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Intent send = new Intent(files.size() > 1
                    ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
            send.setType(files.size() > 1 ? "*/*" : "text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, issueTitle());
            attach(activity, send, files);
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
        return collect(context, null);
    }

    /**
     * The whole report. Given a {@code harvest}, the device's Leia stack is listed in full
     * and its readable parts are lined up to travel in a zip beside the report.
     */
    public static String collect(Context context, Harvest harvest) {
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
        out.append("-- leia stack --\n").append(leiaStack(context, harvest)).append('\n');
        out.append("-- cameras --\n").append(cameras(context)).append('\n');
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

    // ------------------------------------------------------- the panel's own stack

    /**
     * Everything the device carries of the panel's software, listed and then copied into one
     * zip, so that a connector can be built against what is really there rather than against
     * what the model name suggests. Bounded in time and in size, and it says what it left out.
     */
    public static final class Harvest {
        /** Per file: name in the zip, a file to read, an apk to read from, the entry in it. */
        private final List<String[]> items = new ArrayList<>();
        /** One line per file that did not fit, by name. */
        private final List<String> dropped = new ArrayList<>();
        /** What has been taken already, so the same file is not taken twice. */
        private final java.util.Set<String> fingerprints = new java.util.HashSet<>();
        private final long started = System.currentTimeMillis();
        private String zipName = "";
        private File zip;
        private long bytes;
        private int skipped;

        private boolean outOfTime() {
            return System.currentTimeMillis() - started > HARVEST_BUDGET_MS;
        }

        private void add(String name, String path, String apk, String entry, long size) {
            long length = Math.max(0L, size);
            // Every native library of an app turns up twice: once where the installer
            // unpacked it, once inside the apk it came from. The first report took both
            // and ran into the size ceiling with fifteen files still to go. One copy of
            // each is enough, and the pair is told apart from a genuine namesake in
            // another app by keeping the app's own name in the fingerprint.
            int slash = name.indexOf('/');
            String fingerprint = (slash < 0 ? "" : name.substring(0, slash)) + "|"
                    + name.substring(name.lastIndexOf('/') + 1) + "|" + length;
            if (!fingerprints.add(fingerprint)) {
                return;
            }
            if (bytes + length > HARVEST_BYTES || outOfTime()) {
                skipped++;
                if (dropped.size() < DROPPED_NAMES) {
                    dropped.add(name);
                }
                return;
            }
            items.add(new String[]{name, path, apk, entry});
            bytes += length;
        }
    }

    /** The listing. Gathering happens at the same time when a harvest is given. */
    private static String leiaStack(Context context, Harvest harvest) {
        long began = System.currentTimeMillis();
        hashDeadline = began + HARVEST_BUDGET_MS / 2;
        inventoryDeadline = began + HARVEST_BUDGET_MS;
        StringBuilder out = new StringBuilder(16 * 1024);

        List<String> names = new ArrayList<>();
        for (String name : PANEL_PACKAGES) {
            names.add(name);
        }
        try {
            PackageManager pm = context.getPackageManager();
            for (PackageInfo info : pm.getInstalledPackages(0)) {
                if (info.packageName != null && !names.contains(info.packageName)
                        && interesting(info.packageName)) {
                    names.add(info.packageName);
                }
            }
        } catch (Throwable error) {
            out.append("  (the installed list is closed to this app: ").append(error).append(")\n");
        }

        for (String name : names) {
            out.append(leiaPackage(context, name, harvest));
        }
        out.append(leiaFiles(harvest));
        out.append(leiaProps());
        out.append(packageList());

        long took = System.currentTimeMillis() - began;
        out.append("\n  [inventory]\n");
        out.append("    apps      : ").append(names.size()).append('\n');
        if (harvest != null) {
            out.append("    gathering : ").append(harvest.items.size()).append(" files, ")
                    .append(megabytes(harvest.bytes)).append('\n');
            if (harvest.skipped > 0) {
                out.append("    left out  : ").append(harvest.skipped)
                        .append(" files, past the size or the time budget\n");
                for (String name : harvest.dropped) {
                    out.append("      ").append(name).append('\n');
                }
                if (harvest.skipped > harvest.dropped.size()) {
                    out.append("      (and ")
                            .append(harvest.skipped - harvest.dropped.size())
                            .append(" more)\n");
                }
            }
        }
        out.append("    listing   : ").append(seconds(took))
                .append(" of the ").append(seconds(HARVEST_BUDGET_MS)).append(" allowed\n");
        inventoryDeadline = 0;
        hashDeadline = 0;
        return out.toString();
    }

    /** One app of the panel's: what it is, where it sits, and what is inside it. */
    private static String leiaPackage(Context context, String name, Harvest harvest) {
        StringBuilder out = new StringBuilder();
        out.append("\n  [").append(name).append("]\n");
        PackageInfo info;
        try {
            info = context.getPackageManager().getPackageInfo(name, 0);
        } catch (Throwable error) {
            out.append("    not installed, or hidden from this app\n");
            return out.toString();
        }
        out.append("    version   : ").append(info.versionName)
                .append(" (").append(info.versionCode).append(")\n");
        ApplicationInfo app = info.applicationInfo;
        if (app == null) {
            out.append("    (the system gave no application info)\n");
            return out.toString();
        }
        out.append("    state     : ").append(app.enabled ? "enabled" : "DISABLED")
                .append((app.flags & ApplicationInfo.FLAG_SYSTEM) != 0 ? ", system" : ", installed")
                .append(", targetSdk ").append(app.targetSdkVersion)
                .append(", uid ").append(app.uid).append('\n');
        out.append("    dates     : first ").append(stamp(info.firstInstallTime))
                .append(", updated ").append(stamp(info.lastUpdateTime)).append('\n');
        out.append("    apk       : ").append(fileLine(app.sourceDir)).append('\n');
        if (app.splitSourceDirs != null) {
            for (String split : app.splitSourceDirs) {
                out.append("    split     : ").append(fileLine(split)).append('\n');
            }
        }
        out.append("    native    : ").append(app.nativeLibraryDir).append('\n');
        // Listing this app's own apk is worth it -- it says which connector and which
        // shaders went into the build that is running. Carrying it is not: it is the file
        // that was just installed from here, and in the first report its fifty megabytes
        // of OpenCV and depth model pushed the panel's own files out of the bundle.
        Harvest carry = name.equals(context.getPackageName()) ? null : harvest;
        if (carry == null) {
            out.append("    gathering : skipped, this is the app itself\n");
        }
        out.append(nativeLibs(app.nativeLibraryDir, name, carry));
        out.append(apkEntries(app.sourceDir, name, carry));
        return out.toString();
    }

    /** Size and short hash of one file, or why it could not be read. */
    private static String fileLine(String path) {
        if (path == null) {
            return "(none)";
        }
        File file = new File(path);
        if (!file.exists()) {
            return path + "  (not there)";
        }
        if (!file.canRead()) {
            return path + "  " + file.length() + " bytes  NOT readable by this app";
        }
        return path + "  " + file.length() + " bytes  sha256 " + sha256(file);
    }

    /** Enough of a hash to tell two devices' copies apart without sending both. */
    private static String sha256(File file) {
        if (file.length() > HASH_LIMIT) {
            return "(not hashed, too big)";
        }
        if (hashDeadline > 0 && System.currentTimeMillis() > hashDeadline) {
            return "(not hashed, out of time)";
        }
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte one : digest.digest()) {
                hex.append(String.format(Locale.US, "%02x", one));
            }
            return hex.substring(0, 16);
        } catch (Throwable error) {
            return "(" + error.getClass().getSimpleName() + ")";
        } finally {
            closeQuietly(in);
        }
    }

    /** The .so files the installer unpacked, which is where a core usually ends up. */
    private static String nativeLibs(String dir, String pkg, Harvest harvest) {
        if (dir == null) {
            return "";
        }
        File folder = new File(dir);
        if (!folder.exists()) {
            // Which is an answer, not a failure: the app has no unpacked native library,
            // so whatever it offers is Java. The Leia display service is like this.
            return "    native so : (no such folder -- this app unpacked no native library)\n";
        }
        File[] files;
        try {
            files = folder.listFiles();
        } catch (Throwable error) {
            files = null;
        }
        if (files == null) {
            return "    native so : (the folder is there but cannot be listed from here)\n";
        }
        StringBuilder out = new StringBuilder();
        for (File file : files) {
            out.append("    native so : ").append(file.getName()).append("  ")
                    .append(file.length()).append(" bytes  ")
                    .append(file.canRead() ? "sha256 " + sha256(file) : "NOT readable")
                    .append('\n');
            if (harvest != null && file.isFile() && file.canRead()) {
                harvest.add(pkg + "/native/" + file.getName(), file.getAbsolutePath(),
                        null, null, file.length());
            }
        }
        return out.toString();
    }

    /**
     * What is inside the apk: the native libraries, the assets -- shaders, calibration,
     * models -- and the dex, which together are the whole of what a connector talks to. The
     * converter's own models are listed but not gathered; they are hundreds of megabytes and
     * no use here.
     */
    private static String apkEntries(String path, String pkg, Harvest harvest) {
        if (path == null) {
            return "";
        }
        File apk = new File(path);
        if (!apk.canRead()) {
            return "    entries   : (the apk is not readable by this app)\n";
        }
        boolean wantAssets = !pkg.contains("media.service");
        StringBuilder lines = new StringBuilder();
        int found = 0;
        int printed = 0;
        int taken = 0;
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            Enumeration<? extends ZipEntry> all = zip.entries();
            while (all.hasMoreElements()) {
                ZipEntry entry = all.nextElement();
                String name = entry.getName();
                boolean lib = name.startsWith("lib/");
                boolean asset = name.startsWith("assets/");
                boolean dex = name.startsWith("classes") && name.endsWith(".dex");
                boolean so = name.endsWith(".so");
                if (!lib && !asset && !dex && !so) {
                    continue;
                }
                found++;
                if (printed < ENTRY_LINES) {
                    lines.append("      ").append(name).append("  ").append(entry.getSize())
                            .append(" bytes  crc ").append(Long.toHexString(entry.getCrc()))
                            .append('\n');
                    printed++;
                }
                if (harvest != null && (lib || dex || so || (asset && wantAssets))) {
                    harvest.add(pkg + "/" + name, null, path, name, entry.getSize());
                    taken++;
                }
                if (inventoryDeadline > 0 && System.currentTimeMillis() > inventoryDeadline) {
                    lines.append("      (out of time here)\n");
                    break;
                }
            }
        } catch (Throwable error) {
            lines.append("      (").append(error).append(")\n");
        } finally {
            closeQuietly(zip);
        }
        StringBuilder out = new StringBuilder();
        out.append("    entries   : ").append(found).append(" of interest, ")
                .append(taken).append(" into the zip");
        if (printed < found) {
            out.append(", the first ").append(printed).append(" listed");
        }
        out.append('\n').append(lines);
        return out.toString();
    }

    /** Files of the panel's that live outside any app: a framework jar, its permission file. */
    private static String leiaFiles(Harvest harvest) {
        StringBuilder out = new StringBuilder("\n  [outside the apps]\n");
        int found = 0;
        for (String dir : SYSTEM_DIRS) {
            File[] files;
            try {
                files = new File(dir).listFiles();
            } catch (Throwable error) {
                files = null;
            }
            if (files == null) {
                continue;
            }
            for (File file : files) {
                if (!interesting(file.getName())) {
                    continue;
                }
                found++;
                out.append("    ").append(file.getAbsolutePath()).append("  ")
                        .append(file.length()).append(" bytes  ")
                        .append(file.canRead() ? "readable" : "NOT readable").append('\n');
                if (harvest != null && file.isFile() && file.canRead()) {
                    harvest.add("device" + file.getAbsolutePath(), file.getAbsolutePath(),
                            null, null, file.length());
                }
            }
        }
        if (found == 0) {
            out.append("    (nothing named for the panel where this app may look)\n");
        }
        return out.toString();
    }

    /** A ROM says here which panel it was built for, and which runtime goes with it. */
    private static String leiaProps() {
        StringBuilder out = new StringBuilder("\n  [properties]\n");
        String text = exec("getprop");
        if (text == null) {
            out.append("    (getprop is not reachable from here)\n");
            return out.toString();
        }
        int found = 0;
        for (String line : text.split("\n")) {
            String lower = line.toLowerCase(Locale.US);
            if (interesting(lower) || lower.contains("panel") || lower.contains("lenticular")
                    || lower.contains("hologra") || lower.contains("stereo")
                    || lower.contains("nubia")) {
                out.append("    ").append(line.trim()).append('\n');
                if (++found >= PROP_LINES) {
                    out.append("    (cut here)\n");
                    break;
                }
            }
        }
        if (found == 0) {
            out.append("    (no property names the panel)\n");
        }
        return out.toString();
    }

    /** The package list as the shell sees it, for names this app's own query cannot reach. */
    private static String packageList() {
        StringBuilder out = new StringBuilder("\n  [the panel's packages, as pm lists them]\n");
        String text = exec("pm", "list", "packages", "-f");
        if (text == null || text.trim().isEmpty()) {
            out.append("    (pm is not reachable from here)\n");
            return out.toString();
        }
        int found = 0;
        for (String line : text.split("\n")) {
            if (interesting(line)) {
                out.append("    ").append(line.trim()).append('\n');
                found++;
            }
        }
        if (found == 0) {
            out.append("    (none, or the list came back empty)\n");
        }
        return out.toString();
    }

    /** Names worth following, whatever brand the device carries. */
    private static boolean interesting(String name) {
        String lower = name.toLowerCase(Locale.US);
        return lower.contains("leia") || lower.contains("lume") || lower.contains("lightfield");
    }

    /**
     * The tracker needs a camera, and on this panel it is not the one an app would pick. A
     * short list here, or no front camera in it, is the tracking answer.
     */
    private static String cameras(Context context) {
        StringBuilder out = new StringBuilder();
        try {
            CameraManager manager =
                    (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                return "  (no camera service)\n";
            }
            String[] ids = manager.getCameraIdList();
            out.append("  ids      : ").append(ids.length == 0 ? "(none)" : join(ids)).append('\n');
            for (String id : ids) {
                CameraCharacteristics about = manager.getCameraCharacteristics(id);
                Integer facing = about.get(CameraCharacteristics.LENS_FACING);
                out.append("  camera ").append(id).append(" : facing ")
                        .append(facing == null ? "?" : facing.toString());
                int[] caps = about.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                if (caps != null) {
                    out.append(", caps");
                    for (int cap : caps) {
                        out.append(' ').append(cap);
                    }
                }
                out.append('\n');
            }
        } catch (Throwable error) {
            out.append("  (").append(error).append(")\n");
        }
        return out.length() == 0 ? "  (nothing)\n" : out.toString();
    }

    /**
     * One zip beside the report holding everything readable that was found, and the report
     * itself inside it, so there is a single thing to attach. Returns the tail that goes at
     * the end of the report.
     */
    private static String writeHarvest(Context context, Harvest harvest, String report) {
        long began = System.currentTimeMillis();
        StringBuilder tail = new StringBuilder("\n-- bundle --\n");
        if (harvest == null || harvest.items.isEmpty()) {
            tail.append("  nothing of the panel's was readable, so there is no zip\n");
            return tail.toString();
        }
        File folder = new File(context.getCacheDir(), "reports");
        //noinspection ResultOfMethodCallIgnored
        folder.mkdirs();
        prune(folder);
        File out = new File(folder, harvest.zipName);
        Map<String, ZipFile> apks = new TreeMap<>();
        int written = 0;
        int missed = 0;
        long bytes = 0;
        ZipOutputStream zip = null;
        try {
            zip = new ZipOutputStream(new FileOutputStream(out));
            // Somebody is waiting on this, and a .so still halves at the fastest level.
            zip.setLevel(1);
            for (String[] item : harvest.items) {
                InputStream in = null;
                try {
                    if (item[1] != null) {
                        in = new FileInputStream(item[1]);
                    } else {
                        ZipFile apk = apks.get(item[2]);
                        if (apk == null) {
                            apk = new ZipFile(item[2]);
                            apks.put(item[2], apk);
                        }
                        ZipEntry entry = apk.getEntry(item[3]);
                        in = entry == null ? null : apk.getInputStream(entry);
                    }
                    if (in == null) {
                        missed++;
                        continue;
                    }
                    zip.putNextEntry(new ZipEntry(item[0]));
                    bytes += copy(in, zip);
                    zip.closeEntry();
                    written++;
                } catch (Throwable error) {
                    missed++;
                } finally {
                    closeQuietly(in);
                }
            }
            tail.append("  file     : ").append(harvest.zipName).append('\n');
            tail.append("  holds    : this report, then ").append(written).append(" files, ")
                    .append(megabytes(bytes)).append(" before packing\n");
            if (missed > 0) {
                tail.append("  unread   : ").append(missed).append(" files\n");
            }
            if (harvest.skipped > 0) {
                tail.append("  left out : ").append(harvest.skipped).append(" files, past the ")
                        .append(megabytes(HARVEST_BYTES)).append(" or ")
                        .append(seconds(HARVEST_BUDGET_MS)).append(" budget\n");
            }
            tail.append("  packing  : ").append(seconds(System.currentTimeMillis() - began))
                    .append('\n');
            zip.putNextEntry(new ZipEntry("report.txt"));
            zip.write((report + tail).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (Throwable error) {
            Log.w(TAG, "Could not build the bundle", error);
            tail.append("  (").append(error).append(")\n");
        } finally {
            closeQuietly(zip);
            for (ZipFile apk : apks.values()) {
                closeQuietly(apk);
            }
        }
        if (out.exists() && out.length() > 0) {
            harvest.zip = out;
            tail.append("  packed   : ").append(megabytes(out.length())).append('\n');
        }
        return tail.toString();
    }

    /** Yesterday's bundles are megabytes each, and the cache is not the place for them. */
    private static void prune(File folder) {
        File[] old = folder.listFiles();
        if (old == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000;
        for (File file : old) {
            if (file.getName().endsWith(".zip") && file.lastModified() < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private static long copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
            total += read;
        }
        return total;
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static String seconds(long millis) {
        return String.format(Locale.US, "%.1f s", millis / 1000.0);
    }

    private static String stamp(long millis) {
        if (millis <= 0) {
            return "?";
        }
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(millis));
    }

    private static void closeQuietly(Closeable thing) {
        if (thing == null) {
            return;
        }
        try {
            thing.close();
        } catch (Throwable ignored) {
            // Nothing can be done about it here.
        }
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

    /** Of the report and the bundle, the ones that were actually written. */
    private static List<File> present(File... candidates) {
        List<File> files = new ArrayList<>();
        for (File file : candidates) {
            if (file != null && file.exists()) {
                files.add(file);
            }
        }
        return files;
    }

    /** Hands the files to whichever app is chosen, through this app's own file provider. */
    private static void attach(Activity activity, Intent intent, List<File> files) {
        if (files.isEmpty()) {
            return;
        }
        try {
            ArrayList<Uri> uris = new ArrayList<>();
            for (File file : files) {
                uris.add(FileProvider.getUriForFile(activity,
                        activity.getPackageName() + ".fileprovider", file));
            }
            if (uris.size() > 1) {
                intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            } else {
                intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable error) {
            // The body still carries what the device and the build are.
            Log.w(TAG, "Could not attach the report", error);
        }
    }

    /** @return the file name under Download, or null when it could not be put there. */
    private static String copyFileToDownloads(Context context, String name, File source) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null;
        }
        InputStream in = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri target = context.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                return null;
            }
            in = new FileInputStream(source);
            try (OutputStream stream = context.getContentResolver().openOutputStream(target)) {
                if (stream == null) {
                    return null;
                }
                copy(in, stream);
            }
            return name;
        } catch (Throwable error) {
            Log.w(TAG, "Could not write the bundle to Download", error);
            return null;
        } finally {
            closeQuietly(in);
        }
    }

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
