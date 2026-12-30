package android.os;
/** Harness stub: the framework's reads go to native code. */
public class SystemProperties {
  public static String get(String k) { return ""; }
  public static String get(String k, String d) { return d; }
  public static int getInt(String k, int d) { return "ro.build.version.sdk".equals(k) ? 34 : d; }
  public static long getLong(String k, long d) { return d; }
  public static boolean getBoolean(String k, boolean d) { return d; }
}
