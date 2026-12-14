package com.limelight;

import com.nautymac.picostereo.PicoStereo;

/**
 * PICO build: the same application, plus the headset's stereo screen window registered with
 * PICO OS before anything asks for it.
 */
public class PicoApplication extends ArtemisApplication {
    @Override
    public void onCreate() {
        super.onCreate();
        PicoStereo.install(this);
    }
}
