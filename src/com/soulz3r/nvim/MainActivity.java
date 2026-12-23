package com.soulz3r.nvim;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

public final class MainActivity extends Activity {
    static { System.loadLibrary("nvim_android"); }
    private TextView status;
    private NvimInputView inputView;
    private final Object nativeLock = new Object();
    private volatile boolean destroyed;
    private native String nativeStart(String executable, String runtime);
    private native boolean nativeInput(String input);
    private native void nativeStop();

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff171b22);
        status = new TextView(this);
        status.setText("Preparing Neovim...");
        status.setTextSize(15);
        status.setTextColor(0xffd8dee9);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPadding(20,12,20,12);
        root.addView(status,new LinearLayout.LayoutParams(-1,-2));
        inputView = new NvimInputView(this);
        root.addView(inputView,new LinearLayout.LayoutParams(-1,0,1f));
        setContentView(root);
        inputView.requestFocus();
        startNeovim();
    }

    private void startNeovim() {
        new Thread(() -> {
            try {
                File root = new File(getFilesDir(),"neovim");
                File runtime = new File(root,"runtime");
                copyAssetTree("neovim/runtime",runtime);
                File executable = new File(getApplicationInfo().nativeLibraryDir,"libnvim.so");
                if (!executable.canExecute())
                    throw new IOException("Neovim executable is missing or not executable: "+executable);
                String result;
                synchronized (nativeLock) {
                    if (destroyed) return;
                    result = nativeStart(executable.getAbsolutePath(),runtime.getAbsolutePath());
                }
                runOnUiThread(() -> {
                    if (destroyed) return;
                    status.setText(result);
                    if (result.startsWith("Neovim started.")) {
                        inputView.setInputSink(this::nativeInput);
                        inputView.requestFocus();
                        showSystemKeyboard();
                    }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!destroyed)
                        status.setText("Neovim startup failed:\n\n"+error.getMessage());
                });
            }
        },"nvim-bootstrap").start();
    }

    private void showSystemKeyboard() {
        inputView.post(() -> {
            InputMethodManager manager = (InputMethodManager)getSystemService(Context.INPUT_METHOD_SERVICE);
            if (manager != null) manager.showSoftInput(inputView,InputMethodManager.SHOW_IMPLICIT);
        });
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && inputView != null) showSystemKeyboard();
    }
    @Override protected void onResume() {
        super.onResume();
        if (inputView != null) showSystemKeyboard();
    }

    private void copyAssetTree(String assetPath,File destination) throws IOException {
        String[] children = getAssets().list(assetPath);
        if (children == null || children.length == 0) {
            File parent = destination.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs())
                throw new IOException("Could not create "+parent);
            try (InputStream input=getAssets().open(assetPath);
                 FileOutputStream output=new FileOutputStream(destination)) {
                byte[] buffer=new byte[16384]; int count;
                while ((count=input.read(buffer)) != -1) output.write(buffer,0,count);
            }
            return;
        }
        if (!destination.exists() && !destination.mkdirs())
            throw new IOException("Could not create "+destination);
        for (String child:children) copyAssetTree(assetPath+"/"+child,new File(destination,child));
    }

    @Override protected void onDestroy() {
        destroyed = true;
        synchronized (nativeLock) {
            nativeStop();
        }
        super.onDestroy();
    }
}
