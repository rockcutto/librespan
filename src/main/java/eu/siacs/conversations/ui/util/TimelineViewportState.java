package eu.siacs.conversations.ui.util;

/** Main-thread-owned reading intent. Geometry and passive refreshes cannot change it. */
public final class TimelineViewportState {
    private boolean followLatest = true;
    private boolean userScrolling;
    private long ownerGeneration;
    private long settleGeneration;

    public void navigate(final boolean follow) {
        ownerGeneration++;
        cancelSettle();
        followLatest = follow;
        userScrolling = false;
    }

    public void beginUserScroll() {
        navigate(false);
        userScrolling = true;
    }

    public void endUserScroll(final boolean atBottom) {
        if (userScrolling) navigate(atBottom);
    }

    public boolean isUserScrolling() {
        return userScrolling;
    }

    public boolean followsLatest() {
        return followLatest && !userScrolling;
    }

    public boolean shouldFollow(final boolean inHistory, final boolean navigationPending) {
        return followsLatest() && !inHistory && !navigationPending;
    }

    public long ownerGeneration() {
        return ownerGeneration;
    }

    public boolean isOwner(final long owner) {
        return ownerGeneration == owner;
    }

    public boolean canRestore(final long owner, final boolean navigationPending) {
        return isOwner(owner) && !userScrolling && !navigationPending;
    }

    public long requestSettle() {
        return ++settleGeneration;
    }

    public void cancelSettle() {
        settleGeneration++;
    }

    public boolean isSettleCurrent(final long ticket) {
        return ticket == settleGeneration;
    }

    /** Missing final row: restore the current tail, never an old adapter index. */
    public static int tailToAcquire(final int count, final int lastVisible) {
        return count > 0 && lastVisible != count - 1 ? count - 1 : -1;
    }
}
