package dev.utkats;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.util.WeakHashMap;

final class HandleTiming {
    private static final int HOLD_MS = 220;
    private static final int SHOW_PRESS_MS = 90;
    private static final int PRE_LONG_PRESS = 4;
    private final Class<?> handle;
    private final Field currentDetector;
    private final Field oldDetector;
    private final Field left;
    private final Field hold;
    private final Field show;
    private final Field handler;
    private final WeakHashMap<View, Long> holds = new WeakHashMap<>();

    HandleTiming(Class<?> handle) throws ReflectiveOperationException {
        this.handle = handle;
        currentDetector = field(handle, "mGestureDetector");
        oldDetector = field(handle, "mGestureDetectorOld");
        left = field(handle, "viewScreenLeft");
        Class<?> detector = currentDetector.getType();
        hold = field(detector, "mLongPressThreshold");
        show = field(detector, "mShowPressThresholds");
        handler = field(detector, "mHandler");
    }

    void install(XposedModule module, LaunchRequest launch) throws ReflectiveOperationException {
        Runnable prime = launch::prewarmHold;
        var touch = handle.getDeclaredMethod("handleValidTouchEvent", MotionEvent.class);
        module.hook(touch).setExceptionMode(XposedModule.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View view = (View) chain.getThisObject();
            MotionEvent event = (MotionEvent) chain.getArg(0);
            int action = event.getActionMasked();
            if (action != MotionEvent.ACTION_MOVE) view.removeCallbacks(prime);
            else if (holds.containsKey(view)) {
                Object detector = currentDetector.get(view);
                if (detector == null || !(handler.get(detector) instanceof Handler queue)
                        || !queue.hasMessages(PRE_LONG_PRESS)) view.removeCallbacks(prime);
            }
            if (action == MotionEvent.ACTION_DOWN) {
                holds.remove(view);
                int x = left.getInt(view);
                if (launch.isEnabled() && event.getX() >= x && event.getX() <= x + view.getWidth()
                        && UtkaModule.allowed(view.getContext())) {
                    holds.put(view, event.getDownTime());
                    launch.handleDown = event.getDownTime();
                }
            } else if (action != MotionEvent.ACTION_MOVE) {
                holds.remove(view);
            }
            if (!holds.containsKey(view)) return chain.proceed();
            Object result;
            // Keep ColorOS's own touch slop, multi-touch cancellation and stock fallback.
            try (var current = new Thresholds(currentDetector.get(view));
                 var old = new Thresholds(oldDetector.get(view))) {
                result = chain.proceed();
                if (action == MotionEvent.ACTION_DOWN) {
                    current.movePreLongPress(event.getDownTime());
                    old.movePreLongPress(event.getDownTime());
                    view.postDelayed(prime, SHOW_PRESS_MS);
                }
            }
            return result;
        });
        Log.i("UtkaTS", "Circle to Search hold set to " + HOLD_MS + " ms on the bottom handle");
    }

    private final class Thresholds implements AutoCloseable {
        private final Object detector;
        private final int originalHold;
        private final int originalShow;

        Thresholds(Object detector) throws IllegalAccessException {
            this.detector = detector;
            originalHold = detector == null ? 0 : hold.getInt(detector);
            originalShow = detector == null ? 0 : show.getInt(detector);
            if (detector != null) {
                hold.setInt(detector, Math.min(HOLD_MS, originalHold));
                try {
                    show.setInt(detector, Math.min(SHOW_PRESS_MS, originalShow));
                } catch (IllegalAccessException e) {
                    hold.setInt(detector, originalHold);
                    throw e;
                }
            }
        }

        void movePreLongPress(long downTime) throws IllegalAccessException {
            if (detector != null && handler.get(detector) instanceof Handler queue
                    && queue.hasMessages(PRE_LONG_PRESS)) {
                queue.removeMessages(PRE_LONG_PRESS);
                queue.sendEmptyMessageAtTime(PRE_LONG_PRESS, Math.max(SystemClock.uptimeMillis(), downTime + 135));
            }
        }

        @Override public void close() throws IllegalAccessException {
            if (detector != null) {
                hold.setInt(detector, originalHold);
                show.setInt(detector, originalShow);
            }
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
