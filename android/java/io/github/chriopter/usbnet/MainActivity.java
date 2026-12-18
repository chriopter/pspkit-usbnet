package io.github.chriopter.usbnet;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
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

    private static final int BG = 0xFF0F1216;
    private static final int CARD = 0xFF1A1F25;
    private static final int TEXT = 0xFFE8ECF0;
    private static final int MUTED = 0xFF8A949E;
    private static final int GREEN = 0xFF4ADE80;
    private static final int AMBER = 0xFFFBBF24;
    private static final int RED = 0xFFF87171;

    private GradientDrawable dot;

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable rounded(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);

        // The outer frame takes the system bars' insets, the inner one the margins.
        FrameLayout frame = new FrameLayout(this);
        frame.setFitsSystemWindows(true);
        frame.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(20));
        frame.addView(root);

        // Header: icon, name, version.
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(getApplicationInfo().icon);
        icon.setBackground(rounded(CARD, 12));
        icon.setClipToOutline(true);
        header.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(dp(14), 0, 0, 0);
        TextView title = text("USBNet", 22, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        names.addView(title);
        names.addView(text("PSP online over USB \u00b7 " + BuildConfig.VERSION, 13, MUTED));
        header.addView(names);
        root.addView(header);

        // Status: a coloured dot and one line.
        LinearLayout card = new LinearLayout(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(rounded(CARD, 16));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        View d = new View(this);
        dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(AMBER);
        d.setBackground(dot);
        card.addView(d, new LinearLayout.LayoutParams(dp(12), dp(12)));
        status = text("", 17, TEXT);
        status.setPadding(dp(14), 0, 0, 0);
        card.addView(status);
        LinearLayout.LayoutParams cardAt = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardAt.topMargin = dp(24);
        root.addView(card, cardAt);

        // Steps.
        TextView steps = text("1  Connect the PSP with an OTG adapter\n"
                + "2  On the PSP, connect with \u201cHi-Speed USB\u201d\n"
                + "3  Keep this app open while you play", 14, MUTED);
        steps.setLineSpacing(dp(6), 1f);
        steps.setPadding(dp(4), dp(16), 0, dp(24));
        root.addView(steps);

        // The event log.
        TextView logTitle = text("EVENT LOG", 11, MUTED);
        logTitle.setLetterSpacing(0.12f);
        logTitle.setPadding(dp(4), 0, 0, dp(8));
        root.addView(logTitle);
        scroll = new ScrollView(this);
        scroll.setBackground(rounded(CARD, 16));
        scroll.setPadding(dp(14), dp(12), dp(14), dp(12));
        scroll.setClipToPadding(false);
        log = text("", 11, MUTED);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(frame);

        IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(detached, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(detached, f);
        }
        Native.start();
        // For screenshots without a PSP: adb shell am start ... --ez demo true
        if (getIntent().getBooleanExtra("demo", false)) {
            logNext = Long.MAX_VALUE;
            log.append(colour(DEMO));
        }
    }

    private static final String DEMO =
            "    0.000 pspkit-usbnet 1.1.0-rc.1 (Android): gateway 10.77.0.1/24, client 10.77.0.2\n"
            + "    0.014 usb: waiting for the device: no PSP (054c:01c9) on USB\n"
            + "    4.210 usb: device handed over (file descriptor 87)\n"
            + "    4.233 PSP-2000 | usb: device found (interface 0, in 0x81 out 0x02, max packet 512)\n"
            + "    6.102 PSP-2000 | dhcp: lease 10.77.0.2/24 to 02:50:53:50:00:01 for 86400 s\n"
            + "    9.051 PSP-2000 | dns: 10.77.0.2:58665 asks for fj00.psp.update.playstation.org\n"
            + "   11.052 PSP-2000 | dns: no answer for fj00.psp.update.playstation.org from 1.1.1.1:53 yet, asking this computer's own resolver\n"
            + "   11.090 PSP-2000 | dns: this computer's own resolver answers where 1.1.1.1:53 does not\n"
            + "   11.402 PSP-2000 | tcp: 10.77.0.2:49152 -> 23.45.67.89:80 open\n";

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
        log.append(colour("          app: " + text + "\n"));
    }

    private static final int DIM = 0xFF5C6670;
    private static final int BLUE = 0xFF7DD3FC;

    /** What a log line means, by its words: trouble, waiting, done, or plain. */
    private static int lineColour(String l) {
        String s = l.toLowerCase();
        if (s.contains("cannot") || s.contains("failed") || s.contains("unanswered") || s.contains("lost")
                || s.contains("not a psp") || s.contains("stopped") || s.contains("refused") || s.contains("error")) {
            return RED;
        }
        if (s.contains("waiting") || s.contains("no answer") || s.contains("asking") || s.contains("asked")
                || s.contains("not answered") || s.contains("hands the psp over")) {
            return AMBER;
        }
        if (s.contains("lease ") || s.contains("device found") || s.contains("answers where")
                || s.contains("handed over") || s.contains("works again")) {
            return GREEN;
        }
        if (s.contains("dns:") || s.contains("tcp:") || s.contains("udp:")) {
            return BLUE;
        }
        return TEXT;
    }

    /** Lines coloured by meaning; the time in front of each dimmed. */
    private static CharSequence colour(String lines) {
        SpannableStringBuilder b = new SpannableStringBuilder();
        for (String l : lines.split("\n")) {
            int at = b.length();
            b.append(l).append('\n');
            int time = Math.min(10, l.length());
            b.setSpan(new ForegroundColorSpan(DIM), at, at + time, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setSpan(new ForegroundColorSpan(lineColour(l)), at + time, at + l.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return b;
    }

    private void refresh() {
        String now = Native.status();
        if (logNext == Long.MAX_VALUE) {
            now = "Online: 12.4 MB down, 0.3 MB up, 2 connections";
        }
        status.setText(now);
        dot.setColor(now.startsWith("Online") || now.startsWith("Connected") ? GREEN
                : now.startsWith("Stopped") || now.contains("cannot") || now.contains("no access") ? RED : AMBER);
        if (logNext == Long.MAX_VALUE) {
            return;
        }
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
        log.append(colour(lines));
        CharSequence all = log.getText();
        if (all.length() > KEPT_CHARS) {
            log.setText(all.subSequence(all.length() - KEPT_CHARS / 2, all.length()));
        }
        if (atEnd) {
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        }
    }
}
