package com.soulz3r.nvim;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;

public final class NvimInputView extends View {
    public interface InputSink { boolean send(String input); }
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private InputSink inputSink;

    public NvimInputView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        setBackgroundColor(Color.rgb(23,27,34));
        paint.setColor(Color.rgb(180,190,204));
        paint.setTextSize(15f*getResources().getDisplayMetrics().scaledDensity);
        paint.setTypeface(Typeface.MONOSPACE);
    }
    public void setInputSink(InputSink sink) { inputSink = sink; }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawText("Neovim is running",20,36,paint);
        canvas.drawText("System keyboard input is connected through MessagePack RPC.",20,62,paint);
        canvas.drawText("The editor grid renderer is the next milestone.",20,88,paint);
    }
    @Override public boolean onCheckIsTextEditor() { return true; }

    @Override public BaseInputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        return new BaseInputConnection(this,true) {
            @Override public boolean commitText(CharSequence text,int newCursorPosition) {
                boolean ok = super.commitText(text,newCursorPosition);
                if (text != null && text.length() > 0) sendText(text.toString());
                return ok;
            }
            @Override public boolean setComposingText(CharSequence text,int newCursorPosition) {
                return super.setComposingText(text,newCursorPosition);
            }
            @Override public boolean deleteSurroundingText(int beforeLength,int afterLength) {
                boolean ok = super.deleteSurroundingText(beforeLength,afterLength);
                if (beforeLength > 0) sendKeys("<BS>",beforeLength);
                if (afterLength > 0) sendKeys("<Del>",afterLength);
                return ok;
            }
            @Override public boolean sendKeyEvent(KeyEvent event) { return handleHardwareKey(event); }
            @Override public boolean performEditorAction(int actionCode) {
                if (actionCode == EditorInfo.IME_ACTION_DONE || actionCode == EditorInfo.IME_ACTION_GO
                        || actionCode == EditorInfo.IME_ACTION_SEARCH || actionCode == EditorInfo.IME_ACTION_SEND) {
                    send("<CR>"); return true;
                }
                return false;
            }
        };
    }

    private void sendKeys(String key,int count) {
        StringBuilder out=new StringBuilder(key.length()*count);
        for(int i=0;i<count;i++) out.append(key);
        send(out.toString());
    }
    private void sendText(String text) {
        StringBuilder out=new StringBuilder(text.length());
        for(int i=0;i<text.length();i++) {
            switch(text.charAt(i)) {
                case '<': out.append("<LT>"); break;
                case '\n': case '\r': out.append("<CR>"); break;
                case '\t': out.append("<Tab>"); break;
                case '\b': out.append("<BS>"); break;
                default: out.append(text.charAt(i)); break;
            }
        }
        send(out.toString());
    }
    private void send(String value) {
        if(inputSink != null && !value.isEmpty()) inputSink.send(value);
    }

    private boolean handleHardwareKey(KeyEvent event) {
        if(event.getAction()!=KeyEvent.ACTION_DOWN) return true;
        int code=event.getKeyCode();
        if(code==KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) { send("<C-Space>"); return true; }
        String special=specialKey(code);
        if(special!=null) { send(withModifiers(event,special)); return true; }
        int unicode=event.getUnicodeChar(event.getMetaState());
        if(unicode!=0 && !event.isCtrlPressed() && !event.isAltPressed()) {
            sendText(new String(Character.toChars(unicode))); return true;
        }
        if((event.isCtrlPressed() || event.isAltPressed())
                && code>=KeyEvent.KEYCODE_A && code<=KeyEvent.KEYCODE_Z) {
            char letter=(char)('a'+code-KeyEvent.KEYCODE_A);
            send(withModifiers(event,String.valueOf(letter))); return true;
        }
        return false;
    }
    private String withModifiers(KeyEvent event,String key) {
        if (!event.isCtrlPressed() && !event.isAltPressed() && !event.isShiftPressed())
            return key;
        String inner = key.startsWith("<") && key.endsWith(">")
                ? key.substring(1,key.length()-1) : key;
        StringBuilder out=new StringBuilder("<");
        if(event.isCtrlPressed()) out.append("C-");
        if(event.isAltPressed()) out.append("A-");
        if(event.isShiftPressed()) out.append("S-");
        return out.append(inner).append(">").toString();
    }
    private String specialKey(int code) {
        switch(code) {
            case KeyEvent.KEYCODE_ENTER:return "<CR>";
            case KeyEvent.KEYCODE_DEL:return "<BS>";
            case KeyEvent.KEYCODE_FORWARD_DEL:return "<Del>";
            case KeyEvent.KEYCODE_TAB:return "<Tab>";
            case KeyEvent.KEYCODE_ESCAPE:return "<Esc>";
            case KeyEvent.KEYCODE_DPAD_UP:return "<Up>";
            case KeyEvent.KEYCODE_DPAD_DOWN:return "<Down>";
            case KeyEvent.KEYCODE_DPAD_LEFT:return "<Left>";
            case KeyEvent.KEYCODE_DPAD_RIGHT:return "<Right>";
            case KeyEvent.KEYCODE_MOVE_HOME:return "<Home>";
            case KeyEvent.KEYCODE_MOVE_END:return "<End>";
            case KeyEvent.KEYCODE_PAGE_UP:return "<PageUp>";
            case KeyEvent.KEYCODE_PAGE_DOWN:return "<PageDown>";
            case KeyEvent.KEYCODE_INSERT:return "<Insert>";
            case KeyEvent.KEYCODE_F1:return "<F1>";
            case KeyEvent.KEYCODE_F2:return "<F2>";
            case KeyEvent.KEYCODE_F3:return "<F3>";
            case KeyEvent.KEYCODE_F4:return "<F4>";
            case KeyEvent.KEYCODE_F5:return "<F5>";
            case KeyEvent.KEYCODE_F6:return "<F6>";
            case KeyEvent.KEYCODE_F7:return "<F7>";
            case KeyEvent.KEYCODE_F8:return "<F8>";
            case KeyEvent.KEYCODE_F9:return "<F9>";
            case KeyEvent.KEYCODE_F10:return "<F10>";
            case KeyEvent.KEYCODE_F11:return "<F11>";
            case KeyEvent.KEYCODE_F12:return "<F12>";
            default:return null;
        }
    }
    @Override public boolean onTouchEvent(MotionEvent event) {
        if(event.getAction()==MotionEvent.ACTION_UP) {
            requestFocus();
            InputMethodManager manager=(InputMethodManager)getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if(manager!=null) manager.showSoftInput(this,InputMethodManager.SHOW_IMPLICIT);
            performClick();
        }
        return true;
    }
    @Override public boolean performClick() { super.performClick(); return true; }
    @Override public boolean onKeyDown(int keyCode,KeyEvent event) {
        return handleHardwareKey(event) || super.onKeyDown(keyCode,event);
    }
}
