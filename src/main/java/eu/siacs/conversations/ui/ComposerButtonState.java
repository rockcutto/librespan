package eu.siacs.conversations.ui;

import eu.siacs.conversations.ui.util.SendButtonAction;

final class ComposerButtonState {
    enum Layout {
        STANDARD, MICROPHONE_AND_ATTACHMENTS, MICROPHONE_AND_SEND, ATTACHMENTS_AND_SEND;

        boolean microphoneAtStart() {
            return this == MICROPHONE_AND_ATTACHMENTS || this == MICROPHONE_AND_SEND;
        }
    }

    enum Action { NONE, OPEN_ATTACHMENTS, SHOW_RECORD_HINT, SWAP, START_RECORDING }

    private Layout layout = Layout.STANDARD;

    Layout update(boolean canInvert, boolean empty, boolean recording) {
        if (!recording) {
            if (!canInvert) layout = Layout.STANDARD;
            else if (empty) layout = Layout.MICROPHONE_AND_ATTACHMENTS;
            else if (layout != Layout.ATTACHMENTS_AND_SEND) layout = Layout.MICROPHONE_AND_SEND;
        }
        return layout;
    }

    Layout layout() {
        return layout;
    }

    SendButtonAction endAction(SendButtonAction standardAction) {
        return layout == Layout.MICROPHONE_AND_ATTACHMENTS ? SendButtonAction.ATTACH : standardAction;
    }

    Action tapStart(boolean recording) {
        if (recording) return Action.NONE;
        return switch (layout) {
            case STANDARD, ATTACHMENTS_AND_SEND -> Action.OPEN_ATTACHMENTS;
            case MICROPHONE_AND_ATTACHMENTS -> Action.SHOW_RECORD_HINT;
            case MICROPHONE_AND_SEND -> {
                layout = Layout.ATTACHMENTS_AND_SEND;
                yield Action.SWAP;
            }
        };
    }

    Action holdStart(boolean recording) {
        if (recording) return Action.NONE;
        return switch (layout) {
            case STANDARD -> Action.NONE;
            case MICROPHONE_AND_ATTACHMENTS, MICROPHONE_AND_SEND -> Action.START_RECORDING;
            case ATTACHMENTS_AND_SEND -> {
                layout = Layout.MICROPHONE_AND_SEND;
                yield Action.SWAP;
            }
        };
    }

    static boolean canSendLockedRecording(boolean locked, boolean holdReleased) {
        return locked && holdReleased;
    }

    static int voiceCancelDirection(boolean recordingAtStart, boolean rtl) {
        return recordingAtStart && !rtl ? 1 : -1;
    }

    void reset() {
        layout = Layout.STANDARD;
    }
}
