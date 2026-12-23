package com.soulz3r.nvim;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

public final class MainActivity extends Activity {
    static {
        System.loadLibrary("nvim_android");
    }

    private TextView status;

    private native String nativeStart(String executable, String runtime);
    private native void nativeStop();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        status = new TextView(this);
        status.setText("Preparing Neovim...");
        status.setTextSize(18);
        status.setTextColor(0xffd8dee9);
        status.setGravity(Gravity.CENTER);
        status.setPadding(24, 24, 24, 24);
        status.setBackgroundColor(0xff171b22);
        setContentView(status);

        new Thread(() -> {
            try {
                File root = new File(getFilesDir(), "neovim");
                File runtime = new File(root, "runtime");
                copyAssetTree("neovim/runtime", runtime);

                // Android only permits app-launched executables from APK-extracted
                // nativeLibraryDir on modern target SDKs. libnvim.so is the
                // Neovim PIE executable, packaged beside our JNI shared library.
                File executable = new File(
                    getApplicationInfo().nativeLibraryDir,
                    "libnvim.so"
                );
                if (!executable.canExecute()) {
                    throw new IOException("Neovim executable is missing or not executable: "
                        + executable);
                }

                String result = nativeStart(
                    executable.getAbsolutePath(),
                    runtime.getAbsolutePath()
                );

                runOnUiThread(() -> status.setText(result));
            } catch (Exception error) {
                runOnUiThread(() -> status.setText(
                    "Neovim startup failed:\n\n" + error.getMessage()
                ));
            }
        }, "nvim-bootstrap").start();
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
            copyAssetTree(assetPath + "/" + child,
                          new File(destination, child));
        }
    }

    @Override
    protected void onDestroy() {
        nativeStop();
        super.onDestroy();
    }
}
