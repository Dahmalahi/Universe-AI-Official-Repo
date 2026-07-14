package com.universeai;

import javax.microedition.midlet.*;
import javax.microedition.lcdui.*;

public class UniverseAI extends MIDlet {
    private static UniverseAI instance;
    private Display display;
    private MainCanvas mainCanvas;
    private volatile AIManager aiManager;
    private volatile boolean aiManagerLoading = false;

    public UniverseAI() {
        instance = this;
    }

    protected void startApp() {
        display = Display.getDisplay(this);
        loadThemePreferences();

        // First run: let the user pick a storage location before AIManager/PluginManager
        // ever call FileStore.findWritableRoot() - see StoragePickerScreen/DeviceStorageChooser.
        // On later launches the choice is already saved, so we skip straight to the menu.
        if (!DeviceStorageChooser.hasCompletedFirstRun()) {
            display.setCurrent(new StoragePickerScreen(this, true, null));
        } else {
            goToMainMenu();
        }
    }

    /**
     * Applies any saved font-size/accent-color preference (see SettingsScreen)
     * before the very first screen paints, so the splash and main menu already
     * reflect it instead of only picking it up once someone visits Settings.
     */
    private void loadThemePreferences() {
        try {
            String fs = Storage.loadString("app_settings_db", "font_size");
            if (fs != null) {
                Theme.setFontSizeIndex(Integer.parseInt(fs));
            }
            String ac = Storage.loadString("app_settings_db", "accent");
            if (ac != null) {
                Theme.setAccentPreset(Integer.parseInt(ac));
            }
        } catch (Exception e) {
            // corrupt/stale saved preference - just keep Theme's own defaults
        }
    }

    protected void pauseApp() {
    }

    protected void destroyApp(boolean unconditional) {
    }

    public Display getDisplay() {
        return display;
    }

    public AIManager getAIManager() {
        return aiManager;
    }

    /** Shared MainCanvas instance, created lazily if this is called before goToMainMenu() ever
     * has been (e.g. AIManager's "update" command opening UpdateScreen directly from chat) - same
     * lazy-construction pattern goToMainMenu() itself already uses. */
    public MainCanvas getMainCanvas() {
        if (mainCanvas == null) {
            mainCanvas = new MainCanvas(this);
        }
        return mainCanvas;
    }

    /** Called once the storage choice is settled - from startApp() directly, or from StoragePickerScreen after first run. */
    public void goToMainMenu() {
        if (mainCanvas == null) {
            mainCanvas = new MainCanvas(this);
        }
        // By the time anything calls goToMainMenu(), hasCompletedFirstRun() is
        // already guaranteed true - either startApp() checked it before ever
        // reaching here, or StoragePickerScreen just finished first run and
        // saved that flag itself before calling this. Re-checking here and
        // branching back to StoragePickerScreen was dead code that could
        // never actually execute.
        //
        // AIManager used to be constructed right here, synchronously, before
        // the splash screen was even shown - that could block the UI thread
        // for seconds on a slow phone with a lot of installed plugins/chat
        // history, which looked exactly like a frozen splash screen (really:
        // frozen *before* the splash screen even appeared).
        //
        // It was then moved to a background thread started right alongside
        // the splash, on the assumption a background thread couldn't freeze
        // anything. On some real devices (e.g. itel feature phones) that
        // assumption doesn't hold: AIManager's very first disk touch is
        // JSR-75's FileConnection, which triggers a native OS permission
        // prompt, and on those handsets that prompt appears to seize the
        // whole VM's display/event loop regardless of which Java thread
        // asked for it - so a background thread starting mid-animation
        // still froze the splash solid.
        //
        // Now the splash is purely cosmetic and never touches AIManager at
        // all - see SplashScreen, which calls startAIManagerLoad() itself,
        // but only at the moment it hands off to mainCanvas, i.e. genuinely
        // after the splash is done rather than during any of its phases.
        showSplashScreen();
    }

    /** Kicks off the (possibly slow, possibly permission-prompting) AIManager construction off the UI thread. Safe to call more than once. */
    public void startAIManagerLoad() {
        if (aiManager != null || aiManagerLoading) {
            return;
        }
        aiManagerLoading = true;
        Thread t = new Thread(new Runnable() {
            public void run() {
                AIManager loaded = new AIManager();
                aiManager = loaded; // volatile write - published to the UI thread once this is visible
            }
        });
        try {
            t.setPriority(Thread.MIN_PRIORITY); // never compete with UI/animation thread for CPU
        } catch (Exception ignore) {
            // some CLDC implementations restrict priority changes - non-fatal
        }
        t.start();
    }

    /** True once the background AIManager load has finished. MainCanvas checks this before opening any screen that needs it (see requireAIManagerReady()). */
    public boolean isAIManagerReady() {
        return aiManager != null;
    }

    /**
     * Shows the splash screen with 3-phase animation.
     * Phase 1: Vendor logo with "DASH ANIMATION V2" button
     * Phase 2: App logo with "Universe X AI" name
     * Phase 3: Loading animation with AI phrases
     */
    public void showSplashScreen() {
        if (mainCanvas == null) {
            mainCanvas = new MainCanvas(this);
        }
        SplashScreen splash = new SplashScreen(this, mainCanvas);
        display.setCurrent(splash);
    }

    public void exit() {
        destroyApp(true);
        notifyDestroyed();
    }

    public static UniverseAI getInstance() {
        return instance;
    }
}