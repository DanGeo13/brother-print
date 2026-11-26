package com.dangeo.brotherprint;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements PrinterDiscovery.Listener {

    private static final int REQ_PICK = 42;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Printer> found = new LinkedHashMap<>();

    private PrinterDiscovery discovery;
    private SharedPreferences prefs;
    private Printer printer;
    private Uri docUri;
    private String docMime;
    private String docName;
    private int copies = 1;
    private boolean busy;
    private PrintJobRunner runningJob;

    private TextView printerName, printerStatus, docNameView, copiesValue, statusText, log;
    private LinearLayout foundList;
    private Switch switchDuplex;
    private Spinner spinnerPaper, spinnerQuality;
    private EditText editPages;
    private Button btnPrint;
    private ProgressBar progress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("brotherprint", MODE_PRIVATE);

        printerName = findViewById(R.id.printerName);
        printerStatus = findViewById(R.id.printerStatus);
        docNameView = findViewById(R.id.docName);
        copiesValue = findViewById(R.id.copiesValue);
        statusText = findViewById(R.id.statusText);
        log = findViewById(R.id.log);
        foundList = findViewById(R.id.foundList);
        switchDuplex = findViewById(R.id.switchDuplex);
        spinnerPaper = findViewById(R.id.spinnerPaper);
        spinnerQuality = findViewById(R.id.spinnerQuality);
        editPages = findViewById(R.id.editPages);
        btnPrint = findViewById(R.id.btnPrint);
        progress = findViewById(R.id.progress);

        spinnerPaper.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"A4", "Letter"}));
        spinnerQuality.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Draft (saves toner)", "Normal", "High"}));
        spinnerPaper.setSelection(prefs.getInt("paper", 0));
        spinnerQuality.setSelection(prefs.getInt("quality", 1));
        switchDuplex.setChecked(prefs.getBoolean("duplex", false));

        findViewById(R.id.btnFind).setOnClickListener(v -> startDiscovery());
        findViewById(R.id.btnManual).setOnClickListener(v -> askForIp());
        findViewById(R.id.btnRefresh).setOnClickListener(v -> refreshStatus());
        findViewById(R.id.btnChoose).setOnClickListener(v -> pickDocument());
        findViewById(R.id.btnTest).setOnClickListener(v -> startPrint(true));
        findViewById(R.id.btnMinus).setOnClickListener(v -> setCopies(copies - 1));
        findViewById(R.id.btnPlus).setOnClickListener(v -> setCopies(copies + 1));
        btnPrint.setOnClickListener(v -> {
            if (busy && runningJob != null) {
                runningJob.cancel();
                statusText.setText("Cancelling…");
            } else {
                startPrint(false);
            }
        });

        discovery = new PrinterDiscovery(this, this);
        loadSavedPrinter();
        if (printer != null) refreshStatus();
        startDiscovery();
        handleIntent(getIntent());
        updatePrintButton();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        discovery.stop();
        worker.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------- printers

    private void startDiscovery() {
        found.clear();
        foundList.removeAllViews();
        TextView searching = new TextView(this);
        searching.setText("Searching your Wi-Fi…");
        searching.setTextColor(getColor(R.color.muted));
        searching.setPadding(0, 8, 0, 8);
        searching.setTag("searching");
        foundList.addView(searching);
        discovery.start();
        ui.postDelayed(() -> {
            View s = foundList.findViewWithTag("searching");
            if (s instanceof TextView) {
                ((TextView) s).setText(found.isEmpty()
                        ? "No printers found yet. Make sure the printer is on, or tap Enter IP."
                        : "Tap a printer to use it.");
            }
        }, 8000);
    }

    @Override
    public void onPrinterFound(Printer p) {
        ui.post(() -> {
            boolean replacing = found.containsKey(p.name);
            found.put(p.name, p);
            if (replacing) rebuildFoundList();
            else addFoundButton(p);
            View s = foundList.findViewWithTag("searching");
            if (s instanceof TextView) ((TextView) s).setText("Tap a printer to use it.");
            // Auto-pick the first Brother printer if none chosen yet.
            if (printer == null && p.name.toLowerCase().contains("brother")) selectPrinter(p);
            // If the saved printer moved to a new IP address, follow it.
            if (printer != null && printer.name.equals(p.name) && !printer.host.equals(p.host)
                    && !p.host.contains(":")) {
                selectPrinter(p);
            }
        });
    }

    @Override
    public void onDiscoveryError(String message) {
        ui.post(() -> appendLog(message));
    }

    private void rebuildFoundList() {
        View s = foundList.findViewWithTag("searching");
        foundList.removeAllViews();
        if (s != null) foundList.addView(s);
        for (Printer p : found.values()) addFoundButton(p);
    }

    private void addFoundButton(Printer p) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(p.name + "\n" + p.host);
        b.setOnClickListener(v -> selectPrinter(p));
        foundList.addView(b, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void selectPrinter(Printer p) {
        printer = p;
        prefs.edit()
                .putString("p_name", p.name)
                .putString("p_host", p.host)
                .putInt("p_port", p.port)
                .putString("p_path", p.path)
                .apply();
        refreshStatus();
        updatePrintButton();
    }

    private void loadSavedPrinter() {
        String host = prefs.getString("p_host", null);
        if (host != null) {
            printer = new Printer(prefs.getString("p_name", host), host,
                    prefs.getInt("p_port", 631), prefs.getString("p_path", "ipp/print"));
        }
    }

    private void askForIp() {
        EditText input = new EditText(this);
        input.setHint("e.g. 192.168.1.50");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        if (printer != null) input.setText(printer.host);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("Printer IP address")
                .setMessage("On the printer: Menu → Network → WLAN → TCP/IP → IP Address")
                .setView(box)
                .setPositiveButton("Use", (d, w) -> {
                    String ip = input.getText().toString().trim();
                    if (ip.isEmpty()) return;
                    probeManual(ip);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Try the common IPP paths on a typed-in address and keep the one that answers. */
    private void probeManual(String ip) {
        printerStatus.setText("Checking " + ip + "…");
        worker.submit(() -> {
            String[] paths = {"ipp/print", "ipp", "ipp/printer"};
            for (String path : paths) {
                Printer p = new Printer(ip, ip, 631, path);
                try {
                    Ipp.Response r = Ipp.getPrinterAttributes(p);
                    if (r.ok()) {
                        String model = r.str("printer-make-and-model");
                        Printer named = new Printer(model != null ? model : ip, ip, 631, p.path);
                        ui.post(() -> selectPrinter(named));
                        return;
                    }
                } catch (Exception ignored) {
                }
            }
            ui.post(() -> printerStatus.setText("No printer answered at " + ip
                    + ". Check the address and that your phone is on the same Wi-Fi."));
        });
    }

    private void refreshStatus() {
        if (printer == null) return;
        final Printer p = printer;
        printerName.setText(p.name);
        printerStatus.setText(p.host + " · checking…");
        worker.submit(() -> {
            try {
                Ipp.Response r = Ipp.getPrinterAttributes(p);
                ui.post(() -> showStatus(p, r));
            } catch (Exception e) {
                ui.post(() -> printerStatus.setText(p.host + " · can't reach printer ("
                        + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()) + ")"));
            }
        });
    }

    private void showStatus(Printer p, Ipp.Response r) {
        if (printer != p) return;
        String model = r.str("printer-make-and-model");
        if (model != null) printerName.setText(model);

        StringBuilder sb = new StringBuilder(p.host).append(" · ");
        int state = r.integer("printer-state", 0);
        sb.append(state == 3 ? "Ready" : state == 4 ? "Printing" : state == 5 ? "Stopped" : "Unknown");

        for (String reason : r.strs("printer-state-reasons")) {
            if (!reason.equals("none")) sb.append("\n⚠ ").append(prettyReason(reason));
        }
        List<Object> levels = r.values("marker-levels");
        List<String> names = r.strs("marker-names");
        for (int i = 0; i < levels.size(); i++) {
            Object lv = levels.get(i);
            if (!(lv instanceof Integer)) continue;
            int pct = (Integer) lv;
            String n = i < names.size() ? names.get(i) : "Toner";
            sb.append("\n").append(n).append(": ").append(pct < 0 ? "unknown" : pct + "%");
        }
        printerStatus.setText(sb.toString());
        appendLog("Formats: " + r.strs("document-format-supported"));
    }

    private static String prettyReason(String reason) {
        String r = reason.replaceAll("-(report|warning|error)$", "");
        switch (r) {
            case "media-empty": return "Out of paper";
            case "media-jam": return "Paper jam";
            case "toner-low": return "Toner low";
            case "toner-empty": return "Toner empty";
            case "door-open": case "cover-open": return "Cover open";
            case "media-needed": return "Load paper";
            default: return r.replace('-', ' ');
        }
    }

    // ------------------------------------------------------------- documents

    private void pickDocument() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "image/*"});
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            setDocument(data.getData());
        }
    }

    @SuppressWarnings("deprecation")
    private void handleIntent(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        } else if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            uri = intent.getData();
        }
        if (uri != null) setDocument(uri);
    }

    private void setDocument(Uri uri) {
        docUri = uri;
        docMime = getContentResolver().getType(uri);
        docName = queryName(uri);
        String kind = docMime == null ? "" : docMime.equals("application/pdf") ? "PDF · " : docMime.startsWith("image/") ? "Photo · " : "";
        docNameView.setText(kind + docName);
        updatePrintButton();
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) return n;
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "Document";
    }

    // ------------------------------------------------------------- printing

    private void setCopies(int n) {
        copies = Math.max(1, Math.min(99, n));
        copiesValue.setText(String.valueOf(copies));
    }

    private void updatePrintButton() {
        if (busy) {
            btnPrint.setEnabled(true);
            btnPrint.setText("Cancel");
        } else {
            btnPrint.setEnabled(printer != null && docUri != null);
            btnPrint.setText(printer == null ? "Choose a printer first" : docUri == null ? "Choose something to print" : "Print");
        }
    }

    private void startPrint(boolean testPage) {
        if (busy) return;
        if (printer == null) {
            Toast.makeText(this, "Choose a printer first", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!testPage && docUri == null) return;

        PrintJobRunner.Options o = new PrintJobRunner.Options();
        o.copies = copies;
        o.duplex = switchDuplex.isChecked();
        o.paper = spinnerPaper.getSelectedItemPosition() == 1 ? RasterWriter.Paper.LETTER : RasterWriter.Paper.A4;
        o.quality = 3 + spinnerQuality.getSelectedItemPosition();
        o.pageRange = testPage ? "" : editPages.getText().toString();
        prefs.edit()
                .putInt("paper", spinnerPaper.getSelectedItemPosition())
                .putInt("quality", spinnerQuality.getSelectedItemPosition())
                .putBoolean("duplex", o.duplex)
                .apply();

        busy = true;
        updatePrintButton();
        progress.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        statusText.setText("Starting…");
        log.setText("");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        runningJob = new PrintJobRunner(this, printer, o,
                testPage ? null : docUri, docMime, docName, new PrintJobRunner.Callback() {
            @Override public void onProgress(String message, int percent) {
                ui.post(() -> {
                    statusText.setText(message);
                    progress.setProgress(percent);
                });
            }

            @Override public void onLog(String line) {
                ui.post(() -> appendLog(line));
            }

            @Override public void onFinished(boolean success, String message) {
                ui.post(() -> {
                    busy = false;
                    runningJob = null;
                    progress.setProgress(success ? 100 : 0);
                    progress.setVisibility(success ? View.VISIBLE : View.GONE);
                    statusText.setText(message);
                    appendLog((success ? "OK: " : "Error: ") + message);
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    updatePrintButton();
                    refreshStatus();
                });
            }
        });
        worker.submit(runningJob::run);
    }

    private void appendLog(String line) {
        CharSequence cur = log.getText();
        log.setText(cur.length() == 0 ? line : cur + "\n" + line);
    }
}
