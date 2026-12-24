package com.soulz3r.nvim;

public final class TouchGestureControllerTest {
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static void main(String[] args) {
        TouchGestureController gesture = new TouchGestureController();

        check(gesture.state() == TouchGestureController.State.IDLE, "starts idle");
        check(gesture.begin(), "starts a pending gesture");
        check(!gesture.begin(), "does not start a second gesture");
        check(gesture.move(2f, 30f, 8f)
                == TouchGestureController.State.SCROLLING, "vertical movement scrolls");
        gesture.finish();
        check(gesture.state() == TouchGestureController.State.IDLE, "finish resets state");

        check(gesture.begin(), "starts tap candidate");
        check(gesture.move(30f, 2f, 8f)
                == TouchGestureController.State.EDITOR_MOUSE, "horizontal movement owns editor mouse");
        gesture.cancel();
        check(gesture.state() == TouchGestureController.State.IDLE, "cancel resets editor mouse");

        check(gesture.begin(), "starts editor long press candidate");
        check(gesture.beginLongPress(false), "claims editor selection");
        check(gesture.state() == TouchGestureController.State.EDITOR_SELECT,
                "editor long press selects editor text");
        gesture.move(12f, 1f, 8f);
        check(gesture.hasMoved(), "editor selection records drag");
        check(!gesture.beginLongPress(true), "gesture cannot change owner after long press");
        gesture.finish();

        check(gesture.begin(), "starts output long press candidate");
        check(gesture.beginLongPress(true), "claims output selection");
        check(gesture.state() == TouchGestureController.State.OUTPUT_SELECT,
                "output long press selects output text");
        gesture.move(1f, 12f, 8f);
        check(gesture.hasMoved(), "output selection records drag");
        gesture.finish();

        check(gesture.beginHandleDrag(), "starts handle drag");
        check(gesture.state() == TouchGestureController.State.HANDLE_DRAG,
                "handle drag has exclusive ownership");
        check(!gesture.begin(), "handle drag blocks a competing gesture");
        gesture.cancel();
        check(gesture.state() == TouchGestureController.State.IDLE, "handle cancel resets state");

        check(gesture.begin(), "starts final gesture");
        check(gesture.move(4f, 4f, 8f) == TouchGestureController.State.PENDING,
                "movement within slop remains pending");
        gesture.finish();
        System.out.println("TouchGestureControllerTest: PASS");
    }
}
