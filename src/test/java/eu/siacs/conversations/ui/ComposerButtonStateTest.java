package eu.siacs.conversations.ui;

import static eu.siacs.conversations.ui.ComposerButtonState.Action.*;
import static eu.siacs.conversations.ui.ComposerButtonState.Layout.*;
import static eu.siacs.conversations.ui.util.SendButtonAction.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ComposerButtonStateTest {
    private final ComposerButtonState state = new ComposerButtonState();

    @Test
    public void disabledOrUnavailableKeepsExistingButtonActions() {
        assertEquals(STANDARD, state.update(false, true, false));
        assertEquals(RECORD_VOICE, state.endAction(RECORD_VOICE));
        assertEquals(OPEN_ATTACHMENTS, state.tapStart(false));
        assertEquals(NONE, state.holdStart(false));
        state.update(true, false, false);
        state.tapStart(false);
        assertEquals(STANDARD, state.update(false, false, false));
        assertEquals(CANCEL, state.endAction(CANCEL));
        assertEquals(TEXT, state.endAction(TEXT));
    }

    @Test
    public void emptyComposerHasExactlyOneAttachmentButtonAndTapDoesNotRecord() {
        assertEquals(MICROPHONE_AND_ATTACHMENTS, state.update(true, true, false));
        assertTrue(state.layout().microphoneAtStart());
        assertEquals(ATTACH, state.endAction(RECORD_VOICE));
        assertEquals(SHOW_RECORD_HINT, state.tapStart(false));
        assertEquals(START_RECORDING, state.holdStart(false));
    }

    @Test
    public void textAndManualSwitchKeepSendOnTheRight() {
        assertEquals(MICROPHONE_AND_SEND, state.update(true, false, false));
        assertEquals(TEXT, state.endAction(TEXT));
        assertEquals(SWAP, state.tapStart(false));
        assertFalse(state.layout().microphoneAtStart());
        assertEquals(ATTACHMENTS_AND_SEND, state.update(true, false, false));
        assertEquals(TEXT, state.endAction(TEXT));
        assertEquals(OPEN_ATTACHMENTS, state.tapStart(false));
        assertEquals(SWAP, state.holdStart(false));
        assertEquals(MICROPHONE_AND_SEND, state.layout());
        assertEquals(START_RECORDING, state.holdStart(false));
    }

    @Test
    public void emptyTextAndRoomChangeResetTheTemporarySelection() {
        state.update(true, false, false);
        state.tapStart(false);
        assertEquals(MICROPHONE_AND_ATTACHMENTS, state.update(true, true, false));
        assertEquals(MICROPHONE_AND_SEND, state.update(true, false, false));
        state.tapStart(false);
        state.reset();
        assertEquals(MICROPHONE_AND_SEND, state.update(true, false, false));
    }

    @Test
    public void lockingRequiresReleaseBeforeSendAndCancellationFollowsTheButtonSide() {
        assertFalse(ComposerButtonState.canSendLockedRecording(false, true));
        assertFalse(ComposerButtonState.canSendLockedRecording(true, false));
        assertTrue(ComposerButtonState.canSendLockedRecording(true, true));
        assertEquals(-1, ComposerButtonState.voiceCancelDirection(false, false));
        assertEquals(1, ComposerButtonState.voiceCancelDirection(true, false));
        assertEquals(-1, ComposerButtonState.voiceCancelDirection(true, true));
    }

    @Test
    public void recordingFreezesSelectionUntilTheGestureFinishes() {
        state.update(true, false, false);
        assertEquals(START_RECORDING, state.holdStart(false));
        assertEquals(MICROPHONE_AND_SEND, state.update(false, true, true));
        assertEquals(NONE, state.tapStart(true));
        assertEquals(NONE, state.holdStart(true));
        assertEquals(MICROPHONE_AND_ATTACHMENTS, state.update(true, true, false));
    }
}
