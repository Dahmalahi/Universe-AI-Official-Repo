package com.universeai;

import javax.microedition.lcdui.Image;

/**
 * Result of AIManager.process() / PluginManager.execute().
 *
 * Normally just text, like before. But a plugin can now `return` a JSImage from
 * its JS (see JSEngine's pixel drawing API: newImage/setPixel/fillRect/etc.) -
 * when that happens the result also carries a real on-screen Image plus the
 * persisted text encoding for it (imageData), since Storage/RMS are String-only
 * and need something they can save and reload across app restarts.
 *
 * `source` is a routing tag - "llm", "chat", "builtin:calculate", "plugin:weather",
 * "knowledge", "system" - used only to know which path produced a reply, so a
 * thumbs up/down on it can adjust RLFeedback for the right thing next time.
 */
public class AIResult {
    public final String text;
    public final Image image;       // null if this result has no image
    public final String imageData;  // ImageCodec-encoded pixels, null if no image
    public final String source;     // routing/feedback tag, see class comment

    public AIResult(String text) {
        this(text, null, null, "offline");
    }

    public AIResult(String text, String source) {
        this(text, null, null, source);
    }

    public AIResult(String text, Image image, String imageData) {
        this(text, image, imageData, "offline");
    }

    public AIResult(String text, Image image, String imageData, String source) {
        this.text = text;
        this.image = image;
        this.imageData = imageData;
        this.source = source;
    }
}
