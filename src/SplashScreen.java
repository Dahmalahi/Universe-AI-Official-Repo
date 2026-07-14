package com.universeai;

import javax.microedition.lcdui.*;
import java.util.*;

/**
 * SplashScreen with 3-phase animation:
 * Phase 1: Vendor logo with "DASH ANIMATION V2" button
 * Phase 2: App logo (Universe X AI.png) with app name
 * Phase 3: Loading animation with custom AI-generated phrases
 */
public class SplashScreen extends Canvas implements CommandListener {
    
    // Phase durations in milliseconds
    private static final int PHASE1_DURATION = 2000;
    private static final int PHASE2_DURATION = 2500;
    private static final int PHASE3_DURATION = 3000;
    
    // Animation timing
    private static final int ANIMATION_INTERVAL = 100;
    private static final int MAX_DOTS = 10;
    
    // Phases
    private static final int PHASE_VENDOR = 1;
    private static final int PHASE_APP = 2;
    private static final int PHASE_LOADING = 3;
    
    private UniverseAI midlet;
    private MainCanvas mainMenu;
    private int currentPhase = PHASE_VENDOR;
    private long phaseStartTime;
    
    // Phase 1: Vendor
    private Image vendorLogo;
    private boolean buttonPressed = false;
    private int buttonFlash = 0;
    
    // Phase 2: App
    private Image appLogo;
    private String appName = "Universe X AI";
    private static final String VERSION = "v1.2.5";
    
    // Phase 3: Loading
    private Vector loadingPhrases;
    private int currentPhraseIndex = 0;
    private int dotCount = 0;
    private Timer animationTimer;
    private boolean loadingComplete = false;
    
    // Commands
    private Command skipCmd;
    private Command exitCmd;
    
    public SplashScreen(UniverseAI midlet, MainCanvas mainMenu) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;
        
        setFullScreenMode(true);
        
        skipCmd = new Command("Skip", Command.SCREEN, 1);
        exitCmd = new Command("Exit", Command.EXIT, 2);
        addCommand(skipCmd);
        addCommand(exitCmd);
        setCommandListener(this);
        
        // Load images
        loadImages();
        
        // Setup loading phrases
        setupLoadingPhrases();
        
        // Start phase 1
        phaseStartTime = System.currentTimeMillis();
        currentPhase = PHASE_VENDOR;
        
