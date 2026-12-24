package com.soulz3r.nvim;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONArray;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final String RUNTIME_VERSION = "neovim-0.13.0";

    static {
        System.loadLibrary("nvim_android");
    }

    private NvimInputView inputView;
    private final Object nativeLock = new Object();
    private volatile boolean destroyed;
    private volatile boolean nvimStarted;
    private volatile boolean nvimUiAttached;
    private long lastBackPressUptime;
    private static final long BACK_EXIT_INTERVAL_MS = 1800L;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object documentSyncLock = new Object();
    private final Runnable syncDocumentRunnable = this::syncDocumentToUri;
    private Uri currentDocumentUri;
    private File currentDocumentFile;
    private boolean currentDocumentWritable;
    private FileObserver documentObserver;
    private File clipboardDirectory;
    private FileObserver clipboardObserver;
    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener clipboardListener;
    private String lastClipboardText;
    private String pendingOpenPath;
    private final AtomicLong documentImportGeneration = new AtomicLong();

    private native String nativeStart(String executable, String[] environment);
    private native boolean nativeUiAttach(int columns, int rows);
    private native void nativeUiFocus(boolean gained);
    private native boolean nativeInput(String input);
    private native boolean nativeMouse(String button, String action, String modifiers,
                                       int grid, int row, int column);
    private native void nativeStop();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff171b22);

        /*
         * Android 15+ enforces edge-to-edge for apps targeting API 35+.
         * Keep the editor inside the usable area and explicitly account for
         * both system bars and the IME. The child view's measured size then
         * drives nvim_ui_try_resize whenever the keyboard opens or closes.
         */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                int safeTypes = WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout();
                android.graphics.Insets safe = insets.getInsets(safeTypes);
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());

                int bottomInset = Math.max(safe.bottom, ime.bottom);
                view.setPadding(
                        safe.left,
                        safe.top,
                        safe.right,
                        bottomInset);

                /*
                 * Re-measure the editor after IME inset changes. The Neovim
                 * grid dimensions are derived from NvimInputView's measured
                 * bounds; explicitly request layout so the final row cannot
                 * remain allocated beneath the on-screen keyboard.
                 */
                view.requestLayout();
                if (inputView != null) {
                    inputView.requestLayout();
                    inputView.invalidate();
                }
                return insets;
            });
        }

        inputView = new NvimInputView(this);
        root.addView(inputView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        root.requestApplyInsets();
        inputView.requestFocus();
        if (!handleIncomingIntent(getIntent())) {
            restoreDocumentState();
        }
        if (getPreferences(MODE_PRIVATE).contains("system_display_name")) {
            startNeovim();
        } else {
            promptForSystemName();
        }
    }

    private void promptForSystemName() {
        EditText nameInput = new EditText(this);
        nameInput.setSingleLine(true);
        nameInput.setHint("e.g. Personal");
        nameInput.setText("Personal");
        nameInput.setSelection(nameInput.length());

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Name your system")
                .setMessage("This is a display name only. It will not affect storage paths.")
                .setView(nameInput)
                .setPositiveButton("Continue", null)
                .setNegativeButton("Exit", (ignored, which) -> finish())
                .setCancelable(false)
                .create();
        dialog.setOnShowListener(ignored -> {
            android.widget.Button continueButton =
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            continueButton.setOnClickListener(view -> {
                String displayName = nameInput.getText().toString();
                try {
                    RuntimeManager.validateDisplayName(displayName);
                } catch (IOException invalidName) {
                    nameInput.setError(invalidName.getMessage());
                    return;
                }
                getPreferences(MODE_PRIVATE).edit()
                        .putString("system_display_name", displayName.trim())
                        .apply();
                dialog.dismiss();
                startNeovim();
            });
        });
        dialog.show();
    }

    private void startClipboardIntegration(File directory) {
        clipboardDirectory = directory;
        clipboardManager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboardManager == null) {
            return;
        }

        clipboardObserver = new FileObserver(directory.getAbsolutePath(),
                FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO
                        | FileObserver.CREATE | FileObserver.MODIFY) {
            @Override
            public void onEvent(int event, String path) {
                if (path == null || "clipboard-out.json".equals(path)) {
                    mainHandler.removeCallbacks(publishClipboardRunnable);
                    mainHandler.postDelayed(publishClipboardRunnable, 120L);
                }
            }
        };
        clipboardObserver.startWatching();

        clipboardListener = this::updateClipboardInput;
        clipboardManager.addPrimaryClipChangedListener(clipboardListener);
        updateClipboardInput();
    }

    private final Runnable publishClipboardRunnable = this::publishClipboardToAndroid;

    private String readAndroidClipboardText() {
        if (clipboardManager == null || !clipboardManager.hasPrimaryClip()) {
            return "";
        }
        ClipData clip = clipboardManager.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return "";
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        return text == null ? "" : text.toString();
    }

    private void copyTextToAndroidClipboard(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (clipboardManager == null) {
            clipboardManager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        }
        if (clipboardManager != null) {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("Neovim", text));
            updateClipboardInput();
        }
    }

    private void shareClipboard(String title) {
        String text = readAndroidClipboardText();
        if (text.isEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show();
            return;
        }

        Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(shareIntent, title));
    }

    private void updateClipboardInput() {
        if (clipboardDirectory == null) {
            return;
        }
        String text = readAndroidClipboardText().replace("\r\n", "\n");
        if (text.equals(lastClipboardText)) {
            return;
        }
        if (writeClipboardInput(clipboardDirectory, text)) {
            lastClipboardText = text;
        }
    }

    private boolean writeClipboardInput(File directory, String text) {
        try {
            JSONArray lines = new JSONArray();
            for (String line : text.split("\n", -1)) {
                lines.put(line);
            }
            JSONObject value = new JSONObject();
            value.put("lines", lines);
            value.put("regtype", "v");

            File temporary = new File(directory, "clipboard-in.json.tmp");
            File destination = new File(directory, "clipboard-in.json");
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(value.toString().getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            if (!temporary.renameTo(destination)) {
                if (!destination.exists() || !destination.delete()
                        || !temporary.renameTo(destination)) {
                    throw new IOException("Could not commit clipboard input file");
                }
            }
            return true;
        } catch (Exception error) {
            if (!destroyed) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Clipboard sync failed: " + error.getMessage(),
                        Toast.LENGTH_SHORT).show());
            }
            return false;
        }
    }

    private void writeClipboardInputPayload(File directory, byte[] payload)
            throws IOException {
        File temporary = new File(directory, "clipboard-in.json.tmp");
        File destination = new File(directory, "clipboard-in.json");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(payload);
            output.getFD().sync();
        }
        if (!temporary.renameTo(destination)) {
            if (!destination.exists() || !destination.delete()
                    || !temporary.renameTo(destination)) {
                throw new IOException("Could not update Neovim clipboard input");
            }
        }
    }

    private void publishClipboardToAndroid() {
        File directory = clipboardDirectory;
        if (directory == null || clipboardManager == null || destroyed) {
            return;
        }
        new Thread(() -> {
            try {
                File outputFile = new File(directory, "clipboard-out.json");
                if (!outputFile.isFile()) {
                    return;
                }
                byte[] bytes;
                try (InputStream input = new FileInputStream(outputFile)) {
                    java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                    byte[] chunk = new byte[8192];
                    int count;
                    while ((count = input.read(chunk)) != -1) {
                        buffer.write(chunk, 0, count);
                    }
                    bytes = buffer.toByteArray();
                }
                JSONObject value = new JSONObject(
                        new String(bytes, StandardCharsets.UTF_8));
                writeClipboardInputPayload(directory, bytes);
                JSONArray lines = value.optJSONArray("lines");
                StringBuilder text = new StringBuilder();
                if (lines != null) {
                    for (int index = 0; index < lines.length(); index++) {
                        if (index > 0) {
                            text.append('\n');
                        }
                        text.append(lines.optString(index, ""));
                    }
                }
                String regtype = value.optString("regtype", "v");
                if ("V".equals(regtype) && text.length() > 0) {
                    text.append('\n');
                }
                String clipboardText = text.toString();
                runOnUiThread(() -> {
                    if (destroyed || clipboardManager == null) {
                        return;
                    }
                    String current = readAndroidClipboardText();
                    if (!clipboardText.equals(current)) {
                        lastClipboardText = clipboardText;
                        clipboardManager.setPrimaryClip(
                                ClipData.newPlainText("Neovim", clipboardText));
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!destroyed) {
                        Toast.makeText(this, "Could not read Neovim clipboard: "
                                + error.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }, "clipboard-publish").start();
    }

    private boolean handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return false;
        }

        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action) || Intent.ACTION_EDIT.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            Object stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream instanceof Uri) {
                uri = (Uri) stream;
            } else if (intent.getClipData() != null
                    && intent.getClipData().getItemCount() > 0) {
                uri = intent.getClipData().getItemAt(0).getUri();
            }
        }
        if (uri == null) {
            return false;
        }

        int flags = intent.getFlags();
        int grantFlags = flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if ((flags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0
                && grantFlags != 0) {
            try {
                getContentResolver().takePersistableUriPermission(uri, grantFlags);
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Some providers issue temporary grants only.
            }
        }

        boolean writable = (grantFlags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0;
        Uri documentUri = uri;
        long generation = documentImportGeneration.incrementAndGet();
        new Thread(() -> importDocument(documentUri, writable, generation),
                "document-import").start();
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void importDocument(Uri uri, boolean writable, long generation) {
        try {
            File documentsRoot = new File(getFilesDir(), "documents");
            if (!documentsRoot.isDirectory() && !documentsRoot.mkdirs()) {
                throw new IOException("Could not create private documents directory");
            }
            File directory = new File(documentsRoot,
                    Long.toString(System.nanoTime()));
            if (!directory.mkdirs()) {
                throw new IOException("Could not create private document workspace");
            }
            String displayName = queryDisplayName(uri);
            String safeName = displayName.replace('/', '_')
                    .replace('\\', '_').replaceAll("\\p{Cntrl}", "_");
            if (safeName.isEmpty() || ".".equals(safeName) || "..".equals(safeName)) {
                safeName = "document";
            }
            File localFile = new File(directory, safeName);
            try (InputStream input = getContentResolver().openInputStream(uri);
                 FileOutputStream output = new FileOutputStream(localFile)) {
                if (input == null) {
                    throw new IOException("Document provider returned no input stream");
                }
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
                output.flush();
                output.getFD().sync();
            }

            runOnUiThread(() -> {
                if (destroyed || generation != documentImportGeneration.get()) {
                    new Thread(() -> {
                        try {
                            deleteRecursively(directory);
                        } catch (IOException ignored) {
                            // The newer selection remains authoritative.
                        }
                    }, "document-import-cleanup").start();
                    return;
                }
                if (currentDocumentWritable) {
                    mainHandler.removeCallbacks(syncDocumentRunnable);
                    syncDocumentToUri();
                }
                currentDocumentUri = uri;
                currentDocumentFile = localFile;
                currentDocumentWritable = writable;
                getPreferences(MODE_PRIVATE).edit()
                        .putString("document_uri", uri.toString())
                        .putString("document_path", localFile.getAbsolutePath())
                        .apply();
                watchDocumentFile();
                if (!writable) {
                    Toast.makeText(this,
                            "Opened a read-only document copy. Changes cannot be saved to its source.",
                            Toast.LENGTH_LONG).show();
                }
                if (nvimStarted) {
                    openPathInNeovim(localFile.getAbsolutePath());
                } else {
                    pendingOpenPath = localFile.getAbsolutePath();
                }
            });
        } catch (Exception error) {
            runOnUiThread(() -> {
                if (!destroyed) {
                    Toast.makeText(this, "Could not open document: " + error.getMessage(),
                            Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to the provider's last path segment.
        }
        String fallback = uri.getLastPathSegment();
        return fallback == null || fallback.isEmpty() ? "document" : fallback;
    }

    private void restoreDocumentState() {
        String uriText = getPreferences(MODE_PRIVATE).getString("document_uri", null);
        String path = getPreferences(MODE_PRIVATE).getString("document_path", null);
        if (uriText == null || path == null) {
            return;
        }
        File file = new File(path);
        if (!file.isFile()) {
            return;
        }
        Uri uri = Uri.parse(uriText);
        boolean hasRead = false;
        boolean hasWrite = false;
        for (android.content.UriPermission permission
                : getContentResolver().getPersistedUriPermissions()) {
            if (uri.equals(permission.getUri())) {
                hasRead = permission.isReadPermission();
                hasWrite = permission.isWritePermission();
                break;
            }
        }
        // Always restore the private working copy. If the provider grant
        // expired, keep it editable locally but disable syncing to the source.
        currentDocumentUri = hasRead ? uri : null;
        currentDocumentFile = file;
        currentDocumentWritable = hasRead && hasWrite;
        pendingOpenPath = file.getAbsolutePath();
        watchDocumentFile();
        if (!currentDocumentWritable) {
            Toast.makeText(this,
                    "Restored the local document copy; its original provider is not writable.",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void openPathInNeovim(String path) {
        String quoted = path.replace("'", "''");
        if (!inputView.sendCommand("execute 'edit ' . fnameescape('" + quoted + "')")) {
            Toast.makeText(this, "Could not send the file path to Neovim",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void watchDocumentFile() {
        if (documentObserver != null) {
            documentObserver.stopWatching();
            documentObserver = null;
        }
        if (!currentDocumentWritable || currentDocumentFile == null) {
            return;
        }
        File parent = currentDocumentFile.getParentFile();
        if (parent == null) {
            return;
        }
        String targetName = currentDocumentFile.getName();
        documentObserver = new FileObserver(parent.getAbsolutePath(),
                FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String path) {
                if (targetName.equals(path)
                        && (event & (FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO)) != 0) {
                    mainHandler.removeCallbacks(syncDocumentRunnable);
                    mainHandler.postDelayed(syncDocumentRunnable, 120L);
                }
            }
        };
        documentObserver.startWatching();
    }

    private void syncDocumentToUri() {
        Uri uri = currentDocumentUri;
        File file = currentDocumentFile;
        if (destroyed || !currentDocumentWritable
                || uri == null || file == null || !file.isFile()) {
            return;
        }
        new Thread(() -> {
            try {
                synchronized (documentSyncLock) {
                    try (InputStream input = new FileInputStream(file);
                         OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
                        if (output == null) {
                            throw new IOException("Document provider returned no output stream");
                        }
                        byte[] buffer = new byte[16384];
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            output.write(buffer, 0, count);
                        }
                        output.flush();
                    }
                }
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!destroyed) {
                        Toast.makeText(this, "Could not save document: " + error.getMessage(),
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "document-saveback").start();
    }

    private void startNeovim() {
        new Thread(() -> {
            try {
                File runtime = installRuntime();
                RuntimeManager.SystemEnvironment system =
                        new RuntimeManager(this).prepareActiveSystem(
                                getPreferences(MODE_PRIVATE).getString("system_display_name", "Default"));

                File home = system.homeDirectory;
                File clipboard = new File(home, ".local/share/nvim-android/clipboard");
                if (!clipboard.isDirectory() && !clipboard.mkdirs()) {
                    throw new IOException("Could not create Neovim's private clipboard directory");
                }
                copyAssetFile("neovim/clipboard.lua",
                        new File(clipboard, "provider.lua"));
                File clipboardInput = new File(clipboard, "clipboard-in.json");
                if (!clipboardInput.isFile()) {
                    writeClipboardInput(clipboard, "");
                }

                File executable = new File(
                        getApplicationInfo().nativeLibraryDir, "libnvim.so");
                if (!executable.canExecute()) {
                    throw new IOException(
                            "Neovim executable is missing or not executable: " + executable);
                }

                String result;
                synchronized (nativeLock) {
                    if (destroyed) {
                        return;
                    }
                    result = nativeStart(
                            executable.getAbsolutePath(),
                            system.buildProcessEnvironment(
                                    runtime.getAbsolutePath(), clipboard.getAbsolutePath()));
                }

                runOnUiThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    if ("Neovim process started".equals(result)) {
                        nvimStarted = true;
                        inputView.setInputSink(this::nativeInput);
                        inputView.setShareSink(this::shareClipboard);
                        inputView.setClipboardSink(this::copyTextToAndroidClipboard);
                        inputView.setUiSizeSink((columns, rows) -> {
                            boolean attached = nativeUiAttach(columns, rows);
                            if (attached) {
                                nvimUiAttached = true;
                                nativeUiFocus(hasWindowFocus());
                            }
                            return attached;
                        });
                        inputView.setMouseSink(this::nativeMouse);
                        inputView.requestFocus();
                        inputView.sendCommand(
                                "lua local info = vim.api.nvim_get_option_info2('mouse', { scope = 'global' }); if not info.was_set then vim.o.mouse = 'a' end");
                        if (pendingOpenPath != null) {
                            openPathInNeovim(pendingOpenPath);
                            pendingOpenPath = null;
                        }
                        startClipboardIntegration(clipboard);
                        showSystemKeyboard();
                        mainHandler.post(this::promptForSharedStorageAccess);
                    } else {
                        Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!destroyed) {
                        Toast.makeText(
                                this,
                                "Neovim startup failed: " + error.getMessage(),
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "nvim-bootstrap").start();
    }

    /** Invoked by the JNI output thread. NvimInputView posts parsing to the UI thread. */
    @SuppressWarnings("unused")
    private void onNvimData(byte[] data) {
        if (!destroyed && inputView != null) {
            inputView.onNvimData(data);
        }
    }

    /** Called when Neovim exits, for example after :q or :qa. */
    @SuppressWarnings("unused")
    private void onNvimExit() {
        if (!destroyed) {
            runOnUiThread(() -> {
                if (!destroyed) {
                    nvimStarted = false;
                    nvimUiAttached = false;
                    finish();
                }
            });
        }
    }

    private void showSystemKeyboard() {
        if (inputView == null) {
            return;
        }
        inputView.post(() -> {
            InputMethodManager manager = (InputMethodManager)
                    getSystemService(Context.INPUT_METHOD_SERVICE);
            if (manager != null) {
                manager.showSoftInput(inputView, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    @Override
    public void onBackPressed() {
        if (nvimStarted && inputView != null) {
            long now = SystemClock.uptimeMillis();
            if (lastBackPressUptime != 0L
                    && now - lastBackPressUptime < BACK_EXIT_INTERVAL_MS) {
                lastBackPressUptime = 0L;
                super.onBackPressed();
                return;
            }

            lastBackPressUptime = now;
            if (inputView.sendEscape()) {
                Toast.makeText(this, "Press Back again to exit", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        super.onBackPressed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (nvimStarted && nvimUiAttached) {
            nativeUiFocus(hasFocus);
            if (hasFocus) {
                showSystemKeyboard();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nvimStarted) {
            showSystemKeyboard();
        }
    }


    private void promptForSharedStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()
                    || getPreferences(MODE_PRIVATE).getBoolean(
                            "shared_storage_prompted", false)) {
                return;
            }

            getPreferences(MODE_PRIVATE).edit()
                    .putBoolean("shared_storage_prompted", true)
                    .apply();
            new AlertDialog.Builder(this)
                    .setTitle("Enable shared storage browsing?")
                    .setMessage(
                            "To browse paths such as /sdcard/ directly in Neovim, Android "
                            + "requires the optional All files access setting. This grants "
                            + "Neovim read/write access to most shared-storage files. It "
                            + "does not grant access to other apps' private data or "
                            + "Android/data. You can keep using document sharing without it.")
                    .setPositiveButton("Open settings", (dialog, which) -> {
                        try {
                            Intent settings = new Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(settings);
                        } catch (Exception unavailable) {
                            try {
                                startActivity(new Intent(
                                        Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                            } catch (Exception ignored) {
                                Toast.makeText(this,
                                        "Open Settings > Apps > Neovim > All files access",
                                        Toast.LENGTH_LONG).show();
                            }
                        }
                    })
                    .setNegativeButton("Not now", null)
                    .show();
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, 4102);
        }
    }

    private File installRuntime() throws IOException {
        File appRoot = new File(getFilesDir(), "neovim");
        if (!appRoot.isDirectory() && !appRoot.mkdirs()) {
            throw new IOException("Could not create " + appRoot);
        }

        File runtime = new File(appRoot, "runtime");
        File marker = new File(appRoot, "runtime.version");
        File staging = new File(appRoot, "runtime.installing");
        File backup = new File(appRoot, "runtime.previous");

        if (backup.exists()) {
            boolean committedRuntime = runtime.isDirectory() && marker.isFile();
            if (committedRuntime) {
                try {
                    committedRuntime = RUNTIME_VERSION.equals(readRuntimeVersion(marker));
                } catch (IOException unreadableMarker) {
                    committedRuntime = false;
                }
            }

            if (committedRuntime) {
                deleteRecursively(backup);
            } else {
                // A crash may have happened after the staged runtime replaced
                // the old directory but before its version marker was committed.
                // In that case the backup is the last known-good runtime.
                if (runtime.exists()) {
                    deleteRecursively(runtime);
                }
                if (!backup.renameTo(runtime)) {
                    throw new IOException("Could not recover the previous Neovim runtime");
                }
            }
        }

        if (runtime.isDirectory() && marker.isFile()
                && RUNTIME_VERSION.equals(readRuntimeVersion(marker))) {
            deleteRecursively(staging);
            return runtime;
        }

        deleteRecursively(staging);
        if (!staging.mkdirs()) {
            throw new IOException("Could not create runtime staging directory");
        }

        boolean previousRuntimeMoved = false;
        boolean newRuntimeInstalled = false;
        try {
            copyAssetTree("neovim/runtime", staging);

            if (runtime.exists()) {
                if (!runtime.renameTo(backup)) {
                    throw new IOException("Could not move the previous Neovim runtime");
                }
                previousRuntimeMoved = true;
            }

            if (!staging.renameTo(runtime)) {
                throw new IOException("Could not install the Neovim runtime");
            }
            newRuntimeInstalled = true;

            File markerTemporary = new File(appRoot, "runtime.version.tmp");
            try (FileOutputStream output = new FileOutputStream(markerTemporary)) {
                output.write((RUNTIME_VERSION + "\n").getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }

            if (marker.exists() && !marker.delete()) {
                throw new IOException("Could not replace the Neovim runtime version marker");
            }
            if (!markerTemporary.renameTo(marker)) {
                throw new IOException("Could not commit the Neovim runtime version marker");
            }
        } catch (IOException failure) {
            if (newRuntimeInstalled) {
                try {
                    deleteRecursively(runtime);
                } catch (IOException ignored) {
                    // Preserve the original installation error.
                }
            }
            if (previousRuntimeMoved && backup.exists()
                    && !backup.renameTo(runtime)) {
                failure.addSuppressed(
                        new IOException("Could not restore the previous Neovim runtime"));
            }
            try {
                deleteRecursively(staging);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }

        deleteRecursively(backup);
        return runtime;
    }

    private String readRuntimeVersion(File marker) throws IOException {
        try (InputStream input = new FileInputStream(marker)) {
            byte[] data = new byte[64];
            int count = 0;
            while (count < data.length) {
                int read = input.read(data, count, data.length - count);
                if (read < 0) {
                    break;
                }
                count += read;
            }
            if (count == data.length || input.read() != -1) {
                return "";
            }
            return new String(data, 0, count, StandardCharsets.UTF_8).trim();
        }
    }

    private void deleteRecursively(File file) throws IOException {
        if (!file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) {
                throw new IOException("Could not list " + file);
            }
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            throw new IOException("Could not remove " + file);
        }
    }

    private void copyAssetFile(String assetPath, File destination) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create " + parent);
        }
        try (InputStream input = getAssets().open(assetPath);
             FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            output.flush();
            output.getFD().sync();
        }
    }

    private void copyAssetTree(String assetPath, File destination) throws IOException {
        String[] children = getAssets().list(assetPath);
        if (children == null) {
            throw new IOException("Could not list bundled asset " + assetPath);
        }
        if (children.length == 0) {
            File parent = destination.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Could not create " + parent);
            }
            try (InputStream input = getAssets().open(assetPath);
                 FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
                output.flush();
                output.getFD().sync();
            } catch (FileNotFoundException emptyDirectory) {
                if (!destination.exists() && !destination.mkdirs()) {
                    throw new IOException("Could not create empty runtime directory "
                            + destination, emptyDirectory);
                }
            }
            return;
        }

        if (!destination.exists() && !destination.mkdirs()) {
            throw new IOException("Could not create " + destination);
        }
        for (String child : children) {
            copyAssetTree(assetPath + "/" + child, new File(destination, child));
        }
    }

    @Override
    protected void onDestroy() {
        if (currentDocumentWritable) {
            mainHandler.removeCallbacks(syncDocumentRunnable);
            syncDocumentToUri();
        }
        destroyed = true;
        nvimUiAttached = false;
        mainHandler.removeCallbacks(syncDocumentRunnable);
        mainHandler.removeCallbacks(publishClipboardRunnable);
        if (clipboardObserver != null) {
            clipboardObserver.stopWatching();
            clipboardObserver = null;
        }
        if (clipboardManager != null && clipboardListener != null) {
            clipboardManager.removePrimaryClipChangedListener(clipboardListener);
            clipboardListener = null;
        }
        if (documentObserver != null) {
            documentObserver.stopWatching();
            documentObserver = null;
        }
        synchronized (nativeLock) {
            nativeStop();
        }
        super.onDestroy();
    }
}
