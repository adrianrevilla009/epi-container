package dev.epi.controlplane;

import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpUpgradeHandler;
import jakarta.servlet.http.WebConnection;
import java.io.IOException;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A WebSocket between a browser and an app in a workspace, whose bytes are passed on as they are. */
public final class PreviewSocket implements HttpUpgradeHandler {

    private static final Logger log = LoggerFactory.getLogger(PreviewSocket.class);

    private PreviewConnection app;

    void setApp(PreviewConnection app) {
        this.app = app;
    }

    /**
     * Returns once either side has ended. This is a virtual thread, so it can wait. It waits for the app and not for
     * the browser, because Tomcat closes the browser's side only after this returns.
     */
    @Override
    public void init(WebConnection browser) {
        app.waitForever();
        Thread.ofVirtual().name("preview-socket").start(() -> {
            try {
                ServletInputStream in = browser.getInputStream();
                byte[] buffer = new byte[32 * 1024];
                for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                    app.send(Arrays.copyOf(buffer, n));
                }
            } catch (IOException | RuntimeException e) {
                log.debug("A preview's browser is gone", e);
            } finally {
                app.close();
            }
        });
        try (browser) {
            app.copyAll(browser.getOutputStream());
        } catch (Exception e) {
            log.debug("A preview's WebSocket ended", e);
        } finally {
            app.close();
        }
    }

    @Override
    public void destroy() {
        app.close();
    }
}
