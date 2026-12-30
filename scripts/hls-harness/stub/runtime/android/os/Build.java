package android.os;
/** Harness stub: the framework's Build reads system properties through native code. */
public class Build {
  public static final String DEVICE = "harness", FINGERPRINT = "harness", HARDWARE = "harness",
      MANUFACTURER = "harness", MODEL = "harness", BRAND = "harness", PRODUCT = "harness";
  public static final int DEVICE_INITIAL_SDK_INT = 34;
  public static final String[] SUPPORTED_ABIS = {"x86_64"};
  public static class VERSION { public static final int SDK_INT = 34; public static final String RELEASE = "14"; public static final String CODENAME = "REL"; public static final int SDK_INT_FULL = 3400000; }
  public static class VERSION_CODES { public static final int CUR_DEVELOPMENT = 10000; }
}
