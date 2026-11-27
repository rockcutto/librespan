package eu.siacs.conversations.ui;

import static org.junit.Assert.*;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/** Source-boundary regression guards supplement the deterministic resolver/real store tests. */
public class OmemoUiSendBoundaryTest {
    private String source() throws Exception {
        return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("src/main/java/eu/siacs/conversations/ui/ConversationFragment.java")), java.nio.charset.StandardCharsets.UTF_8);
    }
    @Test public void chatTrustReviewResultDoesNotEnterTextOrAttachmentSendGate() throws Exception {
        String source = source();
        String branch = source.substring(source.indexOf("case REQUEST_TRUST_KEYS_CHAT_UI:"), source.indexOf("case REQUEST_TRUST_KEYS_ATTACHMENTS:", source.indexOf("case REQUEST_TRUST_KEYS_CHAT_UI:")));
        assertTrue(branch.contains("updateOmemoTrustBanner(conversation)"));
        assertFalse(branch.contains("sendMessage(")); assertFalse(branch.contains("commitAttachments("));
        assertFalse(branch.contains("refresh("));
    }
    @Test public void readyPublicationCannotInitiateTimelineOrHistoryRefresh() throws Exception {
        String source = source();
        int from = source.indexOf("private void onOmemoUiTrustChanged()");
        String callback = source.substring(from, source.indexOf("private boolean omemoUiMayDisplay", from));
        callback = callback.replaceAll("(?s)/\\*.*?\\*/|//[^\\n]*", "");
        assertTrue(callback.contains("updateOmemoTrustBanner(conversation)"));
        for (String forbidden : new String[]{"refresh();", "refreshUi(", "publishLoadedHistoryPage(", "loadMoreMessages(", "notifyDataSetChanged("})
            assertFalse(forbidden, callback.contains(forbidden));
    }
}
