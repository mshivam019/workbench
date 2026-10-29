package id.or.oo.pr.engine;

/** JNI API for the MIT-licensed pr runtime PTY bridge. */
public final class PtyNative {
    static {System.loadLibrary("ptyjni");}
    public static synchronized int[] open(String command,String[] arguments,String[] environment,int rows,int columns){
        int fd=nativeForkPty(command,arguments,environment,rows,columns);
        return new int[]{fd,fd>=0?nativeGetPid():-1};
    }
    public static native int nativeRead(int fd,byte[] buffer,int offset,int length);
    public static native int nativeWrite(int fd,byte[] buffer,int offset,int length);
    public static native int nativeResize(int fd,int rows,int columns);
    public static native int nativeWaitPidBlocking(int pid);
    public static native void nativeClose(int fd);
    private static native int nativeForkPty(String command,String[] arguments,String[] environment,int rows,int columns);
    private static native int nativeGetPid();
    private PtyNative(){}
}
