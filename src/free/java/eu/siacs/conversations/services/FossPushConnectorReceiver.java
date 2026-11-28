package eu.siacs.conversations.services;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import eu.siacs.conversations.utils.Compatibility;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dedicated receiving connector. The existing UnifiedPushDistributor is untouched. */
public abstract class FossPushConnectorReceiver extends BroadcastReceiver {
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final String PREFIX = "org.unifiedpush.android.connector.";

    protected abstract boolean trusted(Context context, Intent intent,
            FossPushStore.Record record, String senderPackage);

    @Override
    public final void onReceive(final Context context, final Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if ((PREFIX+"MESSAGE").equals(intent.getAction())) PushDeliveryDiagnostics.record(context,
                PushDeliveryDiagnostics.Event.PUSH_RECEIVED,PushDeliveryDiagnostics.Reason.NONE);
        final String token;
        try { token = intent.getStringExtra("token"); }
        catch (final RuntimeException malformed) { return; }
        if (token == null) {
            if ((PREFIX+"MESSAGE").equals(intent.getAction())) PushDeliveryDiagnostics.record(context,
                    PushDeliveryDiagnostics.Event.PUSH_REJECTED,PushDeliveryDiagnostics.Reason.TOKEN);
            return;
        }
        final String senderPackage = Build.VERSION.SDK_INT >= 34 ? getSentFromPackage() : null;
        final PendingResult pending = goAsync();
        try { WORK.execute(() -> {
            try {
                final String action = intent.getAction();
                final FossPushStore store = new FossPushStore(context);
                final boolean unregistered = (PREFIX + "UNREGISTERED").equals(action);
                final FossPushStore.Record candidate,record;
                final boolean activeUnregistered;
                try {
                    candidate = unregistered ? store.findByPreviousToken(token) : store.findByToken(token);
                    activeUnregistered = unregistered && candidate == null;
                    record = activeUnregistered ? store.findByToken(token) : candidate;
                } catch (RuntimeException storageFailure) {
                    if ((PREFIX+"MESSAGE").equals(action)) PushDeliveryDiagnostics.record(context,
                            PushDeliveryDiagnostics.Event.WAKE_STORAGE_ERROR,PushDeliveryDiagnostics.Reason.READ);
                    return;
                }
                if (record == null || (!unregistered && !record.enabled)
                        || !trusted(context, intent, record, senderPackage)) {
                    if ((PREFIX+"MESSAGE").equals(action)) PushDeliveryDiagnostics.record(context,
                            PushDeliveryDiagnostics.Event.PUSH_REJECTED,record==null
                                    ?PushDeliveryDiagnostics.Reason.TOKEN:PushDeliveryDiagnostics.Reason.TRUST);
                    return;
                }
                if (unregistered) {
                    if (!new FossPushEventJournal(context).enqueue(
                            activeUnregistered ? "revoked" : "unregistered", token, "")) return;
                    final Intent serviceIntent = new Intent(context, XmppConnectionService.class);
                    serviceIntent.setAction(XmppConnectionService.ACTION_FOSS_PUSH_DRAIN);
                    Compatibility.startService(context, serviceIntent);
                    return;
                }
                if ((PREFIX + "NEW_ENDPOINT").equals(action)) {
                    final String endpoint = intent.getStringExtra("endpoint");
                    if (endpoint == null || endpoint.length() > 1000) return;
                    if (!new FossPushEventJournal(context).enqueue("endpoint", token, endpoint)) return;
                    ack(context, record, intent);
                    final Intent serviceIntent = new Intent(context, XmppConnectionService.class);
                    serviceIntent.setAction(XmppConnectionService.ACTION_FOSS_PUSH_DRAIN);
                    Compatibility.startService(context, serviceIntent);
                } else if ((PREFIX + "MESSAGE").equals(action)) {
                    handleMessage(context, record, intent, store);
                } else if ((PREFIX + "REGISTRATION_FAILED").equals(action)) {
                    if (!new FossPushEventJournal(context).enqueue("failed", token,
                            intent.getStringExtra("reason"))) return;
                    final Intent serviceIntent = new Intent(context, XmppConnectionService.class);
                    serviceIntent.setAction(XmppConnectionService.ACTION_FOSS_PUSH_DRAIN);
                    Compatibility.startService(context, serviceIntent);
                } else if ((PREFIX + "TEMP_UNAVAILABLE").equals(action)) {
                    if (!new FossPushEventJournal(context).enqueue("unavailable", token, "")) return;
                    final Intent serviceIntent = new Intent(context, XmppConnectionService.class);
                    serviceIntent.setAction(XmppConnectionService.ACTION_FOSS_PUSH_DRAIN);
                    Compatibility.startService(context, serviceIntent);
                }
            } catch (final RuntimeException ignored) {
                if ((PREFIX+"MESSAGE").equals(intent.getAction())) PushDeliveryDiagnostics.record(context,
                        PushDeliveryDiagnostics.Event.PUSH_REJECTED,PushDeliveryDiagnostics.Reason.MALFORMED_INTENT);
                // A malformed external broadcast must not crash the process or expose secrets.
            } finally { pending.finish(); }
        }); } catch (final RuntimeException rejected) { pending.finish(); }
    }

    static PushManagementService.WakeResult handleMessage(Context context,
            FossPushStore.Record trustedRecord, Intent incoming, FossPushStore store) {
        final PushManagementService.WakeResult result = PushManagementService.receiveWake(
                context, incoming.getStringExtra("token"), incoming.getByteArrayExtra("bytesMessage"), store);
        // AND_3.1.0 acknowledges reception. A storage error is NEVER local acceptance,
        // but withholding receipt ACK would not comply and would not guarantee a retry.
        // This helper runs only after the receiver established a known trusted route.
        // Unknown tokens never reach it; readiness and durable acceptance are separate.
        ack(context, trustedRecord, incoming);
        return result;
    }

    private static void ack(final Context context, final FossPushStore.Record record, final Intent incoming) {
        final String id = incoming.getStringExtra("id");
        if (id == null || id.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 100 || !"external".equals(record.mode)) return;
        final Intent ack = new Intent("org.unifiedpush.android.distributor.MESSAGE_ACK");
        ack.setPackage(record.distributor);
        ack.putExtra("token", record.token);
        ack.putExtra("id", id);
        context.sendBroadcast(ack);
        PushDeliveryDiagnostics.record(context,PushDeliveryDiagnostics.Event.PUSH_ACK_SENT,
                PushDeliveryDiagnostics.Reason.RECEIPT_ONLY);
    }

    public static final class Embedded extends FossPushConnectorReceiver {
        @Override protected boolean trusted(final Context context, final Intent intent,
                final FossPushStore.Record record, final String senderPackage) {
            return "embedded".equals(record.mode);
        }
    }

    public static final class External extends FossPushConnectorReceiver {
        @Override protected boolean trusted(final Context context, final Intent intent,
                final FossPushStore.Record record, final String senderPackage) {
            if (!"external".equals(record.mode)) return false;
            // AND_3.1.0 replies contain a bearer token, not a distributor PendingIntent.
            // API 34+ can additionally authenticate a shared sender identity when present.
            return FossPushPolicy.trustedExternal(record.distributor, senderPackage);
        }
    }
}
