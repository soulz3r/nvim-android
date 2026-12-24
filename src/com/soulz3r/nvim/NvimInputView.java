package com.soulz3r.nvim;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.ActionMode;
import android.view.ContextMenu;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A small ext_linegrid UI client for Neovim.
 *
 * The view owns the screen grid and consumes the MessagePack-RPC byte stream
 * delivered by the JNI bridge. It deliberately uses Android Canvas instead
 * of emulating a terminal.
 */
public final class NvimInputView extends View {
    public interface InputSink {
        boolean send(String input);
    }

    public interface UiSizeSink {
        boolean resize(int columns, int rows);
    }

    public interface MouseSink {
        boolean send(String button, String action, String modifiers,
                     int grid, int row, int column);
    }

    public interface ShareSink {
        void shareClipboard(String title);
    }

    public interface ClipboardSink {
        void copyText(String text);
    }

    private static final int ACTION_COPY = 1;
    private static final int ACTION_PASTE = 2;
    private static final int ACTION_SELECT_ALL = 3;
    private static final int ACTION_MORE = 4;

    private static final int CONTEXT_SELECT_ALL = 11;
    private static final int CONTEXT_SELECT_TO_TOP = 12;
    private static final int CONTEXT_SELECT_TO_BOTTOM = 13;
    private static final int CONTEXT_CUT = 14;
    private static final int CONTEXT_COPY_MESSAGES = 15;
    private static final int CONTEXT_SHARE_SELECTED = 16;
    private static final int CONTEXT_SHARE_MESSAGES = 17;

    private static final int DEFAULT_FG = Color.rgb(216, 222, 233);
    private static final int DEFAULT_BG = Color.rgb(23, 27, 34);

    /*
     * Neovim's built-in intro needs at least 50 columns and about 21 rows.
     * Keep a little room beyond those thresholds so statuslines and rounding
     * cannot make the intro disappear on compact phone displays.
     */
    private static final int STARTUP_TARGET_COLUMNS = 52;
    private static final int STARTUP_TARGET_ROWS = 23;
    private static final float PREFERRED_TEXT_SIZE_SP = 15f;
    private static final float MIN_TEXT_SIZE_DP = 9.5f;

    private static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CONTAINER_ITEMS = 100000;
    private static final int MAX_GRID_CELLS = 262144;
    private static final long MAX_TOTAL_GRID_CELLS = 1048576L;

    private static final class Cell {
        final String text;
        final int highlight;

        Cell(String text, int highlight) {
            this.text = text;
            this.highlight = highlight;
        }
    }

    private static final Cell BLANK_CELL = new Cell(" ", 0);

    private static final class CompletionItem {
        String word = "";
        String kind = "";
        String menu = "";
    }

    private static final class CommandLineState {
        String text = "";
        String prefix = "";
        String prompt = "";
        String special = "";
        int position;
        int indent;
        int level;
        boolean specialShift;
    }

    private static final class GridPosition {
        float row;
        float column;
        int compIndex;
        boolean floating;
        boolean visible = true;
    }

    private static final class CursorStyle {
        String shape = "block";
        int cellPercentage = 100;
        int blinkWait;
        int blinkOn;
        int blinkOff;
        int attrId;
        boolean hasAttrId;
    }

    private static final class Highlight {
        int foreground = DEFAULT_FG;
        int background = DEFAULT_BG;
        int special = DEFAULT_FG;
        boolean hasForeground;
        boolean hasBackground;
        boolean bold;
        boolean italic;
        boolean underline;
        boolean undercurl;
        boolean underdouble;
        boolean underdotted;
        boolean underdashed;
        boolean strikethrough;
        boolean overline;
        boolean dim;
        boolean conceal;
        boolean reverse;
        int blend;
    }

    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Map<Integer, Highlight> highlights = new HashMap<>();
    private final Map<Integer, CursorStyle> cursorStyles = new HashMap<>();
    private final Map<Integer, Cell[][]> grids = new HashMap<>();
    private final Map<Integer, GridPosition> gridPositions = new HashMap<>();
    private final List<CompletionItem> popupItems = new ArrayList<>();
    private final List<String> commandBlockLines = new ArrayList<>();
    private final Map<Integer, CommandLineState> commandLineStates = new HashMap<>();
    private final Object parserLock = new Object();

    private InputSink inputSink;
    private UiSizeSink uiSizeSink;
    private MouseSink mouseSink;
    private ShareSink shareSink;
    private ClipboardSink clipboardSink;
    private ActionMode selectionActionMode;
    private float contextAnchorX;
    private float contextAnchorY;
    private boolean commandBlockSelectionActive;
    private int commandBlockSelectionAnchorLine = -1;
    private int commandBlockSelectionAnchorColumn;
    private int commandBlockSelectionFocusLine = -1;
    private int commandBlockSelectionFocusColumn;
    private int messageHandleDragging;
    private boolean touchPressed;
    private boolean touchScrolling;
    private boolean touchMousePressed;
    private boolean touchCommandBlock;
    private boolean selectionContextIsCommandBlock;
    private boolean longPressTriggered;
    private boolean longPressMoved;
    private boolean mouseEnabled = true;
    private float touchStartX;
    private float touchStartY;
    private final Runnable longPressRunnable = () -> {
        if (touchPressed && !touchScrolling && !touchMousePressed) {
            touchCommandBlock = isCommandBlockAt(touchStartY);
            if (touchCommandBlock) {
                selectCommandBlockWordAt(touchStartX, touchStartY);
            } else {
                sendMouse("press", touchStartX, touchStartY);
                touchMousePressed = true;
            }
            longPressTriggered = true;
            selectionContextIsCommandBlock = touchCommandBlock;
            if (!touchCommandBlock) {
                send("viw");
            }
            /*
             * Do not start Android ActionMode while the pointer is still down.
             * Starting contextual action mode can cancel/intercept the active
             * gesture on some Android versions, which stops our command-block
             * drag selection and can send the user back to the editor. Keep
             * ownership of the gesture until ACTION_UP, then show the toolbar.
             */
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        }
    };
    private float touchLastY;
    private float touchScrollRemainder;
    private byte[] pending = new byte[8192];
    private int pendingSize;

    private int gridColumns;
    private int gridRows;
    private int cursorGrid = 1;
    private int cursorColumn;
    private int cursorRow;
    private int currentModeIndex;
    private int popupSelected = -1;
    private int popupRow;
    private int popupColumn;
    private int popupGrid = 1;
    private int popupFirstVisible;
    private boolean popupVisible;
    private String commandLineText = "";
    private String commandLinePrefix = "";
    private String commandLinePrompt = "";
    private String commandLineSpecial = "";
    private boolean commandLineSpecialShift;
    private int commandLinePosition;
    private int commandLineIndent;
    private int commandLineLevel;
    private boolean commandLineVisible;
    private float popupLeft;
    private float popupTop;
    private float popupWidth;
    private float popupHeight;
    private boolean cursorStyleEnabled;
    private boolean cursorVisible = true;
    private boolean cursorBusy;
    private final Runnable cursorBlinkRunnable = new Runnable() {
        @Override
        public void run() {
            CursorStyle style = cursorStyles.get(currentModeIndex);
            if (!cursorStyleEnabled || cursorBusy || style == null
                    || style.blinkOn <= 0 || style.blinkOff <= 0) {
                cursorVisible = true;
                invalidate();
                return;
            }
            cursorVisible = !cursorVisible;
            invalidate();
            postDelayed(this, cursorVisible ? style.blinkOn : style.blinkOff);
        }
    };
    private int defaultForeground = DEFAULT_FG;
    private int defaultBackground = DEFAULT_BG;
    private float cellWidth;
    private float cellHeight;
    private float baselineOffset;
    private int lastSentColumns;
    private int lastSentRows;
    private String currentMode = "normal";

    public NvimInputView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        setLongClickable(true);
        setOnCreateContextMenuListener((menu, view, menuInfo) -> {
            menu.add(Menu.NONE, CONTEXT_SELECT_ALL, Menu.NONE, "Select all")
                    .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
            menu.add(Menu.NONE, CONTEXT_SELECT_TO_TOP, Menu.NONE, "Select to top")
                    .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
            menu.add(Menu.NONE, CONTEXT_SELECT_TO_BOTTOM, Menu.NONE, "Select to bottom")
                    .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
            if (!selectionContextIsCommandBlock) {
                menu.add(Menu.NONE, CONTEXT_CUT, Menu.NONE, "Cut")
                        .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
            }
            menu.add(Menu.NONE, CONTEXT_COPY_MESSAGES, Menu.NONE, "Copy :messages")
                    .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
            menu.add(Menu.NONE, CONTEXT_SHARE_SELECTED, Menu.NONE, "Share selected text")
                    .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
            menu.add(Menu.NONE, CONTEXT_SHARE_MESSAGES, Menu.NONE, "Share :messages")
                    .setOnMenuItemClickListener(this::handleTouchContextMenuItem);
        });
        setBackgroundColor(DEFAULT_BG);

