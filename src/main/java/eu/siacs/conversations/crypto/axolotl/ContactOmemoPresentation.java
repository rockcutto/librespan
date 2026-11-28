package eu.siacs.conversations.crypto.axolotl;

import java.util.List;

/** Immutable rendering data, with no live session or identity key references. */
public final class ContactOmemoPresentation {
    public static final class Device {
        public final int id;
        public final String fingerprint;
        public final FingerprintStatus trust;
        public final OmemoTrustUxStore.State uxState;

        Device(int id, String fingerprint, FingerprintStatus trust, OmemoTrustUxStore.State uxState) {
            this.id = id;
            this.fingerprint = fingerprint;
            this.trust = trust;
            this.uxState = uxState;
        }
    }

    public final List<Device> devices;
    public final boolean verifiedContact;
    public final int activeDevices;
    public final int attentionDevices;
    public final boolean changedDevices;
    public final boolean filterInactive;

    ContactOmemoPresentation(List<Device> devices, boolean verifiedContact, boolean filterInactive) {
        this.devices = List.copyOf(devices);
        this.verifiedContact = verifiedContact;
        this.filterInactive = filterInactive;
        int active = 0;
        int attention = 0;
        boolean changed = false;
        for (Device device : devices) {
            if (!device.trust.isActive()) continue;
            active++;
            if (device.uxState != OmemoTrustUxStore.State.VERIFIED) attention++;
            changed |= device.uxState == OmemoTrustUxStore.State.CHANGED;
        }
        this.activeDevices = active;
        this.attentionDevices = attention;
        this.changedDevices = changed;
    }
}
