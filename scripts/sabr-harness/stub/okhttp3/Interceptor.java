package okhttp3;
import java.io.IOException;
/** Stub: the scripted client never runs interceptors (no real connection). */
public interface Interceptor {
    Response intercept(Chain chain) throws IOException;
    interface Chain {
        Request request();
        Response proceed(Request request) throws IOException;
        Connection connection();
    }
}
