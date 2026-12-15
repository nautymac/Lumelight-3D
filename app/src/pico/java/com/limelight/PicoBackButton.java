package com.limelight;

import android.app.Activity;
import android.app.Application;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.preferences.AddComputerManually;
import com.limelight.preferences.StreamSettings;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Puts a "back" button over the screens one gets to from another: the app list, the settings,
 * adding a PC, profiles, help.
 *
 * Those screens rely on Android's own back button or gesture, and a window on a headset has
 * neither: without this the only way out of the settings was to close the app.
 */
final class PicoBackButton implements Application.ActivityLifecycleCallbacks {

    private static final Set<Class<?>> SCREENS = new HashSet<>(Arrays.asList(
            AppView.class, StreamSettings.class, AddComputerManually.class, ProfilesActivity.class,
            EditProfileActivity.class, HelpActivity.class, DebugInfoActivity.class));

    @Override
    public void onActivityPostCreated(Activity activity, Bundle state) {
        if (!SCREENS.contains(activity.getClass())) {
            return;
        }
        ViewGroup content = activity.findViewById(android.R.id.content);
        View screen = content == null ? null : content.getChildAt(0);
        if (screen == null) {
            return;
        }
        ViewGroup.LayoutParams fill = screen.getLayoutParams();
        content.removeView(screen);
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(0xFF1A1A1A);
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(activity, 24), dp(activity, 16), dp(activity, 24), dp(activity, 8));
        bar.addView(button(activity), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 56)));
        column.addView(bar);
        column.addView(screen, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(column, fill);
    }

    private static TextView button(Activity activity) {
        TextView back = new TextView(activity);
        back.setText(R.string.pico_back_arrow);
        back.setTextSize(18f);
        back.setTextColor(ColorStateList.valueOf(Color.WHITE));
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(activity, 24), 0, dp(activity, 24), 0);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_pressed}, round(activity, 0xFF5A5E64));
        background.addState(new int[]{android.R.attr.state_hovered}, round(activity, 0xFF45484D));
        background.addState(new int[]{}, round(activity, 0xFF2F3134));
        back.setBackground(background);
        back.setClipToOutline(true);
        back.setOnClickListener(v -> activity.onBackPressed());
        return back;
    }

    private static GradientDrawable round(Activity activity, int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(activity, 28));
        return shape;
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle state) {
    }

    @Override
    public void onActivityStarted(Activity activity) {
    }

    @Override
    public void onActivityResumed(Activity activity) {
    }

    @Override
    public void onActivityPaused(Activity activity) {
    }

    @Override
    public void onActivityStopped(Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle state) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
    }
}
