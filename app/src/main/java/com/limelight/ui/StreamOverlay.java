package com.limelight.ui;

import java.util.List;

/**
 * Where a stream's menus, questions and messages go when the stream activity's own window is
 * not what the viewer is looking at.
 *
 * On a headset the picture is in a window of its own, in front of the activity's. A dialog or
 * a toast on the activity would come up behind it and never be seen. The panel driver of such a
 * device sets a host while a stream is open; everywhere else there is none, and everything is
 * shown the way it always was.
 */
public final class StreamOverlay {

    public interface OnPick {
        void onPick(int which);
    }

    /** All calls on the main thread. */
    public interface Host {
        /** @param back leads to the menu this one was opened from, or null */
        void showMenu(String title, List<String> labels, OnPick onPick, Runnable back);

        void hideMenu();

        boolean isMenuOpen();

        void ask(String title, String message, String yes, Runnable onYes);

        /** Something that has to be read before going on, such as why the stream ended. */
        void showNotice(String title, String message, Runnable onOk);

        void showMessage(CharSequence text);

        /** A line that stays until it is changed or taken away with null. */
        void setStatus(String text);

        /** The performance figures, or null for none. */
        void setPerformance(String text);

        void toggleKeyboard();
    }

    private static Host host;

    private StreamOverlay() {
    }

    public static void setHost(Host newHost) {
        host = newHost;
    }

    /** Null on every device that shows the stream in the activity's own window. */
    public static Host host() {
        return host;
    }
}
