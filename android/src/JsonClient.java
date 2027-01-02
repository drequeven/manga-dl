package dev.g000sha256.tdl.internal;

// ABI of tdl-coroutines-android 20.0.0. JNI resolves this class and callback by name.
public final class JsonClient {
    static { System.loadLibrary("tdjsonjava"); }
    public interface LogMessageHandler { void onLogMessage(int level, String message); }
    public native int createClientId();
    public native void send(int clientId, String request);
    public native String receive(double timeout);
    public native String execute(String request);
    public native void setLogMessageHandler(int level, LogMessageHandler handler);
}
