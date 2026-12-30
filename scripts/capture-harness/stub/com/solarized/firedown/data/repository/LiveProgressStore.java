package com.solarized.firedown.data.repository;
import java.util.HashMap;
import java.util.Map;
/** Test stand-in: a running download's progress by row id. */
public class LiveProgressStore {
  public static final class Live { public final int percent; public final long bytes; public final boolean live;
    public Live(int percent, long bytes, boolean live) { this.percent = percent; this.bytes = bytes; this.live = live; } }
  private final Map<Integer, Live> map = new HashMap<>();
  public void put(int uid, Live v) { map.put(uid, v); } public Live get(int uid) { return map.get(uid); }
}
