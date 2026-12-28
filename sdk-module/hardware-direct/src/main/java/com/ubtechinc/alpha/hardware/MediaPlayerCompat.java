package com.ubtechinc.alpha.hardware;

import android.content.Context;
import android.content.ContextWrapper;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Shared MediaPlayer create/release compat for the Alpha2 Android 5.1 ROM.
 *
 * <p>Create: attaches a placeholder hidden {@code SubtitleController} through reflection
 * so framework {@code scanInternalSubtitleTracks()} during prepare/prepareAsync does not
 * log {@code E MediaPlayer: Should have subtitle controller already set} for audio-only
 * playback. Any reflection/attach failure is ignored and returns a normal player.
 *
 * <p>Release: {@code release()} is valid in every state (including PREPARING) and must
 * not be preceded by {@code stop()} (stopping in PREPARING logs
 * {@code E MediaPlayer: stop called in state 4} plus {@code error (-38, 0)}). Pending
 * callbacks on the player's own EventHandler are drained before/after release to avoid
 * {@code W MediaPlayer: mediaplayer went away with unhandled events}.
 *
 * <p>Callers hold their own locks; this class is stateless and does not synchronize.
 */
public final class MediaPlayerCompat {
    private MediaPlayerCompat() {}

    /** Create a MediaPlayer with the subtitle-controller placeholder attached. */
    public static MediaPlayer create(Context context) {
        MediaPlayer p = new MediaPlayer();
        SubtitleCompat.attach(p, resolveContext(context));
        return p;
    }

    /** Same as {@link #create(Context)} using the process Application from ActivityThread. */
    public static MediaPlayer create() {
        return create(null);
    }

    /** Release safely (null allowed), draining the player's pending framework callbacks. */
    public static void release(MediaPlayer p) {
        if (p == null) return;
        drainEvents(p);
        try {
            p.release();
        } catch (Throwable ignored) {
            // already released / invalid
        }
        drainEvents(p);
    }

