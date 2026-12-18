package io.github.chriopter.usbnet;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/**
 * One screen: how far the connection is, and the event log. The PSP is
 * looked for every half second; once allowed, it is opened and handed to
 * the gateway. Android asks for permission once per plug-in, or never if
 * "always open with" was ticked when the app was started by plugging in.
 */
public final class MainActivity extends Activity {
    private static final int PSP_VENDOR = 0x054c;
    private static final int PSP_PRODUCT = 0x01c9;
    private static final String PERMISSION = "io.github.chriopter.usbnet.USB_PERMISSION";
    private static final int KEPT_CHARS = 60000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private UsbManager usb;
    private TextView status;
    private TextView log;
    private ScrollView scroll;
    private long logNext;
    /** The device handed over, by name; null while there is none. */
    private String attached;
    /** Connections handed over. Never closed here: the gateway may still use the descriptor. */
    private final List<UsbDeviceConnection> connections = new ArrayList<>();
    private String asked;

    private final BroadcastReceiver detached = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && d.getDeviceName().equals(attached)) {
                attached = null;
                asked = null;
            }
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            look();
            refresh();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);

        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setFitsSystemWindows(true);

        TextView title = new TextView(this);
        title.setText("PSP USBNet " + BuildConfig.VERSION);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(17);
        status.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(status);

        TextView hint = new TextView(this);
        hint.setText("Keep this app open while the PSP is online. Phone and PSP: USB OTG cable or adapter.");
        hint.setTextSize(13);
        hint.setPadding(0, 0, 0, pad / 2);
        root.addView(hint);

        scroll = new ScrollView(this);
        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(detached, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(detached, f);
        }
        Native.start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        look();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(tick);
        unregisterReceiver(detached);
        super.onDestroy();
    }

    private UsbDevice findPsp() {
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == PSP_VENDOR && d.getProductId() == PSP_PRODUCT) {
                return d;
            }
        }
        return null;
    }

    /** Hands a new PSP over, asking for permission first if need be. */
    private void look() {
        UsbDevice d = findPsp();
        if (d == null) {
            attached = null;
            asked = null;
            return;
        }
        if (d.getDeviceName().equals(attached)) {
            return;
        }
        if (!usb.hasPermission(d)) {
            if (!d.getDeviceName().equals(asked)) {
                asked = d.getDeviceName();
                Intent i = new Intent(PERMISSION).setPackage(getPackageName());
                int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, i, flags));
                note("asked Android for access to the PSP (" + d.getDeviceName() + ")");
            }
            return;
        }
        UsbDeviceConnection c = usb.openDevice(d);
        if (c == null) {
            note("Android could not open the PSP (" + d.getDeviceName() + ")");
            attached = d.getDeviceName();
            return;
        }
        connections.add(c);
        attached = d.getDeviceName();
        Native.attach(c.getFileDescriptor());
    }

    private void note(String text) {
        log.append("  app: " + text + "\n");
    }

    private void refresh() {
        status.setText(Native.status());
        String chunk = Native.log(logNext);
        int nl = chunk.indexOf('\n');
        if (nl < 0) {
            return;
        }
        logNext = Long.parseLong(chunk.substring(0, nl));
        String lines = chunk.substring(nl + 1);
        if (lines.isEmpty()) {
            return;
        }
        boolean atEnd = !scroll.canScrollVertically(1);
        log.append(lines);
        CharSequence all = log.getText();
        if (all.length() > KEPT_CHARS) {
            log.setText(all.subSequence(all.length() - KEPT_CHARS / 2, all.length()));
        }
        if (atEnd) {
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        }
    }
}
