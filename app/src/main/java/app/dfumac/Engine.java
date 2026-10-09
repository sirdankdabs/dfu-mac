package app.dfumac;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.ParcelFileDescriptor;
import android.util.Log;

/** JNI bindings for libdfuengine.so (idevicerestore + usbmuxd + libirecovery + patched libusb). */
final class Engine {
    private static final String TAG = "DfuEngine";

    static {
        System.loadLibrary("dfuengine");
    }

    interface Listener {
        void onLog(String line);
        void onProgress(int step, double progress);
    }

    static volatile UsbManager usbManager;
    static volatile Listener listener;

    static native void nativeInit(String filesDir, String cacheDir);
    static native int nativeDeviceAttached(int bus, int addr);
    static native void nativeDeviceDetached(int bus, int addr);
    /** JSON with the info of the device in DFU/recovery mode, or null. */
    static native String nativeQueryDevice();
    /** Blocks until done; 0 = success. dryRun: checks everything without sending anything to the Mac. */
    static native int nativeRestore(String ipswPath, String cacheDir, boolean erase, boolean dryRun);

    static String deviceName(int bus, int addr) {
        return String.format(java.util.Locale.US, "/dev/bus/usb/%03d/%03d", bus, addr);
    }

    /**
     * Called from libusb (native threads) whenever it needs to open the device.
     * Each call opens a new connection, so every libusb handle gets its own usbfs file.
     * We return a dup of the fd and close the Java object.
     */
    @SuppressWarnings("unused")
    static int openUsbFd(int bus, int addr) {
        UsbManager usb = usbManager;
        if (usb == null) return -1;
        UsbDevice device = usb.getDeviceList().get(deviceName(bus, addr));
        if (device == null || !usb.hasPermission(device)) return -1;
        UsbDeviceConnection conn = usb.openDevice(device);
        if (conn == null) return -1;
        try {
            return ParcelFileDescriptor.fromFd(conn.getFileDescriptor()).detachFd();
        } catch (Exception e) {
            Log.w(TAG, "dup of USB fd failed", e);
            return -1;
        } finally {
            conn.close();
        }
    }

    @SuppressWarnings("unused")
    static void onLog(String line) {
        Listener l = listener;
        if (l != null) l.onLog(line);
    }

    @SuppressWarnings("unused")
    static void onProgress(int step, double progress) {
        Listener l = listener;
        if (l != null) l.onProgress(step, progress);
    }

    private Engine() {}
}