        textPaint.setColor(DEFAULT_FG);
        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setSubpixelText(true);
        updateCellMetrics(0, 0);
        fillPaint.setStyle(Paint.Style.FILL);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(Math.max(1f, getResources().getDisplayMetrics().density));
    }

    /**
     * Chooses the largest readable font that leaves enough grid cells for
     * Neovim's native intro screen. The intro is intentionally suppressed by
     * Neovim when the grid is too narrow or too short, so sizing the Android
     * view from a fixed font size is not sufficient on phones.
     */
    private void updateCellMetrics(int availableWidth, int availableHeight) {
        android.util.DisplayMetrics display =
                getResources().getDisplayMetrics();
        float minimumSize = MIN_TEXT_SIZE_DP * display.density;
        float preferredSize = PREFERRED_TEXT_SIZE_SP * display.scaledDensity;
        float selectedSize = preferredSize;

        if (availableWidth > 0 && availableHeight > 0) {
            textPaint.setTextSize(minimumSize);
            if (fitsStartupGrid(availableWidth, availableHeight)) {
                float low = minimumSize;
                float high = Math.max(minimumSize, preferredSize);

                // Find the largest size that still gives the startup grid
                // enough columns and rows. A fixed number of iterations is
                // deterministic and more than precise enough for pixel sizing.
                for (int iteration = 0; iteration < 16; iteration++) {
                    float candidate = (low + high) * 0.5f;
                    textPaint.setTextSize(candidate);
                    if (fitsStartupGrid(availableWidth, availableHeight)) {
                        low = candidate;
                    } else {
                        high = candidate;
                    }
                }
                selectedSize = low;
            } else {
                // Extremely compact windows still get the smallest supported
                // text size instead of silently shrinking the Neovim grid.
                selectedSize = minimumSize;
            }
        }

        textPaint.setTextSize(selectedSize);
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float lineHeight = Math.max(1f,
                metrics.descent - metrics.ascent + metrics.leading);
        cellWidth = measureCellWidth();
        cellHeight = Math.max(1f, (float) Math.ceil(lineHeight));
        baselineOffset = (cellHeight - lineHeight) * 0.5f - metrics.ascent;
    }

    private boolean fitsStartupGrid(int availableWidth, int availableHeight) {
        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        float lineHeight = Math.max(1f,
                metrics.descent - metrics.ascent + metrics.leading);
        float candidateCellWidth = measureCellWidth();
        float candidateCellHeight = Math.max(1f, (float) Math.ceil(lineHeight));
        return availableWidth / candidateCellWidth >= STARTUP_TARGET_COLUMNS
                && availableHeight / candidateCellHeight >= STARTUP_TARGET_ROWS;
    }

    /*
     * The intro logo uses box-drawing characters. Include their measured
     * fallback-font advances when defining a terminal cell, rather than
     * assuming every Android monospace fallback has the same width as "M".
     */
    private float measureCellWidth() {
        return Math.max(1f, Math.max(textPaint.measureText("M"),
                Math.max(textPaint.measureText("│"),
                        Math.max(textPaint.measureText("╲"),
                                textPaint.measureText("─")))));
    }

    public void setInputSink(InputSink sink) {
        inputSink = sink;
    }

    public void setUiSizeSink(UiSizeSink sink) {
        uiSizeSink = sink;
        if (sink == null) {
            lastSentColumns = 0;
            lastSentRows = 0;
        } else {
            sendCurrentSize();
        }
    }

    public void setMouseSink(MouseSink sink) {
        mouseSink = sink;
    }

    public void setShareSink(ShareSink sink) {
        shareSink = sink;
    }

    public void setClipboardSink(ClipboardSink sink) {
        clipboardSink = sink;
    }

    private void sendMouse(String action, float x, float y) {
        sendMouseAt("left", action, x, y);
    }

    private void sendMouseWheel(String direction, float x, float y) {
        sendMouseAt("wheel", direction, x, y);
    }

    private void sendMouseAt(String button, String action, float x, float y) {
        if (!mouseEnabled || mouseSink == null || cellWidth <= 0f || cellHeight <= 0f
                || x < 0f || y < 0f || x >= getWidth() || y >= getHeight()) {
            return;
        }

        int column = (int) (x / cellWidth);
        int row = (int) (y / cellHeight);
        if (column < 0 || row < 0 || column >= gridColumns || row >= gridRows) {
            return;
        }

        // Floating windows are positioned with win_float_pos screen_row/
        // screen_col and compindex. In that Neovim positioning mode, send
        // screen coordinates with grid 0 so Neovim chooses the target window
        // and honors each window's mouse_enabled flag.
        mouseSink.send(button, action, "", 0, row, column);
    }

    private List<Integer> orderedGridIds() {
        List<Integer> order = new ArrayList<>(gridPositions.keySet());
        order.sort((left, right) -> {
            GridPosition a = gridPositions.get(left);
            GridPosition b = gridPositions.get(right);
            if (a == null || b == null) {
                return a == null ? (b == null ? 0 : -1) : 1;
            }
            if (a.floating != b.floating) {
                return a.floating ? 1 : -1;
            }
            if (a.floating) {
                int byComposition = Integer.compare(a.compIndex, b.compIndex);
                if (byComposition != 0) {
                    return byComposition;
                }
            } else {
                int byRow = Float.compare(a.row, b.row);
                if (byRow != 0) {
                    return byRow;
                }
                int byColumn = Float.compare(a.column, b.column);
                if (byColumn != 0) {
                    return byColumn;
                }
            }
            return Integer.compare(left, right);
        });
        return order;
    }

    /** Called from the JNI reader thread. Parsing and drawing happen on UI thread. */
    public void onNvimData(byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        byte[] copy = data.clone();
        post(() -> {
            synchronized (parserLock) {
                appendAndDecode(copy);
            }
        });
    }

    private void appendAndDecode(byte[] data) {
        if (pendingSize + data.length > MAX_MESSAGE_BYTES) {
            pendingSize = 0;
            return;
        }
        ensurePendingCapacity(pendingSize + data.length);
        System.arraycopy(data, 0, pending, pendingSize, data.length);
        pendingSize += data.length;

        int consumed = 0;
        while (consumed < pendingSize) {
            MessagePackCursor cursor = new MessagePackCursor(pending, consumed, pendingSize);
            Object message;
            try {
                message = cursor.readValue(0);
            } catch (NeedMoreData incomplete) {
                break;
            } catch (RuntimeException malformed) {
                // MessagePack has no framing marker to resynchronize against.
                // Advance past at least the invalid marker and discard bad bytes.
                consumed = Math.min(pendingSize, Math.max(consumed + 1, cursor.position));
                continue;
            }

            // The complete frame boundary is known now. A bad redraw payload
            // must not consume a byte from the next valid RPC message.
            consumed = cursor.position;
            try {
                handleRpcMessage(message);
            } catch (RuntimeException malformedPayload) {
                // Discard this decoded notification and continue at the next frame.
            }
        }

        if (consumed > 0) {
            int remaining = pendingSize - consumed;
            if (remaining > 0) {
                System.arraycopy(pending, consumed, pending, 0, remaining);
            }
            pendingSize = remaining;
        }
    }

    private void ensurePendingCapacity(int required) {
        if (required <= pending.length) {
            return;
        }
        int capacity = pending.length;
        while (capacity < required) {
            capacity = Math.min(MAX_MESSAGE_BYTES, capacity * 2);
            if (capacity < required && capacity == MAX_MESSAGE_BYTES) {
                pendingSize = 0;
                return;
            }
        }
        byte[] grown = new byte[capacity];
        System.arraycopy(pending, 0, grown, 0, pendingSize);
        pending = grown;
    }

    private void handleRpcMessage(Object value) {
        if (!(value instanceof List)) {
            return;
        }
        List<?> message = (List<?>) value;
        if (message.isEmpty() || !(message.get(0) instanceof Number)) {
            return;
        }
        int type = ((Number) message.get(0)).intValue();
        if (type == 2 && message.size() >= 3 && "redraw".equals(message.get(1))
                && message.get(2) instanceof List) {
            for (Object event : (List<?>) message.get(2)) {
                handleRedrawEvent(event);
            }
        }
    }

    private void handleRedrawEvent(Object value) {
        if (!(value instanceof List)) {
            return;
        }

        List<?> event = (List<?>) value;
        if (event.isEmpty() || !(event.get(0) instanceof String)) {
            return;
        }

        String name = (String) event.get(0);
        if ("flush".equals(name)) {
            invalidate();
            return;
        }
        // busy_start and busy_stop are zero-argument UI events, so they have
        // no argument tuple for the generic event loop below.
        if ("busy_start".equals(name)) {
            cursorBusy = true;
            removeCallbacks(cursorBlinkRunnable);
            cursorVisible = true;
            return;
        }
        if ("busy_stop".equals(name)) {
            cursorBusy = false;
            resetCursorBlink();
            return;
        }
        if ("popupmenu_hide".equals(name)) {
            popupVisible = false;
            popupItems.clear();
            popupSelected = -1;
            return;
        }
        if ("cmdline_block_hide".equals(name)) {
            commandBlockLines.clear();
            clearCommandBlockSelection();
            return;
        }
        if ("mouse_on".equals(name)) {
            mouseEnabled = true;
            return;
        }
        if ("mouse_off".equals(name)) {
            mouseEnabled = false;
            return;
        }

        // A redraw event can carry more than one argument set. For example,
        // Neovim batches several grid_line or hl_attr_define updates together.
        for (int index = 1; index < event.size(); index++) {
            Object argumentSet = event.get(index);
            if (argumentSet instanceof List) {
                handleRedrawArguments(name, (List<?>) argumentSet);
            }
        }
    }

    private void handleRedrawArguments(String name, List<?> args) {
        switch (name) {
            case "grid_resize":
                if (args.size() >= 3) {
                    resizeGrid(asInt(args.get(0), 1), asInt(args.get(1), 0),
                            asInt(args.get(2), 0));
                }
                break;
            case "grid_clear":
                if (!args.isEmpty()) {
                    clearGrid(asInt(args.get(0), 1));
                }
                break;
            case "grid_line":
                if (args.size() >= 4) {
                    drawGridLine(asInt(args.get(0), 1), asInt(args.get(1), 0),
                            asInt(args.get(2), 0), args.get(3));
                }
                break;
            case "grid_scroll":
                if (args.size() >= 7) {
                    scrollGrid(asInt(args.get(0), 1), asInt(args.get(1), 0),
                            asInt(args.get(2), 0), asInt(args.get(3), 0),
                            asInt(args.get(4), 0), asInt(args.get(5), 0),
                            asInt(args.get(6), 0));
                }
                break;
            case "grid_cursor_goto":
                if (args.size() >= 3) {
                    int nextGrid = asInt(args.get(0), 1);
                    int nextRow = asInt(args.get(1), 0);
                    int nextColumn = asInt(args.get(2), 0);
                    boolean moved = nextGrid != cursorGrid
                            || nextRow != cursorRow || nextColumn != cursorColumn;
                    cursorGrid = nextGrid;
                    cursorRow = nextRow;
                    cursorColumn = nextColumn;
                    if (moved) {
                        resetCursorBlink();
                    }
                }
                break;
            case "default_colors_set":
                if (args.size() >= 2) {
                    defaultForeground = colorOr(args.get(0), DEFAULT_FG);
                    defaultBackground = colorOr(args.get(1), DEFAULT_BG);
                }
                break;
            case "hl_attr_define":
                if (args.size() >= 2) {
                    defineHighlight(asInt(args.get(0), 0), args.get(1));
                }
                break;
            case "popupmenu_show":
                if (args.size() >= 5 && args.get(0) instanceof List) {
                    popupItems.clear();
                    for (Object itemValue : (List<?>) args.get(0)) {
                        if (!(itemValue instanceof List)) {
                            continue;
                        }
                        List<?> item = (List<?>) itemValue;
                        CompletionItem completion = new CompletionItem();
                        if (item.size() > 0 && item.get(0) instanceof String) {
                            completion.word = (String) item.get(0);
                        }
                        if (item.size() > 1 && item.get(1) instanceof String) {
                            completion.kind = (String) item.get(1);
                        }
                        if (item.size() > 2 && item.get(2) instanceof String) {
                            completion.menu = (String) item.get(2);
                        }
                        popupItems.add(completion);
                    }
                    popupSelected = asInt(args.get(1), -1);
                    popupRow = asInt(args.get(2), 0);
                    popupColumn = asInt(args.get(3), 0);
                    popupGrid = asInt(args.get(4), 1);
                    popupVisible = !popupItems.isEmpty();
                }
                break;
            case "popupmenu_select":
                if (!args.isEmpty()) {
                    popupSelected = asInt(args.get(0), -1);
                }
                break;
            case "cmdline_show":
                if (args.size() >= 6) {
                    if (commandLineVisible) {
                        saveCommandLineState();
                    }
                    commandLineText = chunksToText(args.get(0));
                    commandLinePosition = Math.max(0, asInt(args.get(1), 0));
                    commandLinePrefix = args.get(2) instanceof String
                            ? (String) args.get(2) : "";
                    commandLinePrompt = args.get(3) instanceof String
                            ? (String) args.get(3) : "";
                    commandLineIndent = Math.max(0, Math.min(80, asInt(args.get(4), 0)));
                    commandLineLevel = asInt(args.get(5), 0);
                    commandLineSpecial = "";
                    commandLineSpecialShift = false;
                    commandLineVisible = true;
                    saveCommandLineState();
                }
                break;
            case "cmdline_pos":
                if (args.size() >= 2 && asInt(args.get(1), commandLineLevel)
                        == commandLineLevel) {
                    commandLinePosition = Math.max(0, asInt(args.get(0), 0));
                    saveCommandLineState();
                }
                break;
            case "cmdline_special_char":
                if (args.size() >= 3 && asInt(args.get(2), commandLineLevel)
                        == commandLineLevel) {
                    commandLineSpecial = args.get(0) instanceof String
                            ? (String) args.get(0) : "";
                    commandLineSpecialShift = asBoolean(args.get(1));
                    saveCommandLineState();
                }
                break;
            case "cmdline_hide":
                if (!args.isEmpty()) {
                    int hiddenLevel = asInt(args.get(0), commandLineLevel);
                    commandLineStates.remove(hiddenLevel);
                    if (commandLineVisible && hiddenLevel == commandLineLevel) {
                        restoreCommandLineState();
                    }
                }
                break;
            case "cmdline_block_show":
                commandBlockLines.clear();
                clearCommandBlockSelection();
                if (!args.isEmpty() && args.get(0) instanceof List) {
                    for (Object line : (List<?>) args.get(0)) {
                        commandBlockLines.add(chunksToText(line));
                    }
                }
                break;
            case "cmdline_block_append":
                if (!args.isEmpty()) {
                    commandBlockLines.add(chunksToText(args.get(0)));
                }
                break;
            case "mode_info_set":
                if (args.size() >= 2) {
                    cursorStyleEnabled = asBoolean(args.get(0));
                    cursorStyles.clear();
                    if (args.get(1) instanceof List) {
                        List<?> modes = (List<?>) args.get(1);
                        for (int index = 0; index < modes.size(); index++) {
                            Object mode = modes.get(index);
                            if (mode instanceof Map) {
                                cursorStyles.put(index, parseCursorStyle((Map<?, ?>) mode));
                            }
                        }
                    }
                    resetCursorBlink();
                }
                break;
            case "mode_change":
                if (!args.isEmpty() && args.get(0) instanceof String) {
                    currentMode = (String) args.get(0);
                    if (args.size() >= 2) {
                        currentModeIndex = Math.max(0, asInt(args.get(1), 0));
                    }
                    resetCursorBlink();
                }
                break;
            case "win_pos":
                if (args.size() >= 6) {
                    int grid = asInt(args.get(0), -1);
                    GridPosition position = gridPositions.computeIfAbsent(
                            grid, ignored -> new GridPosition());
                    position.row = asFloat(args.get(2), 0f);
                    position.column = asFloat(args.get(3), 0f);
                    position.floating = false;
                    position.visible = true;
                }
                break;
            case "win_float_pos":
                if (args.size() >= 11) {
                    int grid = asInt(args.get(0), -1);
                    GridPosition position = gridPositions.computeIfAbsent(
                            grid, ignored -> new GridPosition());
                    position.compIndex = asInt(args.get(8), 0);
                    position.row = asFloat(args.get(9), 0f);
                    position.column = asFloat(args.get(10), 0f);
                    position.floating = true;
                    position.visible = true;
                }
                break;
            case "msg_set_pos":
                if (args.size() >= 6) {
                    int grid = asInt(args.get(0), -1);
                    GridPosition position = gridPositions.computeIfAbsent(
                            grid, ignored -> new GridPosition());
                    position.row = asFloat(args.get(1), 0f);
                    position.column = 0f;
                    position.compIndex = asInt(args.get(5), 0);
                    position.floating = true;
                    position.visible = true;
                }
                break;
            case "win_hide":
                if (!args.isEmpty()) {
                    GridPosition position = gridPositions.get(asInt(args.get(0), -1));
                    if (position != null) {
                        position.visible = false;
                    }
                }
                break;
            case "win_close":
                if (!args.isEmpty()) {
                    GridPosition position = gridPositions.get(asInt(args.get(0), -1));
                    if (position != null) {
                        position.visible = false;
                    }
                }
                break;
            case "win_external_pos":
                if (!args.isEmpty()) {
                    GridPosition position = gridPositions.get(asInt(args.get(0), -1));
                    if (position != null) {
                        position.visible = false;
                    }
                }
                break;
            case "grid_destroy":
                if (!args.isEmpty()) {
                    int grid = asInt(args.get(0), -1);
                    grids.remove(grid);
                    gridPositions.remove(grid);
                    if (grid == 1) {
                        gridColumns = 0;
                        gridRows = 0;
                        cursorColumn = 0;
                        cursorRow = 0;
                    }
                }
                break;
            default:
                break;
        }
    }

    private void resizeGrid(int grid, int columns, int rows) {
        if (columns < 1 || rows < 1 || columns > 1000 || rows > 1000
                || (long) columns * rows > MAX_GRID_CELLS) {
            return;
        }
        long totalCells = (long) columns * rows;
        for (Map.Entry<Integer, Cell[][]> entry : grids.entrySet()) {
            if (entry.getKey() != grid) {
                Cell[][] existing = entry.getValue();
                if (existing.length > 0) {
                    totalCells += (long) existing.length * existing[0].length;
                }
                if (totalCells > MAX_TOTAL_GRID_CELLS) {
                    return;
                }
            }
        }
        if (totalCells > MAX_TOTAL_GRID_CELLS) {
            return;
        }
        Cell[][] old = grids.get(grid);
        Cell[][] next = new Cell[rows][columns];
        for (int row = 0; row < rows; row++) {
            Arrays.fill(next[row], BLANK_CELL);
        }
        if (old != null) {
            int copyRows = Math.min(old.length, rows);
            int copyColumns = Math.min(old[0].length, columns);
            for (int row = 0; row < copyRows; row++) {
                System.arraycopy(old[row], 0, next[row], 0, copyColumns);
            }
        }
        grids.put(grid, next);
        if (grid == 1) {
            gridColumns = columns;
            gridRows = rows;
        }
        if (grid == cursorGrid) {
            cursorColumn = Math.max(0, Math.min(cursorColumn, columns - 1));
            cursorRow = Math.max(0, Math.min(cursorRow, rows - 1));
        }
    }

    private void clearGrid(int grid) {
        Cell[][] cells = grids.get(grid);
        if (cells == null) {
            return;
        }
        for (int row = 0; row < cells.length; row++) {
            Arrays.fill(cells[row], BLANK_CELL);
        }
    }

    private void drawGridLine(int grid, int row, int column, Object cellValues) {
        Cell[][] cells = grids.get(grid);
        if (cells == null || row < 0 || row >= cells.length || column < 0
                || column >= cells[row].length || !(cellValues instanceof List)) {
            return;
        }
        int currentHighlight = 0;
        int target = column;
        for (Object value : (List<?>) cellValues) {
            if (target >= cells[row].length) {
                break;
            }
            if (!(value instanceof List)) {
                continue;
            }
            List<?> cell = (List<?>) value;
            if (cell.isEmpty()) {
                continue;
            }
            String text = String.valueOf(cell.get(0));
            if (cell.size() >= 2 && cell.get(1) instanceof Number) {
                currentHighlight = ((Number) cell.get(1)).intValue();
            }
            int repeat = cell.size() >= 3 ? asInt(cell.get(2), 1) : 1;
            repeat = Math.max(1, Math.min(repeat, cells[row].length - target));
            Cell nextCell = new Cell(text, currentHighlight);
            for (int i = 0; i < repeat; i++) {
                cells[row][target++] = nextCell;
            }
        }
    }

    private void scrollGrid(int grid, int top, int bottom, int left, int right,
                            int rows, int columns) {
        Cell[][] cells = grids.get(grid);
        if (cells == null) {
            return;
        }
        top = Math.max(0, top);
        bottom = Math.min(cells.length, bottom);
        left = Math.max(0, left);
        right = Math.min(cells[0].length, right);
        if (top >= bottom || left >= right) {
            return;
        }
        Cell[][] before = new Cell[bottom - top][right - left];
        for (int row = top; row < bottom; row++) {
            System.arraycopy(cells[row], left, before[row - top], 0, right - left);
        }
        for (int row = top; row < bottom; row++) {
            for (int column = left; column < right; column++) {
                long sourceRow = (long) row + rows;
                long sourceColumn = (long) column + columns;
                if (sourceRow >= top && sourceRow < bottom
                        && sourceColumn >= left && sourceColumn < right) {
                    cells[row][column] = before[(int) sourceRow - top]
                            [(int) sourceColumn - left];
                } else {
                    cells[row][column] = BLANK_CELL;
                }
            }
        }
    }

    private void saveCommandLineState() {
        if (!commandLineVisible) {
            return;
        }
        CommandLineState state = new CommandLineState();
        state.text = commandLineText;
        state.prefix = commandLinePrefix;
        state.prompt = commandLinePrompt;
        state.special = commandLineSpecial;
        state.position = commandLinePosition;
        state.indent = commandLineIndent;
        state.level = commandLineLevel;
        state.specialShift = commandLineSpecialShift;
        commandLineStates.put(commandLineLevel, state);
    }

    private void restoreCommandLineState() {
        CommandLineState state = null;
        for (CommandLineState candidate : commandLineStates.values()) {
            if (state == null || candidate.level > state.level) {
                state = candidate;
            }
        }
        if (state == null) {
            commandLineVisible = false;
            commandLineText = "";
            commandLinePrefix = "";
            commandLinePrompt = "";
            commandLineSpecial = "";
            commandLineSpecialShift = false;
            commandLinePosition = 0;
            commandLineIndent = 0;
            commandLineLevel = 0;
            return;
        }

        commandLineText = state.text;
        commandLinePrefix = state.prefix;
        commandLinePrompt = state.prompt;
        commandLineSpecial = state.special;
        commandLinePosition = state.position;
        commandLineIndent = state.indent;
        commandLineLevel = state.level;
        commandLineSpecialShift = state.specialShift;
        commandLineVisible = true;
    }

    private String chunksToText(Object value) {
        if (!(value instanceof List)) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (Object chunkValue : (List<?>) value) {
            if (chunkValue instanceof List) {
                List<?> chunk = (List<?>) chunkValue;
                if (chunk.size() > 1 && chunk.get(1) instanceof String) {
                    text.append((String) chunk.get(1));
                }
            }
        }
        return text.toString();
    }

    private int utf8ByteOffsetToCharOffset(String value, int byteOffset) {
        int bytes = 0;
        int chars = 0;
        while (chars < value.length() && bytes < byteOffset) {
            int codePoint = value.codePointAt(chars);
            int byteCount = codePoint <= 0x7f ? 1
                    : codePoint <= 0x7ff ? 2
                    : codePoint <= 0xffff ? 3 : 4;
            if (bytes + byteCount > byteOffset) {
                break;
            }
            bytes += byteCount;
            chars += Character.charCount(codePoint);
        }
        return chars;
    }

    private CursorStyle parseCursorStyle(Map<?, ?> value) {
        CursorStyle style = new CursorStyle();
        Object shape = value.get("cursor_shape");
        if (shape instanceof String) {
            String candidate = (String) shape;
            if ("block".equals(candidate) || "vertical".equals(candidate)
                    || "horizontal".equals(candidate)) {
                style.shape = candidate;
            }
        }
        style.cellPercentage = Math.max(1, Math.min(100,
                asInt(value.get("cell_percentage"), 100)));
        style.blinkWait = Math.max(0, asInt(value.get("blinkwait"), 0));
        style.blinkOn = Math.max(0, asInt(value.get("blinkon"), 0));
        style.blinkOff = Math.max(0, asInt(value.get("blinkoff"), 0));
        Object attrId = value.get("attr_id");
        if (attrId instanceof Number) {
            style.attrId = ((Number) attrId).intValue();
            style.hasAttrId = true;
        }
        return style;
    }

    private void resetCursorBlink() {
        removeCallbacks(cursorBlinkRunnable);
        cursorVisible = true;
        CursorStyle style = cursorStyles.get(currentModeIndex);
        if (cursorStyleEnabled && !cursorBusy && style != null
                && style.blinkOn > 0 && style.blinkOff > 0) {
            postDelayed(cursorBlinkRunnable, style.blinkWait);
        }
    }

    private void defineHighlight(int id, Object value) {
        if (!(value instanceof Map)) {
            return;
        }
        Map<?, ?> map = (Map<?, ?>) value;
        Highlight style = new Highlight();
        Object foreground = map.get("foreground");
        Object background = map.get("background");
        Object special = map.get("special");
        if (foreground instanceof Number) {
            style.foreground = colorOr(foreground, DEFAULT_FG);
            style.hasForeground = true;
        }
        if (background instanceof Number) {
            style.background = colorOr(background, DEFAULT_BG);
            style.hasBackground = true;
        }
        if (special instanceof Number) {
            style.special = colorOr(special, DEFAULT_FG);
        }
        style.bold = asBoolean(map.get("bold"));
        style.italic = asBoolean(map.get("italic"));
        style.underline = asBoolean(map.get("underline"));
        style.undercurl = asBoolean(map.get("undercurl"));
        style.underdouble = asBoolean(map.get("underdouble"));
        style.underdotted = asBoolean(map.get("underdotted"));
        style.underdashed = asBoolean(map.get("underdashed"));
        style.strikethrough = asBoolean(map.get("strikethrough"));
        style.overline = asBoolean(map.get("overline"));
        style.dim = asBoolean(map.get("dim"));
        style.conceal = asBoolean(map.get("conceal"));
        style.reverse = asBoolean(map.get("reverse"));
        style.blend = Math.max(0, Math.min(100, asInt(map.get("blend"), 0)));
        highlights.put(id, style);
    }

    private static int asInt(Object value, int fallback) {
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static float asFloat(Object value, float fallback) {
        return value instanceof Number ? ((Number) value).floatValue() : fallback;
    }

    private static boolean asBoolean(Object value) {
        return value instanceof Boolean && (Boolean) value;
    }

    private static int colorOr(Object value, int fallback) {
        if (!(value instanceof Number)) {
            return fallback;
        }
        return Color.rgb((((Number) value).intValue() >> 16) & 0xff,
                (((Number) value).intValue() >> 8) & 0xff,
                ((Number) value).intValue() & 0xff);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        updateCellMetrics(width, height);
        sendCurrentSize();
        invalidate();
    }

    private void sendCurrentSize() {
        if (uiSizeSink == null || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        int columns = Math.max(1, (int) (getWidth() / cellWidth));
        int rows = Math.max(1, (int) (getHeight() / cellHeight));
        if (columns != lastSentColumns || rows != lastSentRows) {
            if (uiSizeSink.resize(columns, rows)) {
                lastSentColumns = columns;
                lastSentRows = rows;
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(defaultBackground);

        drawGrid(canvas, 1, 0, 0, false);
        List<Integer> orderedGrids = orderedGridIds();
        for (int grid : orderedGrids) {
            GridPosition position = gridPositions.get(grid);
            if (position != null && position.visible && !position.floating) {
                drawGrid(canvas, grid, position.column, position.row, true);
            }
        }

        GridPosition cursorPosition = gridPositions.get(cursorGrid);
        boolean cursorInVisibleFloat = cursorGrid != 1
                && cursorPosition != null
                && cursorPosition.visible && cursorPosition.floating;
        if (!cursorInVisibleFloat) {
            drawCursor(canvas);
        }

        for (int grid : orderedGrids) {
            GridPosition position = gridPositions.get(grid);
            if (position != null && position.visible && position.floating) {
                drawGrid(canvas, grid, position.column, position.row, true);
                if (grid == cursorGrid) {
                    // Keep the cursor inside its own float's compindex layer.
                    // Later floating windows must be allowed to cover it.
                    drawCursor(canvas);
                }
            }
        }
        drawCommandLine(canvas);
        drawPopupMenu(canvas);
    }

    private void drawCommandLine(Canvas canvas) {
        if (!commandLineVisible && commandBlockLines.isEmpty()) {
            return;
        }

        float lineTop = Math.max(0f, getHeight() - cellHeight);
        int blockCount = Math.min(commandBlockLines.size(),
                Math.max(0, (int) (lineTop / cellHeight)));
        int firstVisibleLine = commandBlockLines.size() - blockCount;
        for (int index = 0; index < blockCount; index++) {
            int lineIndex = firstVisibleLine + index;
            String line = commandBlockLines.get(lineIndex);
            float top = lineTop - (blockCount - index) * cellHeight;
            fillPaint.setColor(defaultBackground);
            canvas.drawRect(0f, top, getWidth(), top + cellHeight, fillPaint);
            drawCommandBlockSelection(canvas, lineIndex, top, line);
            textPaint.setColor(defaultForeground);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSkewX(0f);
            canvas.drawText(line, 0f, top + baselineOffset, textPaint);
        }
        drawCommandBlockSelectionHandles(canvas);

        if (!commandLineVisible) {
            return;
        }

        fillPaint.setColor(defaultBackground);
        canvas.drawRect(0f, lineTop, getWidth(), lineTop + cellHeight, fillPaint);

        StringBuilder prefix = new StringBuilder(commandLinePrefix);
        prefix.append(commandLinePrompt);
        for (int index = 0; index < commandLineIndent; index++) {
            prefix.append(' ');
        }
        String visibleText = prefix + commandLineText;
        int contentOffset = utf8ByteOffsetToCharOffset(
                commandLineText, commandLinePosition);
        int cursorOffset = Math.min(visibleText.length(),
                prefix.length() + contentOffset);
        String beforeCursor = visibleText.substring(0, cursorOffset);
        String afterCursor = visibleText.substring(cursorOffset);
        float cursorX = textPaint.measureText(beforeCursor);

        textPaint.setColor(defaultForeground);
        textPaint.setFakeBoldText(false);
        textPaint.setTextSkewX(0f);

        boolean hasSpecial = !commandLineSpecial.isEmpty();
        if (hasSpecial && commandLineSpecialShift) {
            canvas.drawText(beforeCursor, 0f, lineTop + baselineOffset, textPaint);
            float specialWidth = textPaint.measureText(commandLineSpecial);
            float afterX = cursorX + specialWidth;
            canvas.drawText(afterCursor, afterX, lineTop + baselineOffset, textPaint);
        } else {
            canvas.drawText(visibleText, 0f, lineTop + baselineOffset, textPaint);
        }

        fillPaint.setColor(defaultForeground);
        canvas.drawRect(cursorX, lineTop, cursorX + cellWidth,
                lineTop + cellHeight, fillPaint);

        String cursorText;
        if (hasSpecial) {
            cursorText = commandLineSpecial;
        } else if (!afterCursor.isEmpty()) {
            int nextEnd = afterCursor.offsetByCodePoints(0, 1);
            cursorText = afterCursor.substring(0, nextEnd);
        } else {
            cursorText = "";
        }
        if (!cursorText.isEmpty()) {
            textPaint.setColor(defaultBackground);
            canvas.drawText(cursorText, cursorX, lineTop + baselineOffset, textPaint);
        }
    }

    private void drawPopupMenu(Canvas canvas) {
        if (!popupVisible || popupItems.isEmpty()
                || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }

        int availableRows = Math.max(1, (int) (getHeight() / cellHeight));
        int visibleCount = Math.min(Math.min(8, availableRows), popupItems.size());
        popupSelected = popupSelected < -1 || popupSelected >= popupItems.size()
                ? -1 : popupSelected;
        popupFirstVisible = Math.max(0, Math.min(
                popupSelected < 0 ? 0 : popupSelected - visibleCount / 2,
                popupItems.size() - visibleCount));

        float padding = Math.max(4f, cellWidth * 0.35f);
        float maxTextWidth = 0f;
        for (int visible = 0; visible < visibleCount; visible++) {
            CompletionItem item = popupItems.get(popupFirstVisible + visible);
            String line = item.word;
            if (!item.kind.isEmpty()) {
                line += "  " + item.kind;
            }
            if (!item.menu.isEmpty()) {
                line += "  " + item.menu;
            }
            maxTextWidth = Math.max(maxTextWidth, textPaint.measureText(line));
        }
        popupWidth = Math.min(getWidth(),
                Math.max(cellWidth * 12f, maxTextWidth + padding * 2f));
        popupHeight = visibleCount * cellHeight;

        float anchorLeft;
        float anchorTop;
        if (popupGrid == -1) {
            // With ext_cmdline enabled, popupmenu coordinates use a byte
            // offset into the external command line, not screen-cell coords.
            StringBuilder prefix = new StringBuilder(commandLinePrefix);
            prefix.append(commandLinePrompt);
            for (int index = 0; index < commandLineIndent; index++) {
                prefix.append(' ');
            }
            int charOffset = utf8ByteOffsetToCharOffset(commandLineText, popupColumn);
            anchorLeft = textPaint.measureText(prefix.toString())
                    + textPaint.measureText(commandLineText, 0, charOffset);
            float commandLineTop = Math.max(0f, getHeight() - cellHeight);
            popupTop = Math.max(0f, commandLineTop - popupHeight);
            anchorTop = commandLineTop;
        } else {
            float originRow = 0f;
            float originColumn = 0f;
            if (popupGrid > 1) {
                GridPosition position = gridPositions.get(popupGrid);
                if (position == null || !position.visible) {
                    return;
                }
                originRow = position.row;
                originColumn = position.column;
            }
            anchorLeft = (originColumn + popupColumn) * cellWidth;
            anchorTop = (originRow + popupRow + 1) * cellHeight;
            popupTop = anchorTop + popupHeight <= getHeight()
                    ? anchorTop : Math.max(0f, anchorTop - popupHeight);
        }

        popupLeft = Math.max(0f, Math.min(getWidth() - popupWidth, anchorLeft));
        popupTop = Math.max(0f, Math.min(getHeight() - popupHeight, popupTop));

        fillPaint.setColor(0xff202833);
        fillPaint.setAlpha(255);
        canvas.drawRect(popupLeft, popupTop, popupLeft + popupWidth,
                popupTop + popupHeight, fillPaint);
        int popupSave = canvas.save();
        canvas.clipRect(popupLeft, popupTop,
                popupLeft + popupWidth, popupTop + popupHeight);
        textPaint.setFakeBoldText(false);
        textPaint.setTextSkewX(0f);
        for (int visible = 0; visible < visibleCount; visible++) {
            int index = popupFirstVisible + visible;
            CompletionItem item = popupItems.get(index);
            float top = popupTop + visible * cellHeight;
            if (index == popupSelected) {
                fillPaint.setColor(0xff3b4858);
                canvas.drawRect(popupLeft, top, popupLeft + popupWidth,
                        top + cellHeight, fillPaint);
            }
            textPaint.setColor(DEFAULT_FG);
            float x = popupLeft + padding;
            float baseline = top + baselineOffset;
            canvas.drawText(item.word, x, baseline, textPaint);
            x += textPaint.measureText(item.word) + padding;
            if (!item.kind.isEmpty()) {
                textPaint.setColor(0xffa6b4c4);
                canvas.drawText(item.kind, x, baseline, textPaint);
                x += textPaint.measureText(item.kind) + padding;
            }
            if (!item.menu.isEmpty() && x < popupLeft + popupWidth) {
                textPaint.setColor(0xff8b98a8);
                canvas.drawText(item.menu, x, baseline, textPaint);
            }
        }
        canvas.restoreToCount(popupSave);
    }

    private void drawCellGlyph(Canvas canvas, String glyph,
                               float cellLeft, float baseline) {
        float glyphWidth = textPaint.measureText(glyph);
        float drawX = cellLeft;
        // Center single-cell fallback glyphs so the intro's box-drawing logo
        // stays aligned even when Android's fallback font has a different
        // advance from the primary monospace font. Wide graphemes keep their
        // leading edge so they can occupy their full Neovim cell span.
        if (glyphWidth <= cellWidth * 1.25f) {
            drawX += Math.max(0f, (cellWidth - glyphWidth) * 0.5f);
        }
        canvas.drawText(glyph, drawX, baseline, textPaint);
    }

    private void drawGrid(Canvas canvas, int grid, float originColumn,
                          float originRow, boolean opaqueBackground) {
        Cell[][] cells = grids.get(grid);
        if (cells == null || cells.length == 0 || cells[0].length == 0) {
            return;
        }

        float leftEdge = originColumn * cellWidth;
        float topEdge = originRow * cellHeight;
        float rightEdge = leftEdge + cells[0].length * cellWidth;
        float bottomEdge = topEdge + cells.length * cellHeight;
        int save = canvas.save();
        canvas.clipRect(leftEdge, topEdge, rightEdge, bottomEdge);

        Paint.FontMetrics metrics = textPaint.getFontMetrics();
        baselineOffset = -metrics.ascent;
        for (int row = 0; row < cells.length; row++) {
            float top = (originRow + row) * cellHeight;
            float baseline = top + baselineOffset;
            for (int column = 0; column < cells[row].length; column++) {
                Cell cell = cells[row][column];
                Highlight style = highlights.get(cell.highlight);
                int foreground = style != null && style.hasForeground
                        ? style.foreground : defaultForeground;
                int background = style != null && style.hasBackground
                        ? style.background : defaultBackground;
                if (style != null && style.reverse) {
                    int swap = foreground;
                    foreground = background;
                    background = swap;
                }

                float left = (originColumn + column) * cellWidth;
                if (opaqueBackground || background != defaultBackground) {
                    fillPaint.setColor(background);
                    int blend = style == null ? 0 : style.blend;
                    fillPaint.setAlpha(255 - (blend * 255 / 100));
                    canvas.drawRect(left, top, left + cellWidth,
                            top + cellHeight, fillPaint);
                    fillPaint.setAlpha(255);
                }
                textPaint.setColor(foreground);
                textPaint.setAlpha(style != null && style.dim ? 128 : 255);
                textPaint.setFakeBoldText(style != null && style.bold);
                textPaint.setTextSkewX(style != null && style.italic ? -0.22f : 0f);
                if ((style == null || !style.conceal)
                        && cell.text != null && !cell.text.isEmpty() && !" ".equals(cell.text)) {
                    drawCellGlyph(canvas, cell.text, left, baseline);
                }
                textPaint.setAlpha(255);
                if (style != null && (style.underline || style.undercurl
                        || style.underdouble || style.underdotted || style.underdashed)) {
                    linePaint.setColor(style.special);
                    float y = top + cellHeight - 1f;
                    if (style.underdotted) {
                        linePaint.setPathEffect(new DashPathEffect(new float[]{1f, 2f}, 0f));
                    } else if (style.underdashed) {
                        linePaint.setPathEffect(new DashPathEffect(new float[]{4f, 2f}, 0f));
                    }
                    canvas.drawLine(left, y, left + cellWidth, y, linePaint);
                    linePaint.setPathEffect(null);
                    if (style.underdouble) {
                        canvas.drawLine(left, y - 2f, left + cellWidth, y - 2f, linePaint);
                    }
                }
                if (style != null && style.overline) {
                    linePaint.setColor(foreground);
                    canvas.drawLine(left, top + 1f, left + cellWidth, top + 1f, linePaint);
                }
                if (style != null && style.strikethrough) {
                    linePaint.setColor(foreground);
                    float y = top + baselineOffset * 0.58f;
                    canvas.drawLine(left, y, left + cellWidth, y, linePaint);
                }
            }
        }
        textPaint.setFakeBoldText(false);
        textPaint.setTextSkewX(0f);
        canvas.restoreToCount(save);
    }

    private void drawCursor(Canvas canvas) {
        if (!cursorVisible || cursorBusy || commandLineVisible) {
            return;
        }

        Cell[][] cursorCells = grids.get(cursorGrid);
        if (cursorCells == null || cursorCells.length == 0) {
            return;
        }

        GridPosition position = cursorGrid == 1 ? null : gridPositions.get(cursorGrid);
        if (cursorGrid != 1 && (position == null || !position.visible)) {
            return;
        }

        int row = Math.max(0, Math.min(cursorCells.length - 1, cursorRow));
        if (cursorCells[row].length == 0) {
            return;
        }
        int column = Math.max(0, Math.min(cursorCells[row].length - 1, cursorColumn));
        float originRow = position == null ? 0f : position.row;
        float originColumn = position == null ? 0f : position.column;
        Cell cell = cursorCells[row][column];
        Highlight cellStyle = highlights.get(cell.highlight);

        int cellForeground = cellStyle != null && cellStyle.hasForeground
                ? cellStyle.foreground : defaultForeground;
        int cellBackground = cellStyle != null && cellStyle.hasBackground
                ? cellStyle.background : defaultBackground;
        if (cellStyle != null && cellStyle.reverse) {
            int swap = cellForeground;
            cellForeground = cellBackground;
            cellBackground = swap;
        }

        CursorStyle cursor = cursorStyleEnabled
                ? cursorStyles.get(currentModeIndex) : null;
        int cursorFill = cellForeground;
        int cursorText = cellBackground;
        Highlight cursorStyle = null;
        if (cursor != null && cursor.hasAttrId && cursor.attrId != 0) {
            cursorStyle = highlights.get(cursor.attrId);
            if (cursorStyle != null) {
                cursorFill = cursorStyle.hasBackground
                        ? cursorStyle.background : cellForeground;
                cursorText = cursorStyle.hasForeground
                        ? cursorStyle.foreground : cellBackground;
                if (cursorStyle.reverse) {
                    int swap = cursorFill;
                    cursorFill = cursorText;
                    cursorText = swap;
                }
            }
        }
        // Neovim's attr_id == 0 means reverse the underlying cell. In cursor
        // coordinates the fill is the cell foreground and the glyph is the
        // cell background, so no second color swap is needed here.

        float left = (originColumn + column) * cellWidth;
        float top = (originRow + row) * cellHeight;
        String shape = cursor == null ? "block" : cursor.shape;
        float percentage = (cursor == null ? 100 : cursor.cellPercentage) / 100f;
        float cursorLeft = left;
        float cursorTop = top;
        float cursorRight = left + cellWidth;
        float cursorBottom = top + cellHeight;
        if ("vertical".equals(shape)) {
            cursorRight = cursorLeft + Math.max(1f, cellWidth * percentage);
        } else if ("horizontal".equals(shape)) {
            cursorTop = cursorBottom - Math.max(1f, cellHeight * percentage);
        }

        fillPaint.setColor(cursorFill);
        fillPaint.setAlpha(255);
        canvas.drawRect(cursorLeft, cursorTop, cursorRight, cursorBottom, fillPaint);

        float luminance = (0.2126f * Color.red(cursorFill)
                + 0.7152f * Color.green(cursorFill)
                + 0.0722f * Color.blue(cursorFill)) / 255f;
        linePaint.setColor(luminance > 0.5f ? Color.BLACK : Color.WHITE);
        float halfStroke = Math.max(1f,
                getResources().getDisplayMetrics().density) * 0.5f;
        linePaint.setStrokeWidth(halfStroke * 2f);
        canvas.drawRect(
                cursorLeft + halfStroke, cursorTop + halfStroke,
                Math.max(cursorLeft + halfStroke, cursorRight - halfStroke),
                Math.max(cursorTop + halfStroke, cursorBottom - halfStroke),
                linePaint);

        if ("block".equals(shape)
                && cell.text != null && !cell.text.isEmpty() && !" ".equals(cell.text)) {
            textPaint.setColor(cursorText);
            textPaint.setAlpha(255);
            textPaint.setFakeBoldText(cursorStyle != null
                    ? cursorStyle.bold : cellStyle != null && cellStyle.bold);
            textPaint.setTextSkewX(cursorStyle != null && cursorStyle.italic
                    ? -0.22f : cellStyle != null && cellStyle.italic ? -0.22f : 0f);
            drawCellGlyph(canvas, cell.text, left, top + baselineOffset);
            textPaint.setFakeBoldText(false);
            textPaint.setTextSkewX(0f);
        }
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public BaseInputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        return new BaseInputConnection(this, true) {
            private String composingText = "";

            private void clearComposingText() {
                if (!composingText.isEmpty()) {
                    int codePoints = composingText.codePointCount(0, composingText.length());
                    sendKeys("<BS>", codePoints);
                    composingText = "";
                }
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                boolean result = super.commitText(text, newCursorPosition);
                clearComposingText();
                if (text != null && text.length() > 0) {
                    sendText(text.toString());
                }
                return result;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                boolean result = super.setComposingText(text, newCursorPosition);
                clearComposingText();
                if (text != null && text.length() > 0) {
                    composingText = text.toString();
                    sendText(composingText);
                }
                return result;
            }

            @Override
            public boolean finishComposingText() {
                composingText = "";
                return super.finishComposingText();
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                boolean result = super.deleteSurroundingText(beforeLength, afterLength);
                if (beforeLength > 0) {
                    int removedUnits = 0;
                    if (!composingText.isEmpty()) {
                        int start = Math.max(0, composingText.length() - beforeLength);
                        if (start > 0 && start < composingText.length()
                                && Character.isLowSurrogate(composingText.charAt(start))
                                && Character.isHighSurrogate(composingText.charAt(start - 1))) {
                            start--;
                        }
                        removedUnits = composingText.length() - start;
                        int removedCodePoints = composingText.codePointCount(
                                start, composingText.length());
                        composingText = composingText.substring(0, start);
                        if (removedCodePoints > 0) {
                            sendKeys("<BS>", removedCodePoints);
                        }
                    }
                    if (beforeLength > removedUnits) {
                        sendKeys("<BS>", beforeLength - removedUnits);
                    }
                }
                if (afterLength > 0) {
                    sendKeys("<Del>", afterLength);
                }
                return result;
            }

            @Override
            public boolean deleteSurroundingTextInCodePoints(
                    int beforeLength, int afterLength) {
                boolean result = super.deleteSurroundingTextInCodePoints(
                        beforeLength, afterLength);

                int removedFromComposition = 0;
                if (beforeLength > 0 && !composingText.isEmpty()) {
                    int compositionLength =
                            composingText.codePointCount(0, composingText.length());
                    removedFromComposition = Math.min(beforeLength, compositionLength);
                    int start = composingText.offsetByCodePoints(
                            composingText.length(), -removedFromComposition);
                    composingText = composingText.substring(0, start);
                    if (removedFromComposition > 0) {
                        sendKeys("<BS>", removedFromComposition);
                    }
                }
                if (beforeLength > removedFromComposition) {
                    sendKeys("<BS>", beforeLength - removedFromComposition);
                }
                if (afterLength > 0) {
                    sendKeys("<Del>", afterLength);
                }
                return result;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                return handleHardwareKey(event);
            }

            @Override
            public boolean performEditorAction(int actionCode) {
                if (actionCode == EditorInfo.IME_ACTION_DONE || actionCode == EditorInfo.IME_ACTION_GO
                        || actionCode == EditorInfo.IME_ACTION_SEARCH
                        || actionCode == EditorInfo.IME_ACTION_SEND) {
                    send("<CR>");
                    return true;
                }
                return false;
            }
        };
    }

    private void sendKeys(String key, int count) {
        if (key == null || key.isEmpty() || count <= 0) {
            return;
        }
        int boundedCount = Math.min(count, 4096);
        StringBuilder output = new StringBuilder(key.length() * boundedCount);
        for (int i = 0; i < boundedCount; i++) {
            output.append(key);
        }
        send(output.toString());
    }

    private boolean sendText(String value) {
        StringBuilder output = new StringBuilder(value.length());
        for (int offset = 0; offset < value.length();) {
            int codePoint = value.codePointAt(offset);
            offset += Character.charCount(codePoint);
            switch (codePoint) {
                case '<':
                    output.append("<LT>");
                    break;
                case '\n':
                case '\r':
                    output.append("<CR>");
                    break;
                case '\t':
                    output.append("<Tab>");
                    break;
                case '\b':
                    output.append("<BS>");
                    break;
                default:
                    output.appendCodePoint(codePoint);
                    break;
            }
        }
        return send(output.toString());
    }

    public boolean sendEscape() {
        return send("<Esc>");
    }

    public boolean sendCommand(String command) {
        if (command == null || command.isEmpty()) {
            return false;
        }
        return send("<Esc>") && sendText(":" + command + "\n");
    }

    private boolean send(String value) {
        return inputSink != null && !value.isEmpty() && inputSink.send(value);
    }

    private void showTouchContextMenu(float x, float y) {
        contextAnchorX = Math.max(0f, Math.min(x, Math.max(0f, getWidth() - 1f)));
        contextAnchorY = Math.max(0f, Math.min(y, Math.max(0f, getHeight() - 1f)));

        if (selectionActionMode != null) {
            selectionActionMode.finish();
            selectionActionMode = null;
        }

        ActionMode.Callback2 callback = new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                int show = MenuItem.SHOW_AS_ACTION_IF_ROOM
                        | MenuItem.SHOW_AS_ACTION_WITH_TEXT;
                menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, "Copy").setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, "Paste").setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_SELECT_ALL, Menu.NONE, "Select all")
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS
                                | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
                menu.add(Menu.NONE, ACTION_MORE, Menu.NONE, "More")
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                switch (item.getItemId()) {
                    case ACTION_COPY: {
                        boolean copied;
                        if (selectionContextIsCommandBlock && commandBlockSelectionActive) {
                            copied = copyCommandBlockSelection();
                        } else if (selectionContextIsCommandBlock) {
                            copied = copyMessagesToClipboard();
                        } else {
                            copied = send("\"+y");
                        }
                        mode.finish();
                        return copied;
                    }
                    case ACTION_SELECT_ALL:
                        if (selectionContextIsCommandBlock) {
                            return selectAllCommandBlockLines();
                        }
                        return send("<Esc>ggVG");
                    case ACTION_PASTE: {
                        boolean pasted = send("\"+p");
                        mode.finish();
                        return pasted;
                    }
                    case ACTION_MORE:
                        mode.finish();
                        postDelayed(() -> showContextMenu(contextAnchorX, contextAnchorY), 80L);
                        return true;
                    default:
                        return false;
                }
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                if (selectionActionMode == mode) {
                    selectionActionMode = null;
                }
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                int left = Math.max(0, Math.min(Math.round(contextAnchorX),
                        Math.max(0, getWidth() - 1)));
                int top = Math.max(0, Math.min(Math.round(contextAnchorY),
                        Math.max(0, getHeight() - 1)));
                int right = Math.min(getWidth(), left + Math.max(1, Math.round(cellWidth)));
                int bottom = Math.min(getHeight(), top + Math.max(1, Math.round(cellHeight)));
                outRect.set(left, top, Math.max(left + 1, right), Math.max(top + 1, bottom));
            }
        };

        selectionActionMode = startActionMode(callback, ActionMode.TYPE_PRIMARY);
        if (selectionActionMode == null) {
            showContextMenu(contextAnchorX, contextAnchorY);
        }
    }

    private boolean handleTouchContextMenuItem(MenuItem item) {
        switch (item.getItemId()) {
            case CONTEXT_SELECT_ALL: {
                boolean selected = selectionContextIsCommandBlock
                        ? selectAllCommandBlockLines() : send("<Esc>ggVG");
                if (selected) {
                    postDelayed(() -> showTouchContextMenu(
                            contextAnchorX, contextAnchorY), 180L);
                }
                return selected;
            }
            case CONTEXT_SELECT_TO_TOP: {
                boolean selected = selectionContextIsCommandBlock
                        ? selectCommandBlockToTop() : send("<Esc>vgg");
                if (selected) {
                    postDelayed(() -> showTouchContextMenu(
                            contextAnchorX, contextAnchorY), 180L);
                }
                return selected;
            }
            case CONTEXT_SELECT_TO_BOTTOM: {
                boolean selected = selectionContextIsCommandBlock
                        ? selectCommandBlockToBottom() : send("<Esc>vG");
                if (selected) {
                    postDelayed(() -> showTouchContextMenu(
                            contextAnchorX, contextAnchorY), 180L);
                }
                return selected;
            }
            case CONTEXT_CUT:
                return send("\"+d");
            case CONTEXT_COPY_MESSAGES:
                return copyMessagesToClipboard();
            case CONTEXT_SHARE_SELECTED:
                if (selectionContextIsCommandBlock && commandBlockSelectionActive) {
                    if (!copyCommandBlockSelection()) {
                        return false;
                    }
                    if (shareSink != null) {
                        shareSink.shareClipboard("Share selected text");
                    }
                    return true;
                }
                if (!send("\"+y")) {
                    return false;
                }
                shareClipboardAfterCopy("Share selected text");
                return true;
            case CONTEXT_SHARE_MESSAGES:
                if (!copyMessagesToClipboard()) {
                    return false;
                }
                shareClipboardAfterCopy("Share :messages");
                return true;
            default:
                return false;
        }
    }

    private boolean copyMessagesToClipboard() {
        return sendCommand("lua vim.fn.setreg('+', vim.fn.execute('messages'))");
    }

    private int visibleCommandBlockCount() {
        if (commandBlockLines.isEmpty() || cellHeight <= 0f) {
            return 0;
        }
        float lineTop = Math.max(0f, getHeight() - cellHeight);
        return Math.min(commandBlockLines.size(),
                Math.max(0, (int) (lineTop / cellHeight)));
    }

    private int firstVisibleCommandBlockLine(int visibleCount) {
        return Math.max(0, commandBlockLines.size() - visibleCount);
    }

    private boolean isCommandBlockAt(float y) {
        int visibleCount = visibleCommandBlockCount();
        if (visibleCount <= 0) {
            return false;
        }
        float lineTop = Math.max(0f, getHeight() - cellHeight);
        float blockTop = lineTop - visibleCount * cellHeight;
        return y >= blockTop && y < lineTop;
    }

    private int[] commandBlockPositionAt(float x, float y) {
        int visibleCount = visibleCommandBlockCount();
        if (visibleCount <= 0) {
            return new int[]{0, 0};
        }

        float lineTop = Math.max(0f, getHeight() - cellHeight);
        float blockTop = lineTop - visibleCount * cellHeight;
        int visibleRow = Math.max(0, Math.min(visibleCount - 1,
                (int) ((y - blockTop) / cellHeight)));
        int lineIndex = firstVisibleCommandBlockLine(visibleCount) + visibleRow;
        String line = commandBlockLines.get(lineIndex);

        float targetX = Math.max(0f, x);
        float measuredX = 0f;
        int column = 0;
        while (column < line.length()) {
            int next = column + Character.charCount(line.codePointAt(column));
            float width = textPaint.measureText(line, column, next);
            if (targetX < measuredX + width / 2f) {
                break;
            }
            measuredX += width;
            column = next;
        }
        return new int[]{lineIndex, column};
    }

    private static boolean isWordCodePoint(int codePoint) {
        return Character.isLetterOrDigit(codePoint) || codePoint == '_';
    }

    private int[] commandBlockWordRange(String line, int column) {
        if (line.isEmpty()) {
            return new int[]{0, 0};
        }

        int start = Math.max(0, Math.min(column, line.length()));
        if (start == line.length()) {
            start = line.offsetByCodePoints(start, -1);
        }

        int codePoint = line.codePointAt(start);
        int end = start + Character.charCount(codePoint);
        if (isWordCodePoint(codePoint)) {
            while (start > 0) {
                int previous = line.codePointBefore(start);
                if (!isWordCodePoint(previous)) {
                    break;
                }
                start -= Character.charCount(previous);
            }
            while (end < line.length()) {
                int next = line.codePointAt(end);
                if (!isWordCodePoint(next)) {
                    break;
                }
                end += Character.charCount(next);
            }
        }
        return new int[]{start, end};
    }

    private void selectCommandBlockWordAt(float x, float y) {
        if (!isCommandBlockAt(y)) {
            return;
        }
        int[] position = commandBlockPositionAt(x, y);
        String line = commandBlockLines.get(position[0]);
        int[] range = commandBlockWordRange(line, position[1]);
        commandBlockSelectionAnchorLine = position[0];
        commandBlockSelectionAnchorColumn = range[0];
        commandBlockSelectionFocusLine = position[0];
        commandBlockSelectionFocusColumn = range[1];
        commandBlockSelectionActive = true;
        invalidate();
    }

    private void updateCommandBlockSelectionFocus(float x, float y) {
        if (!commandBlockSelectionActive || commandBlockLines.isEmpty()) {
            return;
        }
        int[] position = commandBlockPositionAt(x, y);
        commandBlockSelectionFocusLine = position[0];
        commandBlockSelectionFocusColumn = position[1];
        invalidate();
    }

    private static int compareCommandBlockPosition(int leftLine, int leftColumn,
                                                   int rightLine, int rightColumn) {
        int byLine = Integer.compare(leftLine, rightLine);
        return byLine != 0 ? byLine : Integer.compare(leftColumn, rightColumn);
    }

    private int[] normalizedCommandBlockSelection() {
        int comparison = compareCommandBlockPosition(
                commandBlockSelectionAnchorLine, commandBlockSelectionAnchorColumn,
                commandBlockSelectionFocusLine, commandBlockSelectionFocusColumn);
        if (comparison <= 0) {
            return new int[]{commandBlockSelectionAnchorLine,
                    commandBlockSelectionAnchorColumn,
                    commandBlockSelectionFocusLine,
                    commandBlockSelectionFocusColumn};
        }
        return new int[]{commandBlockSelectionFocusLine,
                commandBlockSelectionFocusColumn,
                commandBlockSelectionAnchorLine,
                commandBlockSelectionAnchorColumn};
    }

    private String getSelectedCommandBlockText() {
        if (!commandBlockSelectionActive || commandBlockLines.isEmpty()) {
            return "";
        }

        int[] range = normalizedCommandBlockSelection();
        int startLine = Math.max(0, Math.min(range[0], commandBlockLines.size() - 1));
        int endLine = Math.max(startLine, Math.min(range[2], commandBlockLines.size() - 1));
        StringBuilder selected = new StringBuilder();
        for (int lineIndex = startLine; lineIndex <= endLine; lineIndex++) {
            String line = commandBlockLines.get(lineIndex);
            int start = lineIndex == startLine ? range[1] : 0;
            int end = lineIndex == endLine ? range[3] : line.length();
            start = Math.max(0, Math.min(start, line.length()));
            end = Math.max(start, Math.min(end, line.length()));
            selected.append(line, start, end);
            if (lineIndex < endLine) {
                selected.append('\n');
            }
        }
        return selected.toString();
    }

    private boolean copyCommandBlockSelection() {
        String selected = getSelectedCommandBlockText();
        if (selected.isEmpty() || clipboardSink == null) {
            return false;
        }
        clipboardSink.copyText(selected);
        return true;
    }

    private boolean selectAllCommandBlockLines() {
        if (commandBlockLines.isEmpty()) {
            return false;
        }
        commandBlockSelectionAnchorLine = 0;
        commandBlockSelectionAnchorColumn = 0;
        commandBlockSelectionFocusLine = commandBlockLines.size() - 1;
        commandBlockSelectionFocusColumn =
                commandBlockLines.get(commandBlockLines.size() - 1).length();
        commandBlockSelectionActive = true;
        invalidate();
        return true;
    }

    private boolean selectCommandBlockToTop() {
        if (!commandBlockSelectionActive || commandBlockLines.isEmpty()) {
            return false;
        }
        commandBlockSelectionFocusLine = 0;
        commandBlockSelectionFocusColumn = 0;
        invalidate();
        return true;
    }

    private boolean selectCommandBlockToBottom() {
        if (!commandBlockSelectionActive || commandBlockLines.isEmpty()) {
            return false;
        }
        commandBlockSelectionFocusLine = commandBlockLines.size() - 1;
        commandBlockSelectionFocusColumn =
                commandBlockLines.get(commandBlockSelectionFocusLine).length();
        invalidate();
        return true;
    }

    private void clearCommandBlockSelection() {
        commandBlockSelectionActive = false;
        commandBlockSelectionAnchorLine = -1;
        commandBlockSelectionAnchorColumn = 0;
        commandBlockSelectionFocusLine = -1;
        commandBlockSelectionFocusColumn = 0;
        messageHandleDragging = 0;
        invalidate();
    }

    private float[] commandBlockHandlePosition(boolean startHandle) {
        if (!commandBlockSelectionActive || commandBlockLines.isEmpty()) {
            return null;
        }
        int[] range = normalizedCommandBlockSelection();
        int lineIndex = startHandle ? range[0] : range[2];
        int column = startHandle ? range[1] : range[3];

        int visibleCount = visibleCommandBlockCount();
        if (visibleCount <= 0) {
            return null;
        }
        int firstVisible = firstVisibleCommandBlockLine(visibleCount);
        int lastVisible = firstVisible + visibleCount - 1;
        if (lineIndex < firstVisible) {
            lineIndex = firstVisible;
            column = 0;
        } else if (lineIndex > lastVisible) {
            lineIndex = lastVisible;
            column = commandBlockLines.get(lineIndex).length();
        }

        String line = commandBlockLines.get(lineIndex);
        column = Math.max(0, Math.min(column, line.length()));
        float lineTop = Math.max(0f, getHeight() - cellHeight);
        float top = lineTop - (visibleCount - (lineIndex - firstVisible)) * cellHeight;
        float x = textPaint.measureText(line, 0, column);
        float y = top + cellHeight - 2f * getResources().getDisplayMetrics().density;
        return new float[]{x, y};
    }

    private int hitTestCommandBlockSelectionHandle(float x, float y) {
        if (!commandBlockSelectionActive) {
            return 0;
        }
        float radius = Math.max(18f,
                20f * getResources().getDisplayMetrics().density);
        float[] start = commandBlockHandlePosition(true);
        float[] end = commandBlockHandlePosition(false);
        float startDistance = start == null
                ? Float.MAX_VALUE : (float) Math.hypot(x - start[0], y - start[1]);
        float endDistance = end == null
                ? Float.MAX_VALUE : (float) Math.hypot(x - end[0], y - end[1]);
        if (startDistance > radius && endDistance > radius) {
            return 0;
        }
        return startDistance <= endDistance ? 1 : 2;
    }

    private void drawCommandBlockSelection(Canvas canvas, int lineIndex,
                                           float top, String line) {
        if (!commandBlockSelectionActive) {
            return;
        }
        int[] range = normalizedCommandBlockSelection();
        if (lineIndex < range[0] || lineIndex > range[2]) {
            return;
        }

        int start = lineIndex == range[0] ? range[1] : 0;
        int end = lineIndex == range[2] ? range[3] : line.length();
        start = Math.max(0, Math.min(start, line.length()));
        end = Math.max(start, Math.min(end, line.length()));
        float left = textPaint.measureText(line, 0, start);
        float right = textPaint.measureText(line, 0, end);
        if (right <= left) {
            right = left + cellWidth;
        }
        fillPaint.setColor(0x805A8DEE);
        canvas.drawRect(left, top, Math.min(getWidth(), right),
                top + cellHeight, fillPaint);
    }

    private void drawCommandBlockSelectionHandles(Canvas canvas) {
        float[] start = commandBlockHandlePosition(true);
        float[] end = commandBlockHandlePosition(false);
        if (start == null || end == null) {
            return;
        }

        float density = getResources().getDisplayMetrics().density;
        float radius = Math.max(3f, 4f * density);
        fillPaint.setColor(0xff8ab4f8);
        linePaint.setColor(0xff8ab4f8);
        linePaint.setStrokeWidth(Math.max(1f, density * 2f));
        for (float[] point : new float[][]{start, end}) {
            canvas.drawLine(point[0], point[1] - 7f * density,
                    point[0], point[1], linePaint);
            canvas.drawCircle(point[0], point[1], radius, fillPaint);
        }
    }

    private void shareClipboardAfterCopy(String title) {
        if (shareSink == null) {
            return;
        }
        // The clipboard provider writes a file which MainActivity observes before
        // publishing the new text to Android's system clipboard.
        postDelayed(() -> {
            ShareSink sink = shareSink;
            if (sink != null) {
                sink.shareClipboard(title);
            }
        }, 500L);
    }

    private boolean handleHardwareKey(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true;
        }
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) {
            send("<C-Space>");
            return true;
        }
        String special = specialKey(code);
        if (special != null) {
            send(withModifiers(event, special));
            return true;
        }
        int unicode = event.getUnicodeChar(event.getMetaState());
        if (unicode != 0 && !event.isCtrlPressed() && !event.isAltPressed()) {
            sendText(new String(Character.toChars(unicode)));
            return true;
        }
        if ((event.isCtrlPressed() || event.isAltPressed())
                && code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) {
            char letter = (char) ('a' + code - KeyEvent.KEYCODE_A);
            send(withModifiers(event, String.valueOf(letter)));
            return true;
        }
        return false;
    }

    private String withModifiers(KeyEvent event, String key) {
        if (!event.isCtrlPressed() && !event.isAltPressed() && !event.isShiftPressed()) {
            return key;
        }
        String inner = key.startsWith("<") && key.endsWith(">")
                ? key.substring(1, key.length() - 1) : key;
        StringBuilder output = new StringBuilder("<");
        if (event.isCtrlPressed()) {
            output.append("C-");
        }
        if (event.isAltPressed()) {
            output.append("A-");
        }
        if (event.isShiftPressed()) {
            output.append("S-");
        }
        return output.append(inner).append(">").toString();
    }

    private String specialKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_ENTER: return "<CR>";
            case KeyEvent.KEYCODE_DEL: return "<BS>";
            case KeyEvent.KEYCODE_FORWARD_DEL: return "<Del>";
            case KeyEvent.KEYCODE_TAB: return "<Tab>";
            case KeyEvent.KEYCODE_ESCAPE: return "<Esc>";
            case KeyEvent.KEYCODE_DPAD_UP: return "<Up>";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "<Down>";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "<Left>";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "<Right>";
            case KeyEvent.KEYCODE_MOVE_HOME: return "<Home>";
            case KeyEvent.KEYCODE_MOVE_END: return "<End>";
            case KeyEvent.KEYCODE_PAGE_UP: return "<PageUp>";
            case KeyEvent.KEYCODE_PAGE_DOWN: return "<PageDown>";
            case KeyEvent.KEYCODE_INSERT: return "<Insert>";
            case KeyEvent.KEYCODE_F1: return "<F1>";
            case KeyEvent.KEYCODE_F2: return "<F2>";
            case KeyEvent.KEYCODE_F3: return "<F3>";
            case KeyEvent.KEYCODE_F4: return "<F4>";
            case KeyEvent.KEYCODE_F5: return "<F5>";
            case KeyEvent.KEYCODE_F6: return "<F6>";
            case KeyEvent.KEYCODE_F7: return "<F7>";
            case KeyEvent.KEYCODE_F8: return "<F8>";
            case KeyEvent.KEYCODE_F9: return "<F9>";
            case KeyEvent.KEYCODE_F10: return "<F10>";
            case KeyEvent.KEYCODE_F11: return "<F11>";
            case KeyEvent.KEYCODE_F12: return "<F12>";
            default: return null;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (messageHandleDragging != 0) {
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE
                    || event.getActionMasked() == MotionEvent.ACTION_UP) {
                int[] position = commandBlockPositionAt(event.getX(), event.getY());
                boolean anchorIsStart = compareCommandBlockPosition(
                        commandBlockSelectionAnchorLine, commandBlockSelectionAnchorColumn,
                        commandBlockSelectionFocusLine, commandBlockSelectionFocusColumn) <= 0;
                boolean moveAnchor = (messageHandleDragging == 1) == anchorIsStart;
                if (moveAnchor) {
                    commandBlockSelectionAnchorLine = position[0];
                    commandBlockSelectionAnchorColumn = position[1];
                } else {
                    commandBlockSelectionFocusLine = position[0];
                    commandBlockSelectionFocusColumn = position[1];
                }
                invalidate();
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    messageHandleDragging = 0;
                }
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                messageHandleDragging = 0;
                invalidate();
                return true;
            }
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                int selectionHandle = hitTestCommandBlockSelectionHandle(
                        event.getX(), event.getY());
                if (selectionHandle != 0) {
                    messageHandleDragging = selectionHandle;
                    removeCallbacks(longPressRunnable);
                    return true;
                }
                if (commandBlockSelectionActive) {
                    clearCommandBlockSelection();
                }
                if (handlePopupTap(event.getX(), event.getY())) {
                    requestFocus();
                    return true;
                }
                requestFocus();
                touchPressed = true;
                touchScrolling = false;
                touchMousePressed = false;
                touchCommandBlock = false;
                selectionContextIsCommandBlock = false;
                longPressTriggered = false;
                longPressMoved = false;
                touchStartX = event.getX();
                touchStartY = event.getY();
                touchLastY = touchStartY;
                touchScrollRemainder = 0f;
                postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_MOVE:
                if (touchPressed) {
                    float x = event.getX();
                    float y = event.getY();
                    float delta = y - touchLastY;
                    float dx = x - touchStartX;
                    float dy = y - touchStartY;
                    float slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();

                    if (!touchCommandBlock && !touchScrolling && !touchMousePressed
                            && Math.max(Math.abs(dx), Math.abs(dy)) > slop) {
                        removeCallbacks(longPressRunnable);
                        if (Math.abs(dy) >= Math.abs(dx)) {
                            touchScrolling = true;
                            touchScrollRemainder = 0f;
                        } else {
                            sendMouse("press", touchStartX, touchStartY);
                            touchMousePressed = true;
                        }
                    }

                    if (longPressTriggered
                            && Math.max(Math.abs(dx), Math.abs(dy)) > slop) {
                        longPressMoved = true;
                    }

                    if (touchCommandBlock && longPressTriggered) {
                        if (Math.max(Math.abs(dx), Math.abs(dy)) > slop) {
                            longPressMoved = true;
                            updateCommandBlockSelectionFocus(x, y);
                        }
                        touchLastY = y;
                        return true;
                    }

                    if (touchScrolling) {
                        touchScrollRemainder += delta;
                        float threshold = Math.max(12f, cellHeight);
                        while (Math.abs(touchScrollRemainder) >= threshold) {
                            String direction = touchScrollRemainder < 0f ? "down" : "up";
                            sendMouseWheel(direction, x, y);
                            touchScrollRemainder += touchScrollRemainder < 0f
                                    ? threshold : -threshold;
                        }
                    } else if (touchMousePressed) {
                        sendMouse("drag", x, y);
                    }
                    touchLastY = y;
                }
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPressRunnable);
                boolean openContextMenu = touchPressed && longPressTriggered;
                boolean showKeyboard = !openContextMenu && !touchScrolling;
                if (touchCommandBlock && longPressTriggered && longPressMoved) {
                    updateCommandBlockSelectionFocus(event.getX(), event.getY());
                }
                if (touchPressed && !touchScrolling && !touchCommandBlock) {
                    if (longPressTriggered && longPressMoved) {
                        // ACTION_UP can carry a newer position than the last
                        // ACTION_MOVE. Deliver it before release so Neovim's
                        // mouse selection ends exactly where the finger lifts.
                        sendMouse("drag", event.getX(), event.getY());
                    } else if (!touchMousePressed) {
                        sendMouse("press", event.getX(), event.getY());
                    }
                    if (touchMousePressed || !longPressTriggered) {
                        sendMouse("release", event.getX(), event.getY());
                    }
                }
                if (openContextMenu) {
                    selectionContextIsCommandBlock = touchCommandBlock;
                    if (!longPressMoved && !touchCommandBlock) {
                        send("viw");
                    }
                    showTouchContextMenu(event.getX(), event.getY());
                }
                touchPressed = false;
                touchScrolling = false;
                touchMousePressed = false;
                touchCommandBlock = false;
                longPressTriggered = false;
                longPressMoved = false;
                InputMethodManager manager = (InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
                if (manager != null && showKeyboard) {
                    manager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
                }
                performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPressRunnable);
                if (touchPressed && touchMousePressed) {
                    sendMouse("release", event.getX(), event.getY());
                }
                touchPressed = false;
                touchScrolling = false;
                touchMousePressed = false;
                touchCommandBlock = false;
                longPressTriggered = false;
                longPressMoved = false;
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                removeCallbacks(longPressRunnable);
                if (touchPressed && touchMousePressed) {
                    sendMouse("release", event.getX(), event.getY());
                }
                touchPressed = false;
                touchScrolling = false;
                touchMousePressed = false;
                touchCommandBlock = false;
                longPressTriggered = false;
                longPressMoved = false;
                return true;
            default:
                return true;
        }
    }

    private boolean handlePopupTap(float x, float y) {
        if (!popupVisible || x < popupLeft || x >= popupLeft + popupWidth
                || y < popupTop || y >= popupTop + popupHeight) {
            return false;
        }
        int visible = (int) ((y - popupTop) / cellHeight);
        int target = popupFirstVisible + visible;
        if (target < 0 || target >= popupItems.size()) {
            return true;
        }
        int current = popupSelected;
        if (current < 0) {
            sendKeys("<Down>", target + 1);
        } else if (target > current) {
            sendKeys("<Down>", target - current);
        } else if (target < current) {
            sendKeys("<Up>", current - target);
        }
        send("<C-y>");
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return handleHardwareKey(event) || super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        sendCurrentSize();
        resetCursorBlink();
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(cursorBlinkRunnable);
        super.onDetachedFromWindow();
    }

    private static final class NeedMoreData extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /** Incremental MessagePack decoder for the value types used by msgpack-rpc. */
    private static final class MessagePackCursor {
        final byte[] data;
        final int limit;
        int position;

        MessagePackCursor(byte[] data, int start, int limit) {
            this.data = data;
            this.position = start;
            this.limit = limit;
        }

        private int readByte() throws NeedMoreData {
            if (position >= limit) {
                throw new NeedMoreData();
            }
            return data[position++] & 0xff;
        }

        private long readUnsigned(int count) throws NeedMoreData {
            if (limit - position < count) {
                throw new NeedMoreData();
            }
            long value = 0;
            for (int i = 0; i < count; i++) {
                value = (value << 8) | (data[position++] & 0xffL);
            }
            return value;
        }

        private int checkedLength(long length) {
            if (length < 0 || length > MAX_MESSAGE_BYTES) {
                throw new IllegalArgumentException("MessagePack length out of range");
            }
            return (int) length;
        }

        private byte[] readBytes(int length) throws NeedMoreData {
            if (length < 0 || limit - position < length) {
                throw new NeedMoreData();
            }
            byte[] value = new byte[length];
            System.arraycopy(data, position, value, 0, length);
            position += length;
            return value;
        }

        private String readString(int length) throws NeedMoreData {
            return new String(readBytes(length), StandardCharsets.UTF_8);
        }

        Object readValue(int depth) throws NeedMoreData {
            if (depth > 64) {
                throw new IllegalArgumentException("MessagePack nesting too deep");
            }
            int marker = readByte();

            if (marker <= 0x7f) {
                return marker;
            }
            if (marker >= 0xe0) {
                return marker - 256;
            }
            if ((marker & 0xf0) == 0x80) {
                return readMap(marker & 0x0f, depth + 1);
            }
            if ((marker & 0xf0) == 0x90) {
                return readArray(marker & 0x0f, depth + 1);
            }
            if ((marker & 0xe0) == 0xa0) {
                return readString(marker & 0x1f);
            }

            switch (marker) {
                case 0xc0: return null;
                case 0xc1: throw new IllegalArgumentException("Reserved MessagePack marker");
                case 0xc2: return Boolean.FALSE;
                case 0xc3: return Boolean.TRUE;
                case 0xc4: return readBytes(checkedLength(readUnsigned(1)));
                case 0xc5: return readBytes(checkedLength(readUnsigned(2)));
                case 0xc6: return readBytes(checkedLength(readUnsigned(4)));
                case 0xc7: return readExtension(checkedLength(readUnsigned(1)));
                case 0xc8: return readExtension(checkedLength(readUnsigned(2)));
                case 0xc9: return readExtension(checkedLength(readUnsigned(4)));
                case 0xca: return Float.intBitsToFloat((int) readUnsigned(4));
                case 0xcb: return Double.longBitsToDouble(readUnsigned(8));
                case 0xcc: return readUnsigned(1);
                case 0xcd: return readUnsigned(2);
                case 0xce: return readUnsigned(4);
                case 0xcf: return readUnsigned(8);
                case 0xd0: return (long) (byte) readUnsigned(1);
                case 0xd1: return (long) (short) readUnsigned(2);
                case 0xd2: return (long) (int) readUnsigned(4);
                case 0xd3: return readUnsigned(8);
                case 0xd4: return readExtension(1);
                case 0xd5: return readExtension(2);
                case 0xd6: return readExtension(4);
                case 0xd7: return readExtension(8);
                case 0xd8: return readExtension(16);
                case 0xd9: return readString(checkedLength(readUnsigned(1)));
                case 0xda: return readString(checkedLength(readUnsigned(2)));
                case 0xdb: return readString(checkedLength(readUnsigned(4)));
                case 0xdc: return readArray(checkedLength(readUnsigned(2)), depth + 1);
                case 0xdd: return readArray(checkedLength(readUnsigned(4)), depth + 1);
                case 0xde: return readMap(checkedLength(readUnsigned(2)), depth + 1);
                case 0xdf: return readMap(checkedLength(readUnsigned(4)), depth + 1);
                default: throw new IllegalArgumentException("Unknown MessagePack marker");
            }
        }

        private Object readExtension(int length) throws NeedMoreData {
            readByte(); // extension type
            readBytes(length);
            return null;
        }

        private List<Object> readArray(int length, int depth) throws NeedMoreData {
            if (length > MAX_CONTAINER_ITEMS) {
                throw new IllegalArgumentException("MessagePack array too large");
            }
            List<Object> values = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                values.add(readValue(depth));
            }
            return values;
        }

        private Map<Object, Object> readMap(int length, int depth) throws NeedMoreData {
            if (length > MAX_CONTAINER_ITEMS) {
                throw new IllegalArgumentException("MessagePack map too large");
            }
            Map<Object, Object> values = new HashMap<>();
            for (int i = 0; i < length; i++) {
                Object key = readValue(depth);
                Object value = readValue(depth);
                values.put(key, value);
            }
            return values;
        }
    }
}
