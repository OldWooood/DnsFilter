package android.util;

/**
 * JVM-test-only no-op replacement for the android.jar stub methods used by AppLog.
 * Device builds never include this source set; Android framework calls such as clocks
 * remain unshadowed so unit tests cannot silently depend on default return values.
 */
public final class Log {
    private Log() {
    }

    public static int d(String tag, String message) {
        return 0;
    }

    public static int e(String tag, String message) {
        return 0;
    }

    public static int e(String tag, String message, Throwable throwable) {
        return 0;
    }

    public static int w(String tag, String message) {
        return 0;
    }

    public static boolean isLoggable(String tag, int level) {
        return false;
    }
}
