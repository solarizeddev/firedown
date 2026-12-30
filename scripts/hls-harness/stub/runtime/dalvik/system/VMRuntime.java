package dalvik.system;
/** Harness stub: ART's runtime hooks are native. */
public final class VMRuntime {
  private static final VMRuntime R = new VMRuntime();
  public static VMRuntime getRuntime() { return R; }
  public static boolean is64BitAbi(String abi) { return true; }
  public boolean is64Bit() { return true; }
  public Object newUnpaddedArray(Class<?> c, int n) { return java.lang.reflect.Array.newInstance(c, n); }
  public Object newNonMovableArray(Class<?> c, int n) { return java.lang.reflect.Array.newInstance(c, n); }
  public long addressOf(Object o) { return 0; }
  public int getTargetSdkVersion() { return 34; }
}
