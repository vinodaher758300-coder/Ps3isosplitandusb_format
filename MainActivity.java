package com.ps3usb;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.hardware.usb.*;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.widget.*;
import com.ps3usb.core.*;
import com.ps3usb.core.Formatter;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.*;

public class MainActivity extends Activity {
    private static final String PERMISSION = "com.ps3usb.USB";
    private static final int OPEN_ISO = 1, SPLIT_SRC = 2, SPLIT_DIR = 3, MERGE_SRC = 4, MERGE_OUT = 5,
            FOLDER = 6, SAVE_ISO = 7, ADD_FILE = 8;

    private TextView status;
    private Uri splitSource;
    private final List<Uri> mergeParts = new ArrayList<>();
    private Iso.Node tree;
    private Iso.Node addTarget;
    private ParcelFileDescriptor openIso;
    private boolean busy;
    private boolean exfat;

    private final BroadcastReceiver usb = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) confirm(d);
            else status.setText("تم رفض إذن USB");
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(32, 64, 32, 32);
        button(l, "تهيئة الفلاشة FAT32", () -> format(false));
        button(l, "تهيئة الفلاشة exFAT", () -> format(true));
        button(l, "تقسيم ISO", () -> pick(SPLIT_SRC, false));
        button(l, "دمج الأجزاء (حدد كل الأجزاء)", () -> pick(MERGE_SRC, true));
        button(l, "إنشاء ISO من مجلد اللعبة", () -> startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), FOLDER));
        button(l, "فتح ISO للتعديل", () -> pick(OPEN_ISO, false));
        button(l, "عرض وتعديل الملفات", () -> { if (tree != null) browse(tree); });
        button(l, "حفظ كـ ISO جديد", () -> { if (tree != null) create(SAVE_ISO, "game.iso"); });
        status = new TextView(this);
        l.addView(status);
        ScrollView s = new ScrollView(this);
        s.addView(l);
        setContentView(s);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usb, new IntentFilter(PERMISSION), RECEIVER_NOT_EXPORTED);
        else registerReceiver(usb, new IntentFilter(PERMISSION));
    }

    @Override protected void onDestroy() {
        unregisterReceiver(usb);
        super.onDestroy();
    }

    private void button(LinearLayout l, String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(v -> { if (!busy) action.run(); });
        l.addView(b);
    }

    private interface Job { String run() throws Exception; }

    private void background(Job job) {
        busy = true;
        status.setText("جارٍ العمل... لا تغلق التطبيق ولا تفصل الفلاشة");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(() -> {
            String result;
            try { result = job.run(); }
            catch (Exception e) { result = "خطأ: " + e.getMessage(); }
            String msg = result;
            runOnUiThread(() -> {
                busy = false;
                status.setText(msg);
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }).start();
    }

    // ---------- USB ----------

    private void format(boolean toExfat) {
        exfat = toExfat;
        UsbManager m = getSystemService(UsbManager.class);
        List<UsbDevice> drives = new ArrayList<>();
        for (UsbDevice d : m.getDeviceList().values()) if (UsbDisk.massStorage(d) != null) drives.add(d);
        if (drives.size() != 1) { status.setText("وصّل فلاشة واحدة فقط عبر OTG"); return; }
        int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        m.requestPermission(drives.get(0), PendingIntent.getBroadcast(this, 0,
                new Intent(PERMISSION).setPackage(getPackageName()), flags));
    }

    private void confirm(UsbDevice d) {
        String type = exfat ? "exFAT" : "FAT32";
        new AlertDialog.Builder(this)
                .setTitle("مسح كل البيانات؟")
                .setMessage("الجهاز: " + d.getProductName() + "\nالصيغة: " + type + "\nسيتم حذف كل الملفات نهائياً.")
                .setNegativeButton("إلغاء", null)
                .setPositiveButton("تهيئة", (x, w) -> background(() -> {
                    try (UsbDisk disk = new UsbDisk(getSystemService(UsbManager.class), d)) {
                        if (exfat) Formatter.exfat(disk); else Formatter.fat32(disk);
                    }
                    return "تمت التهيئة. افصل الفلاشة وأعد توصيلها.";
                })).show();
    }

    // ---------- files ----------

    private void pick(int code, boolean many) {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many), code);
    }

    private void create(int code, String name) {
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), code);
    }

    private String[] info(Uri u) {
        try (Cursor c = getContentResolver().query(u,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            c.moveToFirst();
            return new String[]{c.getString(0), c.getString(1)};
        }
    }

    private InputStream input(Uri u) throws IOException { return getContentResolver().openInputStream(u); }

    private OutputStream output(Uri u) throws IOException {
        return new BufferedOutputStream(getContentResolver().openOutputStream(u, "wt"), 1 << 20);
    }

    private Iso.Node fileNode(Uri u, String name) {
        return new Iso.Node(name, Long.parseLong(info(u)[1]), () -> input(u));
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
        Uri u = data.getData();
        if (code == OPEN_ISO) background(() -> {
            if (openIso != null) openIso.close();
            openIso = getContentResolver().openFileDescriptor(u, "r");
            FileChannel ch = new FileInputStream(openIso.getFileDescriptor()).getChannel();
            tree = Iso.read((pos, buf, off, len) -> {
                ByteBuffer b = ByteBuffer.wrap(buf, off, len);
                while (b.hasRemaining())
                    if (ch.read(b, pos + b.position() - off) < 0) throw new EOFException("ISO is truncated");
            });
            return "تم فتح اللعبة: " + Iso.titleId(tree);
        });
        else if (code == SPLIT_SRC) {
            splitSource = u;
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), SPLIT_DIR);
        } else if (code == SPLIT_DIR) background(() -> {
            String name = info(splitSource)[0];
            Uri dir = DocumentsContract.buildDocumentUriUsingTree(u, DocumentsContract.getTreeDocumentId(u));
            try (InputStream in = input(splitSource)) {
                int n = Split.split(in, Split.PART, i -> output(DocumentsContract.createDocument(
                        getContentResolver(), dir, "application/octet-stream", name + "." + i)));
                return "عدد الأجزاء: " + n;
            }
        });
        else if (code == MERGE_SRC) {
            mergeParts.clear();
            ClipData c = data.getClipData();
            if (c == null) mergeParts.add(u);
            else for (int i = 0; i < c.getItemCount(); i++) mergeParts.add(c.getItemAt(i).getUri());
            mergeParts.sort(Comparator.comparingInt(x -> partNumber(info(x)[0])));
            for (int i = 0; i < mergeParts.size(); i++)
                if (partNumber(info(mergeParts.get(i))[0]) != i) {
                    status.setText("الأجزاء ناقصة أو أسماؤها غير صحيحة (.0 .1 .2)");
                    return;
                }
            create(MERGE_OUT, info(mergeParts.get(0))[0].replaceAll("\\.\\d+$", ""));
        } else if (code == MERGE_OUT) background(() -> {
            List<Iso.Src> src = new ArrayList<>();
            for (Uri p : mergeParts) src.add(() -> input(p));
            try (OutputStream out = output(u)) { Split.merge(src, out); }
            return "تم الدمج";
        });
        else if (code == FOLDER) background(() -> {
            tree = new Iso.Node("", true);
            scan(u, DocumentsContract.getTreeDocumentId(u), tree);
            String id = Iso.titleId(tree);
            runOnUiThread(() -> create(SAVE_ISO, id + ".iso"));
            return "اختر مكان الحفظ";
        });
        else if (code == SAVE_ISO) background(() -> {
            try (OutputStream out = output(u)) { Iso.write(tree, out); }
            return "تم إنشاء ISO";
        });
        else if (code == ADD_FILE) {
            addTarget.put(fileNode(u, info(u)[0]));
            status.setText("أضيف الملف. اضغط حفظ كـ ISO جديد");
        }
    }

    private static int partNumber(String name) {
        try { return Integer.parseInt(name.substring(name.lastIndexOf('.') + 1)); }
        catch (NumberFormatException e) { return -1; }
    }

    private void scan(Uri treeUri, String id, Iso.Node into) throws IOException {
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, id);
        try (Cursor c = getContentResolver().query(kids, new String[]{Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE}, null, null, null)) {
            if (c == null) throw new IOException("Cannot read folder");
            while (c.moveToNext()) {
                String child = c.getString(0), name = c.getString(1);
                if (Document.MIME_TYPE_DIR.equals(c.getString(2))) {
                    Iso.Node d = new Iso.Node(name, true);
                    scan(treeUri, child, d);
                    into.children.add(d);
                } else {
                    Uri f = DocumentsContract.buildDocumentUriUsingTree(treeUri, child);
                    into.children.add(new Iso.Node(name, c.getLong(3), () -> input(f)));
                }
            }
        }
    }

    // ---------- ISO browser: add, replace, delete ----------

    private void browse(Iso.Node dir) {
        List<String> names = new ArrayList<>();
        names.add("＋ إضافة أو استبدال ملف هنا");
        for (Iso.Node n : dir.children) names.add((n.dir ? "📁 " : "📄 ") + n.name);
        new AlertDialog.Builder(this).setTitle("/" + dir.name)
                .setItems(names.toArray(new String[0]), (d, i) -> {
                    if (i == 0) { addTarget = dir; pick(ADD_FILE, false); return; }
                    Iso.Node n = dir.children.get(i - 1);
                    AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(n.name)
                            .setNeutralButton("حذف", (x, w) -> { dir.children.remove(n); browse(dir); });
                    if (n.dir) b.setPositiveButton("فتح", (x, w) -> browse(n));
                    b.show();
                }).setNegativeButton("إغلاق", null).show();
    }
}
