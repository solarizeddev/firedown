package okhttp3;
import java.io.*;
public class ResponseBody implements Closeable {
    private final byte[] data;
    private final int breakAt;   // the stream fails after this many bytes (-1: never)
    public ResponseBody(byte[] d){ this(d, -1); }
    public ResponseBody(byte[] d, int breakAt){ data = d; this.breakAt = breakAt; }
    public InputStream byteStream(){
        if (breakAt < 0) return new ByteArrayInputStream(data);
        return new FilterInputStream(new ByteArrayInputStream(data, 0, Math.min(breakAt, data.length))) {
            @Override public int read() throws IOException { int r = super.read(); if (r < 0) throw new IOException("Connection reset"); return r; }
            @Override public int read(byte[] b, int o, int l) throws IOException { int r = super.read(b, o, l); if (r < 0) throw new IOException("Connection reset"); return r; }
        };
    }
    public byte[] bytes(){ return data; }
    public long contentLength(){ return data.length; }
    public String string(){ return new String(data); }
    public void close(){}
}
