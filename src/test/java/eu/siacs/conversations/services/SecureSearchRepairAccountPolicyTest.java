package eu.siacs.conversations.services;

import android.app.Application;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xmpp.Jid;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, manifest = Config.NONE, sdk = 34)
public class SecureSearchRepairAccountPolicyTest {
    @Test public void retainedDisabledAndSoftDisabledAccountsRemainEligibleOnlyForAsyncInitial() {
        final var account = new Account(Jid.of("owner@example.test"), "");
        assertTrue(XmppConnectionService.permitsSecureSearchRepairAccount(account, true, true));
        assertTrue(XmppConnectionService.permitsSecureSearchRepairAccount(account, true, false));
        for (final int option : new int[]{Account.OPTION_DISABLED, Account.OPTION_SOFT_DISABLED}) {
            account.setOption(option, true);
            assertFalse(account.isConnectionEnabled());
            assertTrue(XmppConnectionService.permitsSecureSearchRepairAccount(account, true, true));
            assertFalse(XmppConnectionService.permitsSecureSearchRepairAccount(account, true, false));
            assertFalse(XmppConnectionService.permitsSecureSearchRepairAccount(account, false, true));
            account.setOption(option, false);
        }
    }

    @Test public void deletedOrCleaningAccountNeverAdmittedEvenIfConnectionEnabled() {
        final var account = new Account(Jid.of("owner@example.test"), "");
        assertTrue(account.isConnectionEnabled());
        assertFalse(XmppConnectionService.permitsSecureSearchRepairAccount(account, false, true));
        assertFalse(XmppConnectionService.permitsSecureSearchRepairAccount(account, false, false));
        assertFalse(XmppConnectionService.permitsSecureSearchRepairAccount(null, true, true));
    }
}
