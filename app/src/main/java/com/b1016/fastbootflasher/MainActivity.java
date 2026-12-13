package com.b1016.fastbootflasher;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String ACTION_PERMISSION = "com.b1016.fastbootflasher.USB_PERMISSION";
    private static final int REQ_PICK = 1;

    private static final String[] QUICK = {
            "Quick pick...", "boot", "init_boot", "recovery", "vendor_boot", "dtbo", "vbmeta", "vbmeta_system",
            "system", "system_ext", "vendor", "product", "odm", "super", "userdata", "cache", "metadata"};
    private static final String[] SLOTS = {
            "Auto slot (current slot)", "Slot a", "Slot b", "No slot (use name as typed)"};

    private UsbManager usb;
    private volatile FastbootDevice fb;
    private volatile boolean busy;

    private Uri fileUri;
    private String fileName = "";
    private long fileSize = -1;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuf = new StringBuilder();
    private final List<View> actionViews = new ArrayList<>();

    private TextView status, info, fileLabel, progressText, logView;
    private EditText partition, command;
    private Spinner quick, slot;
    private ProgressBar progress;

    private interface Task { void run() throws Exception; }

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);
        buildUi();

        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, f);
        }
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (fb == null) scan(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        closeFb();
        worker.shutdownNow();
    }

    // ------------------------------------------------------------------ UI

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        actionViews.add(b);
        return b;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : views) {
            r.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        return r;
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(32));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("Fastboot Flasher");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, dp(8), 0, dp(8));
        status.setText("No fastboot device connected. Put the other device in fastboot mode and "
                + "connect it with a USB OTG cable.");
        root.addView(status);

        root.addView(button("Connect / refresh", v -> scan(true)));

        info = new TextView(this);
        info.setTypeface(Typeface.MONOSPACE);
        info.setTextSize(12);
        info.setPadding(0, dp(8), 0, 0);
        root.addView(info);

        root.addView(label("Partition"));
        partition = new EditText(this);
        partition.setHint("e.g. boot");
        partition.setSingleLine(true);
        partition.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        quick = new Spinner(this);
        ArrayAdapter<String> qa = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, QUICK);
        qa.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        quick.setAdapter(qa);
        quick.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos > 0) {
                    partition.setText(QUICK[pos]);
                    partition.setSelection(partition.length());
                    quick.setSelection(0);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) { }
        });
        root.addView(row(partition, quick));

        slot = new Spinner(this);
        ArrayAdapter<String> sa = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, SLOTS);
        sa.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        slot.setAdapter(sa);
        root.addView(slot);

        root.addView(label("Image file"));
        fileLabel = new TextView(this);
        fileLabel.setText("No file chosen");
        fileLabel.setPadding(dp(8), 0, 0, 0);
        root.addView(row(button("Choose file...", v -> pickFile()), fileLabel));

        root.addView(row(
                button("Flash", v -> confirmFlash(false)),
                button("Boot (don't flash)", v -> confirmFlash(true))));
        root.addView(row(
                button("Erase partition", v -> confirmErase()),
                button("Reboot...", v -> showReboot())));

        root.addView(label("Custom command"));
        command = new EditText(this);
        command.setHint("e.g. getvar all");
        command.setSingleLine(true);
        command.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        root.addView(command);
        root.addView(button("Send command", v -> sendCustom()));

        progressText = new TextView(this);
        progressText.setPadding(0, dp(16), 0, dp(4));
        root.addView(progressText);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        root.addView(progress);

        root.addView(label("Log"));
        Button copy = new Button(this);
        copy.setText("Copy log");
        copy.setAllCaps(false);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("fastboot log", logBuf.toString()));
            toast("Log copied");
        });
        Button clear = new Button(this);
        clear.setText("Clear log");
        clear.setAllCaps(false);
        clear.setOnClickListener(v -> {
            logBuf.setLength(0);
            logView.setText("");
        });
        root.addView(row(copy, clear));

        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(12);
        logView.setTextIsSelectable(true);
        logView.setPadding(0, dp(8), 0, 0);
        root.addView(logView);

        setContentView(sv);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void log(final String s) {
        ui.post(() -> {
            logBuf.append(s).append('\n');
            if (logBuf.length() > 30000) logBuf.delete(0, logBuf.length() - 24000);
            logView.setText(logBuf.toString());
        });
    }

    private void setStatus(final String s) {
        ui.post(() -> status.setText(s));
    }

    private void setProgress(final int p, final String text) {
        ui.post(() -> {
            progress.setProgress(p);
            progressText.setText(text);
        });
    }

    private void setBusy(boolean b) {
        busy = b;
        for (View v : actionViews) v.setEnabled(!b);
        if (b) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void runTask(String title, final Task t) {
        if (busy) {
            toast("Busy - wait for the current operation to finish.");
            return;
        }
        setBusy(true);
        log("> " + title);
        worker.execute(() -> {
            try {
                t.run();
            } catch (Exception e) {
                String m = e.getMessage() != null ? e.getMessage() : e.toString();
                log("ERROR: " + m);
            } finally {
                ui.post(() -> {
                    setBusy(false);
                    progress.setProgress(0);
                    progressText.setText("");
                });
            }
        });
    }

    // ----------------------------------------------------------------- USB

    @SuppressWarnings("deprecation")
    private static UsbDevice deviceFrom(Intent i) {
        if (Build.VERSION.SDK_INT >= 33) {
            return i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return (UsbDevice) i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            UsbDevice d = deviceFrom(i);
            if (ACTION_PERMISSION.equals(a)) {
                if (d != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    connect(d);
                } else {
                    log("USB permission was denied.");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                FastbootDevice f = fb;
                if (d != null && f != null && d.getDeviceName().equals(f.usbDevice().getDeviceName())) {
                    closeFb();
                    info.setText("");
                    setStatus("Device disconnected.");
                    log("Device disconnected.");
                }
            }
        }
    };

    private void handleIntent(Intent i) {
        if (i == null || busy) return;
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(i.getAction())) {
            UsbDevice d = deviceFrom(i);
            if (d != null && FastbootDevice.isFastboot(d)) {
                if (usb.hasPermission(d)) connect(d); else requestPermission(d);
            }
        }
    }

    private void scan(boolean force) {
        if (busy) return;
        UsbDevice found = null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (FastbootDevice.isFastboot(d)) {
                found = d;
                break;
            }
        }
        if (found == null) {
            closeFb();
            info.setText("");
            setStatus("No fastboot device found. Put the other device in fastboot mode and "
                    + "connect it with a USB OTG cable.");
            if (force) log("No fastboot device found on USB.");
            return;
        }
        FastbootDevice cur = fb;
        if (!force && cur != null && cur.attached()) return;
        if (usb.hasPermission(found)) connect(found); else requestPermission(found);
    }

    private void requestPermission(UsbDevice d) {
        Intent i = new Intent(ACTION_PERMISSION);
        i.setPackage(getPackageName());
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, i, flags));
        log("Asking for USB permission...");
    }

    private void closeFb() {
        FastbootDevice f = fb;
        fb = null;
        if (f != null) f.close();
    }

    private FastbootDevice requireFb() throws IOException {
        FastbootDevice f = fb;
        if (f == null || !f.attached()) throw new IOException("No device connected. Tap \"Connect / refresh\" first.");
        return f;
    }

    private void connect(final UsbDevice d) {
        if (busy) return;
        runTask("Connecting", () -> {
            closeFb();
            FastbootDevice f = new FastbootDevice(usb, d, this::log);
            f.open();
            fb = f;
            String[][] vars = {
                    {"product", "Product"}, {"serialno", "Serial"}, {"unlocked", "Unlocked"},
                    {"secure", "Secure"}, {"is-userspace", "fastbootd"}, {"current-slot", "Current slot"},
                    {"max-download-size", "Max download"}, {"version-bootloader", "Bootloader"}};
            StringBuilder sb = new StringBuilder();
            String product = null;
            for (String[] v : vars) {
                String val = f.getvar(v[0]);
                if (val != null && !val.isEmpty()) {
                    sb.append(v[1]).append(": ").append(val).append('\n');
                    if (v[0].equals("product")) product = val;
                }
            }
            final String text = sb.toString().trim();
            final String st = "Connected" + (product != null ? " - " + product : "");
            ui.post(() -> info.setText(text));
            setStatus(st);
            log(st);
        });
    }

    // --------------------------------------------------------------- files

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        fileUri = u;
        fileName = u.getLastPathSegment() != null ? u.getLastPathSegment() : "image";
        fileSize = -1;
        Cursor c = null;
        try {
            c = getContentResolver().query(u,
                    new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                if (!c.isNull(0)) fileName = c.getString(0);
                if (!c.isNull(1)) fileSize = c.getLong(1);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        fileLabel.setText(fileName + "\n" + human(fileSize));
        if (partition.getText().toString().trim().isEmpty()) {
            String base = fileName.toLowerCase(Locale.US).replaceAll("\\.(img|bin|elf|mbn)$", "");
            for (int k = 1; k < QUICK.length; k++) {
                if (QUICK[k].equals(base)) partition.setText(base);
            }
        }
    }

    private static String human(long n) {
        if (n < 0) return "unknown size";
        if (n < 1024) return n + " B";
        if (n < 1048576L) return String.format(Locale.US, "%.1f KiB", n / 1024.0);
        if (n < 1073741824L) return String.format(Locale.US, "%.1f MiB", n / 1048576.0);
        return String.format(Locale.US, "%.2f GiB", n / 1073741824.0);
    }

    // ------------------------------------------------------------ commands

    private String partitionInput() {
        return partition.getText().toString().trim();
    }

    private boolean validPartition(String p) {
        if (p.isEmpty()) {
            toast("Enter a partition name");
            return false;
        }
        if (!p.matches("[A-Za-z0-9_.\\-]+")) {
            toast("Partition names can only use letters, digits, _ . -");
            return false;
        }
        return true;
    }

    /** Applies the slot suffix the way the desktop fastboot tool does. */
    private String resolvePartition(FastbootDevice f, String name, int slotMode) {
        if (slotMode == 3) return name;
        if (name.endsWith("_a") || name.endsWith("_b")) return name;
        String hs = f.getvar("has-slot:" + name);
        if (hs == null || !hs.trim().equals("yes")) return name;
        String s;
        if (slotMode == 1) {
            s = "a";
        } else if (slotMode == 2) {
            s = "b";
        } else {
            s = f.getvar("current-slot");
            if (s == null || s.trim().isEmpty()) s = "a";
            s = s.trim();
            if (s.startsWith("_")) s = s.substring(1);
        }
        return name + "_" + s;
    }

    private void confirmFlash(final boolean bootOnly) {
        if (fb == null) { toast("Connect a device first"); return; }
        if (fileUri == null) { toast("Choose an image file first"); return; }
        final String part = partitionInput();
        if (!bootOnly && !validPartition(part)) return;
        String msg = bootOnly
                ? "Boot " + fileName + " once, without flashing it?"
                : "Flash " + fileName + " (" + human(fileSize) + ") to \"" + part + "\"?\n\n"
                  + "Flashing the wrong image can stop the device from booting.";
        new AlertDialog.Builder(this)
                .setTitle(bootOnly ? "Boot image" : "Flash")
                .setMessage(msg)
                .setPositiveButton(bootOnly ? "Boot" : "Flash", (d, w) -> startFlash(bootOnly, part))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startFlash(final boolean bootOnly, final String partInput) {
        final Uri uri = fileUri;
        final int slotMode = slot.getSelectedItemPosition();
        runTask(bootOnly ? "Boot " + fileName : "Flash " + fileName + " -> " + partInput, () -> {
            FastbootDevice f = requireFb();
            String target = null;
            if (!bootOnly) {
                target = resolvePartition(f, partInput, slotMode);
                if (!target.equals(partInput)) log("Using partition " + target);
            }
            long maxDl = Flasher.parseSize(f.getvar("max-download-size"));
            if (maxDl <= 0) {
                maxDl = 256L << 20;
                log("Device didn't report max-download-size, assuming 256 MiB.");
            }
            maxDl = Math.min(maxDl, 1L << 30);
            try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd == null) throw new IOException("Can't open the chosen file.");
                final FileChannel ch = new FileInputStream(pfd.getFileDescriptor()).getChannel();
                Sparse.Source src = new Sparse.Source() {
                    @Override
                    public long size() throws IOException {
                        return ch.size();
                    }

                    @Override
                    public int read(long pos, byte[] dst, int off, int len) throws IOException {
                        return ch.read(ByteBuffer.wrap(dst, off, len), pos);
                    }
                };
                Flasher.send(f, src, maxDl, target,
                        p -> setProgress(p, "Uploading... " + p + "%"), this::log);
            }
            log("Done.");
        });
    }

    private void confirmErase() {
        if (fb == null) { toast("Connect a device first"); return; }
        final String part = partitionInput();
        if (!validPartition(part)) return;
        final int slotMode = slot.getSelectedItemPosition();
        new AlertDialog.Builder(this)
                .setTitle("Erase")
                .setMessage("Erase \"" + part + "\"? Its data will be deleted.")
                .setPositiveButton("Erase", (d, w) -> runTask("Erase " + part, () -> {
                    FastbootDevice f = requireFb();
                    String t = resolvePartition(f, part, slotMode);
                    f.command("erase:" + t, 300000);
                    log("Erased " + t);
                }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showReboot() {
        if (fb == null) { toast("Connect a device first"); return; }
        final String[] names = {"System", "Bootloader", "Recovery", "Fastbootd (userspace)"};
        final String[] cmds = {"reboot", "reboot-bootloader", "reboot-recovery", "reboot-fastboot"};
        new AlertDialog.Builder(this)
                .setTitle("Reboot to...")
                .setItems(names, (d, i) -> runTask("Reboot -> " + names[i], () -> {
                    FastbootDevice f = requireFb();
                    f.reboot(cmds[i]);
                    closeFb();
                    ui.post(() -> info.setText(""));
                    setStatus("Rebooting. Tap \"Connect / refresh\" when the device is back in fastboot.");
                    log("Sent " + cmds[i]);
                }))
                .show();
    }

    private void sendCustom() {
        if (fb == null) { toast("Connect a device first"); return; }
        final String cmd = command.getText().toString().trim();
        if (cmd.isEmpty()) return;
        String low = cmd.toLowerCase(Locale.US);
        if (low.startsWith("flash") || low.startsWith("erase") || low.startsWith("oem") || low.startsWith("format")) {
            new AlertDialog.Builder(this)
                    .setTitle("Send command")
                    .setMessage("\"" + cmd + "\" can change or erase data on the device. Send it?")
                    .setPositiveButton("Send", (d, w) -> runCustom(cmd))
                    .setNegativeButton("Cancel", null)
                    .show();
        } else {
            runCustom(cmd);
        }
    }

    private void runCustom(final String cmd) {
        runTask(cmd, () -> {
            FastbootDevice f = requireFb();
            if (cmd.startsWith("reboot")) {
                f.reboot(cmd);
                closeFb();
                ui.post(() -> info.setText(""));
                setStatus("Device is rebooting.");
                log("Sent " + cmd);
            } else {
                String r = f.command(cmd, 120000);
                log("OKAY " + r);
            }
        });
    }
}
