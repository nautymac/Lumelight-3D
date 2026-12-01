package com.limelight;

import android.app.Application;
import android.widget.Toast;

import com.limelight.profiles.ProfilesManager;
import com.limelight.utils.DebugReport;

public class ArtemisApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();

        // A crash takes the process down with it, so the trace is written to a file now and
        // the next launch offers to send it.
        DebugReport.installCrashHandler(this);
        ProfilesManager profilesManager = ProfilesManager.getInstance();
        if (!profilesManager.load(this)) {
            Toast.makeText(this, R.string.profile_manager_failed_to_load, Toast.LENGTH_LONG).show();
        }
    }
}