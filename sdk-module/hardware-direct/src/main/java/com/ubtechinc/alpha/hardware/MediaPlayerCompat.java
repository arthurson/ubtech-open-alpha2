package com.ubtechinc.alpha.hardware;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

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
                    Looper mine = Looper.myLooper();
                    return mine != null ? mine : Looper.getMainLooper();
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

        static void attach(MediaPlayer mp, Context context) {
            if (mp == null || context == null || ANCHOR_CLASS == null
                    || CONTROLLER_CTOR == null || GET_TIME_PROVIDER == null
                    || SET_SUBTITLE_ANCHOR == null) {
                return;
            }
            try {
                // SubtitleController dereferences CaptioningManager from the context.
                if (context.getSystemService(Context.CAPTIONING_SERVICE) == null) {
                    return;
                }
                Object timeProvider = GET_TIME_PROVIDER.invoke(mp);
                if (timeProvider == null) return;
                Object controller = CONTROLLER_CTOR.newInstance(context, timeProvider, mp);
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
