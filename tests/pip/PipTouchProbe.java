import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

public final class PipTouchProbe {
    private final Object inputManager;
    private final Method injectMethod;
    private final Method displayMethod;
    private final int displayId;
    private int events;

    private PipTouchProbe(int displayId) throws Exception {
        Class<?> managerClass = Class.forName("android.hardware.input.InputManagerGlobal");
        inputManager = managerClass.getMethod("getInstance").invoke(null);
        injectMethod = managerClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        displayMethod = InputEvent.class.getMethod("setDisplayId", int.class);
        this.displayId = displayId;
    }

    private void send(long downTime, int action, float[] points) throws Exception {
        int count = points.length / 2;
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coordinates[i] = new MotionEvent.PointerCoords();
            coordinates[i].x = points[i * 2];
            coordinates[i].y = points[i * 2 + 1];
            coordinates[i].pressure = 1;
            coordinates[i].size = 1;
        }
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                count, properties, coordinates, 0, 0, 1, 1, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            displayMethod.invoke(event, displayId);
            if (!Boolean.TRUE.equals(injectMethod.invoke(inputManager, event, 2))) {
                throw new IllegalStateException("Input injection rejected at action " + action);
            }
            events++;
        } finally {
            event.recycle();
        }
    }

    private void gesture(float[] start, float[] end, int duration) throws Exception {
        long downTime = SystemClock.uptimeMillis();
        boolean active = false;
        float[] current = start.clone();
        try {
            send(downTime, MotionEvent.ACTION_DOWN, new float[]{start[0], start[1]});
            active = true;
            SystemClock.sleep(60);
            if (start.length == 4) {
                send(downTime, MotionEvent.ACTION_POINTER_DOWN | (1 << 8), start);
                SystemClock.sleep(60);
            }
            int steps = Math.max(1, duration / 16);
            long begin = SystemClock.uptimeMillis();
            for (int step = 1; step <= steps; step++) {
                long deadline = begin + (long) duration * step / steps;
                SystemClock.sleep(Math.max(0, deadline - SystemClock.uptimeMillis()));
                float fraction = step / (float) steps;
                for (int i = 0; i < current.length; i++) {
                    current[i] = start[i] + (end[i] - start[i]) * fraction;
                }
                send(downTime, MotionEvent.ACTION_MOVE, current);
            }
            SystemClock.sleep(100);
            if (start.length == 4) {
                send(downTime, MotionEvent.ACTION_POINTER_UP | (1 << 8), current);
                SystemClock.sleep(16);
            }
            send(downTime, MotionEvent.ACTION_UP, new float[]{end[0], end[1]});
            active = false;
        } finally {
            if (active) {
                send(downTime, MotionEvent.ACTION_CANCEL, current);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException(
                    "displayId tap x y | drag x1 y1 x2 y2 duration | "
                            + "pinch x1 y1 x2 y2 endX1 endY1 endX2 endY2 duration | inspect");
        }
        PipTouchProbe probe = new PipTouchProbe(Integer.parseInt(args[0]));
        String command = args[1];
        if ("inspect".equals(command)) {
            System.out.println("InputManager injection and display routing available");
            return;
        }
        int length = "pinch".equals(command) ? 4 : 2;
        if (!"pinch".equals(command) && !"drag".equals(command) && !"tap".equals(command)) {
            throw new IllegalArgumentException("Unknown gesture " + command);
        }
        int expected = "tap".equals(command) ? 4 : 3 + length * 2;
        if (args.length != expected) {
            throw new IllegalArgumentException("Wrong argument count for " + command);
        }
        float[] start = new float[length];
        float[] end = new float[length];
        for (int i = 0; i < length; i++) {
            start[i] = Float.parseFloat(args[2 + i]);
            end[i] = "tap".equals(command) ? start[i] : Float.parseFloat(args[2 + length + i]);
        }
        int duration = "tap".equals(command) ? 16 : Integer.parseInt(args[args.length - 1]);
        if (duration < 1 || duration > 10000) {
            throw new IllegalArgumentException("Gesture duration must be 1..10000 ms");
        }
        probe.gesture(start, end, duration);
        System.out.println("Injected " + command + " with " + probe.events + " touch events");
    }
}
