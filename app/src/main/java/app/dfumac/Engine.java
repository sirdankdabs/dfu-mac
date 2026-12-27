package app.dfumac;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.util.Locale;

/** libdfuengine.so（idevicerestore + usbmuxd + libirecovery + 打过补丁的 libusb）的 JNI 绑定。 */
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
    /** 处于 DFU 或恢复模式（Recovery）的设备信息 JSON，若无则返回 null。 */
    static native String nativeQueryDevice();
    /** 阻塞直至完成；0 表示成功。dryRun：检查所有环节，但不向 Mac 发送任何内容。 */
    static native int nativeRestore(String ipswPath, String cacheDir, boolean erase, boolean dryRun);

    static String deviceName(int bus, int addr) {
        return String.format(Locale.US, "/dev/bus/usb/%03d/%03d", bus, addr);
    }

    /**
     * 每当 libusb（native 线程）需要打开设备时由其调用。
     * 每次调用都会打开一个新连接，因此每个 libusb 句柄都有自己对应的 usbfs 文件。
     * 我们返回 fd 的副本（dup），并关闭 Java 对象。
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