    private static Context resolveContext(Context context) {
        if (context != null) {
            try {
                Context app = context.getApplicationContext();
                return app != null ? app : context;
            } catch (Throwable ignored) {
                return context;
            }
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object app = currentApplication.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void drainEvents(MediaPlayer p) {
        if (p == null) return;
        Field f = EventHandlerField.FIELD;
        if (f == null) return;
        try {
            Object h = f.get(p);
            if (h instanceof Handler) {
                ((Handler) h).removeCallbacksAndMessages(null);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Cached reflection for android.media.MediaPlayer#mEventHandler (API 19 and 22). */
    private static final class EventHandlerField {
        static final Field FIELD = find();

        private static Field find() {
            try {
                Field f = MediaPlayer.class.getDeclaredField("mEventHandler");
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * Cached reflection for hidden SubtitleController APIs:
     * MediaPlayer.getMediaTimeProvider(), SubtitleController(Context, MediaTimeProvider,
     * Listener), and MediaPlayer.setSubtitleAnchor(SubtitleController, Anchor).
     * MediaPlayer itself implements SubtitleController.Listener.
     */
    private static final class SubtitleCompat {
        static final Class<?> ANCHOR_CLASS;
        static final Constructor<?> CONTROLLER_CTOR;
        static final Method GET_TIME_PROVIDER;
        static final Method SET_SUBTITLE_ANCHOR;
        private static final Object CAPTIONING_LOCK = new Object();
        private static volatile Object sCaptioningManager;

        static {
            Class<?> anchorClass = null;
            Constructor<?> ctor = null;
            Method getTimeProvider = null;
            Method setSubtitleAnchor = null;
            try {
                Class<?> controllerClass = Class.forName("android.media.SubtitleController");
                anchorClass = Class.forName("android.media.SubtitleController$Anchor");
                Class<?> listenerClass = Class.forName("android.media.SubtitleController$Listener");
                Class<?> timeProviderClass = Class.forName("android.media.MediaTimeProvider");
                if (!anchorClass.isInterface()) {
                    anchorClass = null;
                } else {
                    ctor = controllerClass.getDeclaredConstructor(
                            Context.class, timeProviderClass, listenerClass);
                    ctor.setAccessible(true);
                    getTimeProvider = MediaPlayer.class.getDeclaredMethod("getMediaTimeProvider");
                    getTimeProvider.setAccessible(true);
                    setSubtitleAnchor = MediaPlayer.class.getDeclaredMethod(
                            "setSubtitleAnchor", controllerClass, anchorClass);
                    setSubtitleAnchor.setAccessible(true);
                }
            } catch (Throwable ignored) {
            }
            ANCHOR_CLASS = anchorClass;
            CONTROLLER_CTOR = ctor;
            GET_TIME_PROVIDER = getTimeProvider;
            SET_SUBTITLE_ANCHOR = setSubtitleAnchor;
        }

        private static final InvocationHandler ANCHOR_HANDLER = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                if ("getSubtitleLooper".equals(name)) {
                    Looper main = Looper.getMainLooper();
                    return main != null ? main : Looper.myLooper();
                }
                if ("setSubtitleWidget".equals(name)) {
                    return null;
                }
                if ("equals".equals(name)) {
                    return args != null && args.length == 1 && proxy == args[0];
                }
                if ("hashCode".equals(name)) {
                    return System.identityHashCode(proxy);
                }
                if ("toString".equals(name)) {
                    return "Alpha2SubtitleAnchor";
                }
                return null;
            }
        };

        /**
         * Android 5.1.1 {@code SubtitleController(Context, ...)} calls
         * {@code context.getSystemService("captioning")}, whose ServiceFetcher constructs
         * {@code CaptioningManager} with {@code new Handler()}. On a thread without a
         * Looper (e.g. HttpServer worker / action worker) that throws, so attach used to
         * fail silently and the framework logged "Should have subtitle controller already
         * set" on prepare(). Build the real manager once on a private looper thread and
         * inject it through a ContextWrapper; attach then works synchronously on any thread.
         */
        private static Object getCaptioningManager(Context context) {
            Object cm = sCaptioningManager;
            if (cm != null) return cm;
            synchronized (CAPTIONING_LOCK) {
                if (sCaptioningManager != null) return sCaptioningManager;
                final Context app;
                try {
                    Context a = context.getApplicationContext();
                    app = a != null ? a : context;
                } catch (Throwable ignored) {
                    return null;
                }
                final Object[] out = new Object[1];
                final CountDownLatch ready = new CountDownLatch(1);
                Thread t = new Thread("alpha2-captioning") {
                    @Override public void run() {
                        boolean prepared = false;
                        try {
                            Looper.prepare();
                            prepared = true;
                            Class<?> cls = Class.forName(
                                    "android.view.accessibility.CaptioningManager");
                            Constructor<?> ctor = cls.getDeclaredConstructor(Context.class);
                            ctor.setAccessible(true);
                            out[0] = ctor.newInstance(app);
                        } catch (Throwable ignored) {
                        } finally {
                            ready.countDown();
                        }
                        if (prepared && out[0] != null) {
                            try {
                                Looper.loop();
                            } catch (Throwable ignored) {
                            }
                        } else if (prepared) {
                            Looper me = Looper.myLooper();
                            if (me != null) me.quit();
                        }
                    }
                };
                t.setDaemon(true);
                t.start();
                try {
                    if (!ready.await(1000, TimeUnit.MILLISECONDS)) return null;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                sCaptioningManager = out[0];
                return out[0];
            }
        }

        private static final class SubtitleContext extends ContextWrapper {
            private final Object captioningManager;

            SubtitleContext(Context base, Object captioningManager) {
                super(base);
                this.captioningManager = captioningManager;
            }

            @Override public Object getSystemService(String name) {
                if ("captioning".equals(name) && captioningManager != null) {
                    return captioningManager;
                }
                return super.getSystemService(name);
            }
        }

        static void attach(MediaPlayer mp, Context context) {
            if (mp == null || context == null || ANCHOR_CLASS == null
                    || CONTROLLER_CTOR == null || GET_TIME_PROVIDER == null
                    || SET_SUBTITLE_ANCHOR == null) {
                return;
            }
            try {
                Object captioning = getCaptioningManager(context);
                if (captioning == null) return;
                Object timeProvider = GET_TIME_PROVIDER.invoke(mp);
                if (timeProvider == null) return;
                Context controllerContext = new SubtitleContext(context, captioning);
                Object controller = CONTROLLER_CTOR.newInstance(controllerContext, timeProvider, mp);
                ClassLoader loader = ANCHOR_CLASS.getClassLoader();
                if (loader == null) {
                    // Bootstrap interfaces report a null loader; define the proxy in
                    // the app loader (whose parent is bootstrap) instead.
                    loader = MediaPlayerCompat.class.getClassLoader();
                }
                Object anchor = Proxy.newProxyInstance(
                        loader,
                        new Class<?>[] { ANCHOR_CLASS },
                        ANCHOR_HANDLER);
                SET_SUBTITLE_ANCHOR.invoke(mp, controller, anchor);
            } catch (Throwable ignored) {
                // Keep old framework behavior; never affect playback.
            }
        }
    }
}
