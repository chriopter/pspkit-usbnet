package io.github.chriopter.usbnet;

/** The gateway, in libpspkit_usbnet.so (android/rust). */
final class Native {
    static {
        System.loadLibrary("pspkit_usbnet");
    }

    private Native() {}

    /** Starts the gateway once; it waits for attach. */
    static native void start();

    /** The PSP, opened: UsbDeviceConnection.getFileDescriptor(). */
    static native void attach(int fd);

    /** One line: how far the connection is. */
    static native String status();

    /** "NEXT\n" and the log's lines from number from on. */
    static native String log(long from);
}
