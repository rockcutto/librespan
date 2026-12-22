package eu.siacs.conversations.crypto.axolotl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import com.google.protobuf.ByteString;
import org.junit.Test;
import org.whispersystems.libsignal.protocol.SignalProtos;

/**
 * Guards the protobuf serialization that OMEMO relies on. Signal-protocol-java 2.6.2 ships
 * protoc-2.5.0-generated classes; a protobuf-java runtime bump to 3.x/4.x would change the generated
 * code API and break these round-trips, so this test pins the wire-level behavior.
 */
public class SignalProtobufRoundTripTest {

    @Test
    public void signalMessageRoundTrips() throws Exception {
        final SignalProtos.SignalMessage.Builder builder = SignalProtos.SignalMessage.newBuilder();
        builder.setRatchetKey(ByteString.copyFrom(new byte[33]));
        builder.setCounter(1);
        builder.setPreviousCounter(0);
        builder.setCiphertext(ByteString.copyFrom(new byte[] {1, 2, 3, 4}));
        final SignalProtos.SignalMessage message = builder.build();
        final byte[] bytes = message.toByteArray();
        final SignalProtos.SignalMessage parsed = SignalProtos.SignalMessage.parseFrom(bytes);
        assertEquals(message, parsed);
        assertEquals(1, parsed.getCounter());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, parsed.getCiphertext().toByteArray());
    }
}
