package com.soulz3r.nvim;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

public final class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        TextView message = new TextView(this);
        message.setText("Neovim Android\n\nNative engine initializing...");
        message.setTextSize(20);
        message.setGravity(Gravity.CENTER);

        setContentView(message);
    }
}