        // Start animation timer
        animationTimer = new Timer();
        animationTimer.schedule(new AnimationTask(), 0, ANIMATION_INTERVAL);
    }
    
    private void loadImages() {
        try {
            vendorLogo = Image.createImage("/vendor.png");
        } catch (Exception e) {
            vendorLogo = null;
        }
        
        try {
            appLogo = Image.createImage("/Universe X AI.png");
        } catch (Exception e) {
            appLogo = null;
        }
    }
    
    private void setupLoadingPhrases() {
        loadingPhrases = new Vector();
        loadingPhrases.addElement("Initializing AI core...");
        loadingPhrases.addElement("Loading neural networks...");
        loadingPhrases.addElement("Connecting to knowledge base...");
        loadingPhrases.addElement("Compiling offline corpus...");
        loadingPhrases.addElement("Optimizing response algorithms...");
        loadingPhrases.addElement("Calibrating confidence thresholds...");
        loadingPhrases.addElement("Almost ready...");
        loadingPhrases.addElement("Universe X AI is ready!");
    }
    
    private class AnimationTask extends TimerTask {
        public void run() {
            long elapsed = System.currentTimeMillis() - phaseStartTime;
            
            switch (currentPhase) {
                case PHASE_VENDOR:
                    if (elapsed > PHASE1_DURATION || buttonPressed) {
                        // Auto-advance if button not pressed
                        if (!buttonPressed) {
                            advanceToPhase2();
                        } else {
                            // Button was pressed, advance immediately
                            advanceToPhase2();
                        }
                    } else {
                        // Animate button flash
                        buttonFlash = (buttonFlash + 1) % 3;
                        repaint();
                    }
                    break;
                    
                case PHASE_APP:
                    if (elapsed > PHASE2_DURATION) {
                        advanceToPhase3();
                    } else {
                        // Without this, paint() only ever runs once for the whole
                        // phase (from advanceToPhase2()'s own repaint() call), so
                        // the name's fade-in was frozen at t=0 - which renders in
                        // Theme.BG, i.e. invisible against the near-black
                        // background - for the entire 2500ms instead of animating.
                        repaint();
                    }
                    break;
                    
                case PHASE_LOADING:
                    // Update dot animation
                    dotCount = (dotCount + 1) % (MAX_DOTS + 1);
                    
                    // Update phrase every 300ms
                    if (elapsed > (currentPhraseIndex + 1) * 300) {
                        if (currentPhraseIndex < loadingPhrases.size() - 1) {
                            currentPhraseIndex++;
                        } else {
                            loadingComplete = true;
                        }
                    }
                    // The splash is purely a fixed-duration cosmetic sequence now -
                    // it no longer waits on or even knows about AIManager's real
                    // load, which hasn't started yet at this point (see
                    // finishSplashAndHandOff() below). That real load used to be
                    // started alongside the splash animation, on a background
                    // thread, on the theory that a background thread couldn't
                    // visibly freeze anything - but on some real devices (itel
                    // feature phones observed in the field) the native OS
                    // permission prompt triggered by AIManager's first JSR-75
                    // disk touch seizes the whole VM's display/event loop
                    // regardless of which thread asked for it, freezing the
                    // splash animation solid mid-phase. Deferring the load
                    // until the splash is already finished avoids that
                    // entirely - the (much shorter) prompt now appears over
                    // whatever's on screen after the splash instead.
                    if (elapsed > PHASE3_DURATION) {
                        finishSplashAndHandOff();
                        return;
                    }
                    repaint();
                    break;
            }
        }
    }
    
    private void advanceToPhase2() {
        currentPhase = PHASE_APP;
        phaseStartTime = System.currentTimeMillis();
        buttonPressed = false;
        buttonFlash = 0;
        repaint();
    }
    
    private void advanceToPhase3() {
        currentPhase = PHASE_LOADING;
        phaseStartTime = System.currentTimeMillis();
        currentPhraseIndex = 0;
        dotCount = 0;
        loadingComplete = false;
        repaint();
    }
    
    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();
        
        // Clear screen
        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);
        
        switch (currentPhase) {
            case PHASE_VENDOR:
                drawPhase1(g, w, h);
                break;
            case PHASE_APP:
                drawPhase2(g, w, h);
                break;
            case PHASE_LOADING:
                drawPhase3(g, w, h);
                break;
        }
    }
    
    // ---- Phase 1: Vendor Logo with Button ----
    
    private void drawPhase1(Graphics g, int w, int h) {
        int centerX = w / 2;
        int centerY = h / 2 - 40;
        
        // Draw vendor logo (250x250px)
        // Track the actual rendered height (after any scale-down) so the button
        // below it is positioned from the logo's real bottom edge, not a fixed
        // 250px assumption - keeps this correct even if a screen forces scaling.
        int imgH = 250;
        if (vendorLogo != null) {
            int imgW = vendorLogo.getWidth();
            imgH = vendorLogo.getHeight();
            
            // Scale down if too large (for 250x250, it should fit most screens)
            if (imgW > w * 0.7 || imgH > h * 0.4) {
                float scale = Math.min((float)(w * 0.7) / imgW, (float)(h * 0.4) / imgH);
                imgW = (int)(imgW * scale);
                imgH = (int)(imgH * scale);
            }
            // Anchor-centered draw - equivalent to the old (centerX-imgW/2, centerY-imgH/2)
            // TOP|LEFT call, but avoids any off-by-one from separately rounding imgW/2 and imgH/2.
            g.drawImage(vendorLogo, centerX, centerY, Graphics.HCENTER | Graphics.VCENTER);
        } else {
            // Fallback if image not found
            g.setColor(Theme.ACCENT);
            g.setFont(Theme.monoBold());
            String fallbackText = "VENDOR LOGO";
            int fw = g.getFont().stringWidth(fallbackText);
            g.drawString(fallbackText, centerX - fw/2, centerY - 10, Graphics.TOP | Graphics.LEFT);
        }
        
        // Draw "DASH ANIMATION V2" button - sized to its own text instead of a
        // hardcoded 200px, which was narrower than this text renders at
        // Font.SIZE_SMALL bold on some devices/emulator DPI settings (the
        // overflow visible in the screenshot).
        g.setFont(Theme.monoBold());
        String btnText = "DASH ANIMATION V2";
        int btnTextWidth = g.getFont().stringWidth(btnText);
        int btnTextHeight = g.getFont().getHeight();

        int btnPaddingX = 24;
        int btnWidth = btnTextWidth + btnPaddingX * 2;
        int btnHeight = btnTextHeight + 22;
        int btnX = centerX - btnWidth / 2;
        int btnY = centerY + imgH / 2 + 30; // 30px below the logo's real (possibly scaled) bottom edge
        
        // Button background with pulse animation
        if (buttonFlash % 2 == 0) {
            g.setColor(Theme.ACCENT);
        } else {
            g.setColor(Theme.ACCENT_DIM);
        }
        g.fillRoundRect(btnX, btnY, btnWidth, btnHeight, 10, 10);
        
        // Button border
        g.setColor(Theme.BORDER);
        g.drawRoundRect(btnX, btnY, btnWidth - 1, btnHeight - 1, 10, 10);
        
        // Button text - manually centered
        g.setColor(Theme.USER_TEXT);
        g.drawString(btnText, centerX - btnTextWidth/2, btnY + (btnHeight - btnTextHeight)/2, Graphics.TOP | Graphics.LEFT);
        
        // Hint text
        g.setColor(Theme.MUTED);
        g.setFont(Theme.mono());
        String hintText = "Press Fire to skip";
        int hintWidth = g.getFont().stringWidth(hintText);
        g.drawString(hintText, centerX - hintWidth/2, btnY + btnHeight + 20, Graphics.TOP | Graphics.LEFT);
        
        // Progress bar
        long elapsed = System.currentTimeMillis() - phaseStartTime;
        int progress = (int)(elapsed * 100 / PHASE1_DURATION);
        if (progress > 100) progress = 100;
        
        g.setColor(Theme.MUTED);
        g.fillRect(centerX - 100, h - 30, 200, 4);
        g.setColor(Theme.ACCENT);
        g.fillRect(centerX - 100, h - 30, progress * 2, 4);
    }
    
    // ---- Phase 2: App Logo with Name ----
    
    /** Linearly interpolates each RGB channel between two 0xRRGGBB colors. t is 0..255. */
    private static int lerpColor(int from, int to, int t) {
        int fr = (from >> 16) & 0xFF, fg = (from >> 8) & 0xFF, fb = from & 0xFF;
        int tr = (to >> 16) & 0xFF, tg = (to >> 8) & 0xFF, tb = to & 0xFF;
        int r = fr + (tr - fr) * t / 255;
        int g = fg + (tg - fg) * t / 255;
        int b = fb + (tb - fb) * t / 255;
        return (r << 16) | (g << 8) | b;
    }
    
    private void drawPhase2(Graphics g, int w, int h) {
        int centerX = w / 2;
        int centerY = h / 2 - 20;
        
        // Draw app logo
        if (appLogo != null) {
            int imgW = appLogo.getWidth();
            int imgH = appLogo.getHeight();
            
            // Scale down if too large
            if (imgW > w * 0.7 || imgH > h * 0.4) {
                float scale = Math.min((float)(w * 0.7) / imgW, (float)(h * 0.4) / imgH);
                imgW = (int)(imgW * scale);
                imgH = (int)(imgH * scale);
            }
            g.drawImage(appLogo, centerX - imgW/2, centerY - imgH/2, Graphics.TOP | Graphics.LEFT);
        } else {
            // Fallback - draw a stylized logo
            g.setColor(Theme.ACCENT);
            g.setFont(Theme.monoBold());
            
            // Draw a simple circle with "U" in it
            int radius = 50;
            g.fillArc(centerX - radius, centerY - radius, radius * 2, radius * 2, 0, 360);
            g.setColor(Theme.BG);
            g.fillArc(centerX - radius + 4, centerY - radius + 4, (radius - 4) * 2, (radius - 4) * 2, 0, 360);
            g.setColor(Theme.ACCENT);
            String fallbackText = "U";
            int fw = g.getFont().stringWidth(fallbackText);
            g.drawString(fallbackText, centerX - fw/2, centerY - 10, Graphics.TOP | Graphics.LEFT);
        }
        
        // Draw app name with animation - FIXED: Proper anchoring
        g.setFont(Theme.monoBold());
        int nameY = centerY + 85;
        
        // Real fade-in: interpolate each RGB channel from BG toward ACCENT.
        // The previous "(alpha << 24) | rgb" approach did nothing visually -
        // Graphics.setColor(int) in MIDP/LCDUI takes RGB only, there is no
        // alpha channel or blending, so the color was always plain ACCENT
        // for the entire fade duration.
        long elapsed = System.currentTimeMillis() - phaseStartTime;
        int fadeMs = 500;
        int t = (int) Math.min(255, elapsed * 255 / fadeMs); // 0..255 fade progress
        g.setColor(lerpColor(Theme.BG, Theme.ACCENT, t));
        
        int nameWidth = g.getFont().stringWidth(appName);
        g.drawString(appName, centerX - nameWidth/2, nameY, Graphics.TOP | Graphics.LEFT);
        
        // Subtitle
        g.setColor(Theme.MUTED_BRIGHT);
        g.setFont(Theme.mono());
        String subtitle = "Your RMS Offline AI";
        int subWidth = g.getFont().stringWidth(subtitle);
        g.drawString(subtitle, centerX - subWidth/2, nameY + 30, Graphics.TOP | Graphics.LEFT);
        
        // Version
        g.setColor(Theme.MUTED);
        String versionText = VERSION;
        int versionWidth = g.getFont().stringWidth(versionText);
        g.drawString(versionText, centerX - versionWidth/2, nameY + 48, Graphics.TOP | Graphics.LEFT);
        
        // Progress bar
        int progress = (int)(elapsed * 100 / PHASE2_DURATION);
        if (progress > 100) progress = 100;
        
        g.setColor(Theme.MUTED);
        g.fillRect(centerX - 100, h - 30, 200, 4);
        g.setColor(Theme.ACCENT);
        g.fillRect(centerX - 100, h - 30, progress * 2, 4);
    }
    
    // ---- Phase 3: Loading Animation ----
    
    private void drawPhase3(Graphics g, int w, int h) {
        int centerX = w / 2;
        int centerY = h / 2 - 20;
        
        // Draw loading animation - spinning circle
        long elapsed = System.currentTimeMillis() - phaseStartTime;
        int rotation = (int)(elapsed / 50) % 360;
        
        int radius = 30;
        int numSegments = 12;
        
        for (int i = 0; i < numSegments; i++) {
            int angle = (i * 30 + rotation) % 360;
            double rad = Math.toRadians(angle);
            int x = centerX + (int)(radius * Math.cos(rad));
            int y = centerY + (int)(radius * Math.sin(rad));
            
            int size = 4 + (i % 4);
            int brightness = 255 - (i * 255 / numSegments);
            g.setColor(brightness << 16 | brightness << 8 | brightness);
            g.fillArc(x - size/2, y - size/2, size, size, 0, 360);
        }
        
        // Loading text
        g.setColor(Theme.MUTED_BRIGHT);
        g.setFont(Theme.mono());
        String loadingText = "Loading...";
        int loadWidth = g.getFont().stringWidth(loadingText);
        g.drawString(loadingText, centerX - loadWidth/2, centerY + radius + 30, Graphics.TOP | Graphics.LEFT);
        
        // Custom AI phrase
        g.setColor(Theme.ACCENT);
        g.setFont(Theme.monoBold());
        String currentPhrase = (String) loadingPhrases.elementAt(currentPhraseIndex);
        int phraseWidth = g.getFont().stringWidth(currentPhrase);
        g.drawString(currentPhrase, centerX - phraseWidth/2, centerY + radius + 60, Graphics.TOP | Graphics.LEFT);
        
        // Animated dots
        String dots = "";
        for (int i = 0; i < dotCount; i++) {
            dots += ".";
        }
        g.setColor(Theme.MUTED);
        g.setFont(Theme.mono());
        int dotsWidth = g.getFont().stringWidth(dots);
        g.drawString(dots, centerX + phraseWidth/2 + 5, centerY + radius + 60, Graphics.TOP | Graphics.LEFT);
        
        // Progress bar
        int progress = Math.min(100, (currentPhraseIndex * 100) / (loadingPhrases.size() - 1) + 
                                 (dotCount * 100 / (MAX_DOTS * (loadingPhrases.size() - 1))));
        if (loadingComplete) progress = 100;
        
        g.setColor(Theme.MUTED);
        g.fillRect(centerX - 100, h - 30, 200, 4);
        g.setColor(Theme.ACCENT);
        g.fillRect(centerX - 100, h - 30, progress * 2, 4);
        
        // Percentage text
        g.setColor(Theme.MUTED_BRIGHT);
        g.setFont(Theme.mono());
        String percentText = progress + "%";
        int percentWidth = g.getFont().stringWidth(percentText);
        g.drawString(percentText, centerX - percentWidth/2, h - 40, Graphics.TOP | Graphics.LEFT);
    }
    
    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        
        if (currentPhase == PHASE_VENDOR) {
            if (action == Canvas.FIRE || keyCode == Canvas.KEY_NUM5) {
                buttonPressed = true;
                // Immediately advance to phase 2
                advanceToPhase2();
            }
        } else if (currentPhase == PHASE_LOADING && loadingComplete) {
            // If the phrase animation has cycled through, pressing any key goes to main menu
            finishSplashAndHandOff();
        }
    }
    
    public void commandAction(Command c, Displayable d) {
        if (c == skipCmd) {
            finishSplashAndHandOff();
        } else if (c == exitCmd) {
            midlet.exit();
        }
    }

    /**
     * The one place this screen ever leaves itself. Cancels the animation
     * timer and hands off to mainMenu, then - only at this point, genuinely
     * after the splash is finished rather than during any of its phases -
     * tells the MIDlet to start AIManager's real (possibly slow, possibly
     * permission-prompting) load in the background. See goToMainMenu()'s
     * comment in UniverseAI for why that ordering matters.
     */
    private void finishSplashAndHandOff() {
        if (animationTimer != null) {
            animationTimer.cancel();
        }
        midlet.getDisplay().setCurrent(mainMenu);
        midlet.startAIManagerLoad();
    }
    
    protected void hideNotify() {
        // Clean up when screen is hidden
        if (animationTimer != null) {
            animationTimer.cancel();
            animationTimer = null;
        }
    }
}