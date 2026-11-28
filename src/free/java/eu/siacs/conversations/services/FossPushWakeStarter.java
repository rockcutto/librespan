package eu.siacs.conversations.services;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import eu.siacs.conversations.receiver.SystemEventReceiver;
import java.util.HashMap;
import java.util.Map;

/** Process-local successful-start admission, never a receipt or XMPP-completion marker. */
final class FossPushWakeStarter {
    enum Start { REQUESTED, DENIED, COALESCED }
    interface Launcher { void start(Context context, Intent intent); }
    interface Clock { long elapsed(); }
    private static final FossPushWakeStarter INSTANCE = new FossPushWakeStarter(
            SystemClock::elapsedRealtime, (context, intent) -> ContextCompat.startForegroundService(context, intent));
    private static final long WINDOW_MS = 5000L;
    private final Clock clock;
    private final Launcher launcher;
    private final Map<String, Attempt> started = new HashMap<>();
    private static final class Attempt {
        final String owner;
        final long acceptedAt;
        Attempt(String owner, long acceptedAt) { this.owner=owner; this.acceptedAt=acceptedAt; }
    }
    FossPushWakeStarter(Clock clock, Launcher launcher) { this.clock=clock; this.launcher=launcher; }
    static Start request(Context context, FossPushStore.WakeReceipt receipt) { return INSTANCE.start(context,receipt); }
    synchronized Start start(Context context, FossPushStore.WakeReceipt receipt) {
        final long now=clock.elapsed();
        started.entrySet().removeIf(entry -> now-entry.getValue().acceptedAt >= WINDOW_MS
                || now < entry.getValue().acceptedAt);
        final Attempt previous=started.get(receipt.uuid);
        if (receipt.wasPending && previous!=null && previous.owner.equals(receipt.owner)
                && now>=previous.acceptedAt && now-previous.acceptedAt<WINDOW_MS) {
            PushDeliveryDiagnostics.record(context,PushDeliveryDiagnostics.Event.WAKE_COALESCED,
                    PushDeliveryDiagnostics.Reason.NONE,receipt.owner,receipt.version);
            return Start.COALESCED;
        }
        Intent wake=new Intent(context,XmppConnectionService.class);
        wake.setAction(XmppConnectionService.ACTION_FOSS_PUSH_WAKE);
        wake.putExtra("push_account_uuid",receipt.uuid);
        PushDeliveryDiagnostics.putWakeTrace(wake,receipt.owner,receipt.version);
        wake.putExtra(SystemEventReceiver.EXTRA_NEEDS_FOREGROUND_SERVICE,true);
        PushDeliveryDiagnostics.record(context,PushDeliveryDiagnostics.Event.WAKE_START_REQUESTED,
                PushDeliveryDiagnostics.Reason.NONE,receipt.owner,receipt.version);
        try {
            launcher.start(context,wake);
            started.put(receipt.uuid,new Attempt(receipt.owner,now));
            PushDeliveryDiagnostics.record(context,PushDeliveryDiagnostics.Event.WAKE_START_ACCEPTED,
                    PushDeliveryDiagnostics.Reason.ANDROID_ACCEPTED,receipt.owner,receipt.version);
            return Start.REQUESTED;
        } catch (RuntimeException denied) {
            PushDeliveryDiagnostics.record(context,PushDeliveryDiagnostics.Event.WAKE_START_DENIED,
                    PushDeliveryDiagnostics.Reason.ANDROID_RESTRICTION,receipt.owner,receipt.version);
            started.remove(receipt.uuid);
            return Start.DENIED;
        }
    }
}
