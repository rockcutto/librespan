package eu.siacs.conversations.ui.util;

import java.util.function.BooleanSupplier;

public final class TimelineRefreshGate {
    private TimelineRefreshGate() {}

    public enum RefreshAction {
        NONE,
        REBIND,
        REBUILD
    }

    public static RefreshAction evaluate(
            boolean structuralStateChanged,
            boolean conversationChanged,
            long renderedRevision,
            long currentRevision,
            long renderedDynamicRevision,
            long currentDynamicRevision,
            long renderedPresentationRevision,
            long currentPresentationRevision) {
        if (structuralStateChanged
                || conversationChanged
                || renderedRevision != currentRevision
                || renderedDynamicRevision != currentDynamicRevision) {
            return RefreshAction.REBUILD;
        }
        if (renderedPresentationRevision != currentPresentationRevision) {
            return RefreshAction.REBIND;
        }
        return RefreshAction.NONE;
    }

    /** Only a rebuild that would otherwise be deferred needs the retirement hint. */
    public static boolean shouldDeferRebuild(
            RefreshAction action,
            boolean forceRebuild,
            boolean conversationChanged,
            BooleanSupplier freezeForReading,
            BooleanSupplier visibleRetractionPending) {
        return action == RefreshAction.REBUILD
                && !forceRebuild
                && !conversationChanged
                && freezeForReading.getAsBoolean()
                && !visibleRetractionPending.getAsBoolean();
    }
}
