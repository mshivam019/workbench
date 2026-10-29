package dev.pocket.workbench;

// Adapted from code by Safzan Pirani; see NOTICE.

import android.content.Context;
import android.view.MotionEvent;
import android.view.ViewConfiguration;


/**
 * The Termux fork's three-finger tap, for the libghostty view: three fingers down and up without
 * moving toggle the keyboard, and the whole gesture is kept from the terminal's own handling.
 */
final class ThreeFingerTap {

    private static final long MAX_MS = 400;

    private final int mSlop;
    private final Runnable mOnTap;
    private boolean mActive;
    private boolean mMoved;
    private long mStart;
    private final int[] mIds = new int[3];
    private final float[] mX = new float[3];
    private final float[] mY = new float[3];

    ThreeFingerTap(Context context, Runnable onTap) {
        mSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mOnTap = onTap;
    }

    /** Feeds a touch; true while it belongs to a three-finger gesture. */
    boolean onTouch(MotionEvent event) {
        if (mActive) {
            if (event.getPointerCount() > 3) mMoved = true;
            for (int finger = 0; finger < 3 && !mMoved; finger++) {
                int index = event.findPointerIndex(mIds[finger]);
                if (index < 0) continue; // This finger has already lifted.
                for (int sample = 0; sample <= event.getHistorySize(); sample++) {
                    boolean current = sample == event.getHistorySize();
                    float dx = (current ? event.getX(index) : event.getHistoricalX(index, sample)) - mX[finger];
                    float dy = (current ? event.getY(index) : event.getHistoricalY(index, sample)) - mY[finger];
                    if (dx * dx + dy * dy > (float) mSlop * mSlop) {
                        mMoved = true;
                        break;
                    }
                }
            }
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mActive = false;
                mMoved = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (event.getPointerCount() == 3 && !mActive) {
                    mActive = true;
                    mMoved = false;
                    mStart = event.getEventTime();
                    for (int i = 0; i < 3; i++) {
                        mIds[i] = event.getPointerId(i);
                        mX[i] = event.getX(i);
                        mY[i] = event.getY(i);
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mActive) {
                    mActive = false;
                    // OxygenOS may cancel even a stationary tap; a screenshot swipe moves.
                    long duration = event.getEventTime() - mStart;
                    if (!mMoved && duration >= 0 && duration < MAX_MS) mOnTap.run();
                    return true;
                }
                break;
            default:
                break;
        }
        return mActive;
    }
}
