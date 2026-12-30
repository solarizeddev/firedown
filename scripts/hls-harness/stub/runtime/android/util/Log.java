package android.util;
/** Harness stub: the framework's Log writes through native code. */
public final class Log {
  public static final int VERBOSE=2, DEBUG=3, INFO=4, WARN=5, ERROR=6, ASSERT=7;
  static boolean quiet = !Boolean.getBoolean("harness.log");
  private static int p(String l, String t, String m, Throwable e) { if (!quiet) { System.err.println(l+"/"+t+": "+m); if (e!=null) e.printStackTrace(); } return 0; }
  public static int v(String t, String m) { return p("V",t,m,null); }
  public static int v(String t, String m, Throwable e) { return p("V",t,m,e); }
  public static int d(String t, String m) { return p("D",t,m,null); }
  public static int d(String t, String m, Throwable e) { return p("D",t,m,e); }
  public static int i(String t, String m) { return p("I",t,m,null); }
  public static int i(String t, String m, Throwable e) { return p("I",t,m,e); }
  public static int w(String t, String m) { return p("W",t,m,null); }
  public static int w(String t, String m, Throwable e) { return p("W",t,m,e); }
  public static int w(String t, Throwable e) { return p("W",t,"",e); }
  public static int e(String t, String m) { return p("E",t,m,null); }
  public static int e(String t, String m, Throwable e) { return p("E",t,m,e); }
  public static int wtf(String t, String m) { return p("F",t,m,null); }
  public static int wtf(String t, String m, Throwable e) { return p("F",t,m,e); }
  public static boolean isLoggable(String t, int l) { return false; }
  public static String getStackTraceString(Throwable e) { java.io.StringWriter w=new java.io.StringWriter(); if(e!=null) e.printStackTrace(new java.io.PrintWriter(w)); return w.toString(); }
  public static int println(int pr, String t, String m) { return p(""+pr,t,m,null); }
}
