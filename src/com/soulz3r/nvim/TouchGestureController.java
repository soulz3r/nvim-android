package com.soulz3r.nvim;

/**
 * Owns the mutually exclusive state of one touch gesture.
 *
 * This class deliberately has no Android dependencies so its transition
 * rules can be tested on the host JVM.
 */
final class TouchGestureController {
    enum State {
        IDLE,
        PENDING,
        SCROLLING,
        EDITOR_MOUSE,
        EDITOR_SELECT,
        OUTPUT_SELECT,
        HANDLE_DRAG
    }

    private State state = State.IDLE;
    private boolean moved;

    State state() {
        return state;
    }

    boolean isActive() {
        return state != State.IDLE;
    }

    boolean begin() {
        if (state != State.IDLE) {
            return false;
        }
        state = State.PENDING;
        moved = false;
        return true;
    }

    boolean beginHandleDrag() {
        if (state != State.IDLE) {
            return false;
        }
        state = State.HANDLE_DRAG;
        moved = false;
        return true;
    }

    boolean beginLongPress(boolean output) {
        if (state != State.PENDING) {
            return false;
        }
        state = output ? State.OUTPUT_SELECT : State.EDITOR_SELECT;
        return true;
    }

    State move(float dx, float dy, float slop) {
        if (state == State.PENDING
                && Math.max(Math.abs(dx), Math.abs(dy)) > slop) {
            state = Math.abs(dy) >= Math.abs(dx)
                    ? State.SCROLLING : State.EDITOR_MOUSE;
        }
        if (state == State.EDITOR_SELECT || state == State.OUTPUT_SELECT
                || state == State.HANDLE_DRAG) {
            if (Math.max(Math.abs(dx), Math.abs(dy)) > slop) {
                moved = true;
            }
        }
        return state;
    }

    boolean hasMoved() {
        return moved;
    }

    void finish() {
        state = State.IDLE;
        moved = false;
    }

    void cancel() {
        finish();
    }
}
