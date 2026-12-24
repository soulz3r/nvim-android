package com.soulz3r.nvim;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

public final class MainActivity extends Activity {
    static {
        System.loadLibrary("nvim_android");
    }

    private NvimInputView inputView;
    private final Object nativeLock = new Object();
    private volatile boolean destroyed;
    private volatile boolean nvimStarted;

    private native String nativeStart(String executable, String runtime, String homeDirectory);
    private native boolean nativeUiAttach(int columns, int rows);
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

                view.setPadding(
                        safe.left,
                        safe.top,
                        safe.right,
                        Math.max(safe.bottom, ime.bottom));
                return insets;
            });
        }

        inputView = new NvimInputView(this);
        root.addView(inputView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        root.requestApplyInsets();
        inputView.requestFocus();
        startNeovim();
    }

    private void startNeovim() {
        new Thread(() -> {
            try {
                File appRoot = new File(getFilesDir(), "neovim");
                File runtime = new File(appRoot, "runtime");
                copyAssetTree("neovim/runtime", runtime);

                File home = new File(getFilesDir(), "home");
                File config = new File(home, ".config");
                File data = new File(home, ".local/share");
                File state = new File(home, ".local/state");
                File cache = new File(home, ".cache");
                if ((!home.exists() && !home.mkdirs())
                        || (!config.exists() && !config.mkdirs())
                        || (!data.exists() && !data.mkdirs())
                        || (!state.exists() && !state.mkdirs())
                        || (!cache.exists() && !cache.mkdirs())) {
                    throw new IOException("Could not create Neovim's private home directories");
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
                            runtime.getAbsolutePath(),
                            home.getAbsolutePath());
                }

                runOnUiThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    if ("Neovim process started".equals(result)) {
                        nvimStarted = true;
                        inputView.setInputSink(this::nativeInput);
                        inputView.setUiSizeSink(this::nativeUiAttach);
                        inputView.setMouseSink(this::nativeMouse);
                        inputView.requestFocus();
                        showSystemKeyboard();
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
        if (nvimStarted && inputView != null && inputView.sendEscape()) {
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && nvimStarted) {
            showSystemKeyboard();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nvimStarted) {
            showSystemKeyboard();
        }
    }

    private void copyAssetTree(String assetPath, File destination) throws IOException {
        String[] children = getAssets().list(assetPath);
        if (children == null || children.length == 0) {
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
        destroyed = true;
        synchronized (nativeLock) {
            nativeStop();
        }
        super.onDestroy();
    }
}
