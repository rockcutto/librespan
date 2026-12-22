package eu.siacs.conversations.crypto.sasl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.google.common.hash.HashFunction;
import com.google.common.io.BaseEncoding;
import eu.siacs.conversations.crypto.sasl.SaslMechanism.AuthenticationException;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.xmpp.Jid;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class ScramMechanismTest {

    @Test
    public void validIterationCountsAreAccepted() throws Exception {
        for (final int iterations : new int[] {1, 4096}) {
            final ScramMechanism mechanism = new ScramSha1(account());
            final String clientFirst = mechanism.getClientFirstMessage(null);
            final String response =
                    mechanism.getResponse(serverFirst(extractClientNonce(clientFirst), iterations), null);
            assertNotNull(response);
            assertFalse(response.isEmpty());
        }
    }

    @Test
    public void iterationCountAtUpperBoundIsAccepted() throws Exception {
        final ScramMechanism mechanism = new ScramSha1(account());
        final String clientFirst = mechanism.getClientFirstMessage(null);
        // i=1000000 passes the range check, so the failure (if any) must come from the nonce check
        // rather than the iteration-count check. A non-matching nonce avoids running 1_000_000
        // PBKDF2 rounds here.
        final String challenge = serverFirst("non-matching-nonce", 1_000_000);
        try {
            mechanism.getResponse(challenge, null);
            fail("expected AuthenticationException");
        } catch (final AuthenticationException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("nonce"));
        }
    }

    @Test
    public void iterationCountExceedingLimitIsRejected() throws Exception {
        assertIterationCountRejected(1_000_001);
    }

    @Test
    public void zeroIterationCountIsRejected() throws Exception {
        assertIterationCountRejected(0);
    }

    @Test
    public void negativeIterationCountIsRejected() throws Exception {
        assertIterationCountRejected(-1);
    }

    @Test
    public void alreadyInterruptedThreadFailsAuthenticationCleanly() throws Exception {
        final ScramMechanism mechanism = new ScramSha1(account());
        final String clientFirst = mechanism.getClientFirstMessage(null);
        // A unique salt guarantees a cache miss so that hi() actually executes on this thread.
        final String challenge = serverFirst(extractClientNonce(clientFirst), 4096, "c2FsdA==");
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicReference<String> message = new AtomicReference<>();
        final Thread worker =
                new Thread(
                        () -> {
                            Thread.currentThread().interrupt();
                            try {
                                mechanism.getResponse(challenge, null);
                                failure.set(new AssertionError("expected AuthenticationException"));
                            } catch (final AuthenticationException e) {
                                message.set(e.getMessage());
                            } catch (final Throwable t) {
                                failure.set(t);
                            }
                        });
        worker.start();
        worker.join(10_000);
        assertFalse("worker thread should terminate promptly", worker.isAlive());
        assertNull(failure.get());
        assertEquals("SCRAM computation interrupted", message.get());
    }

    @Test
    public void hiComputationStopsWhenInterrupted() throws Exception {
        final ScramMechanism mechanism = new ScramSha1(account());
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(1);
        final Thread worker =
                new Thread(
                        () -> {
                            started.countDown();
                            try {
                                invokeHi(
                                        mechanism,
                                        "password".getBytes(StandardCharsets.UTF_8),
                                        "salt".getBytes(StandardCharsets.UTF_8),
                                        500_000_000);
                                failure.set(new AssertionError("hi() should have been interrupted"));
                            } catch (final InvocationTargetException e) {
                                failure.set(e.getCause());
                            } catch (final Throwable t) {
                                failure.set(t);
                            }
                        });
        worker.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        Thread.sleep(100);
        worker.interrupt();
        worker.join(10_000);
        assertFalse("hi() should terminate promptly on interrupt", worker.isAlive());
        assertTrue("expected InterruptedException, got " + failure.get(),
                failure.get() instanceof InterruptedException);
    }

    @Test
    public void cachedKeyPairDoesNotBypassInterruption() throws Exception {
        // Populate the static cache with a successful derivation for this password/salt/iterations.
        final ScramMechanism first = new ScramSha1(account());
        first.getResponse(serverFirst(extractClientNonce(first.getClientFirstMessage(null)), 4096), null);

        // A fresh mechanism hits the cache for the same key, so hi() would never run; the pre-cache
        // interrupt check must still fail the cancelled authentication.
        final ScramMechanism second = new ScramSha1(account());
        final String challenge = serverFirst(extractClientNonce(second.getClientFirstMessage(null)), 4096);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicReference<String> message = new AtomicReference<>();
        final Thread worker =
                new Thread(
                        () -> {
                            Thread.currentThread().interrupt();
                            try {
                                second.getResponse(challenge, null);
                                failure.set(new AssertionError("expected AuthenticationException"));
                            } catch (final AuthenticationException e) {
                                message.set(e.getMessage());
                            } catch (final Throwable t) {
                                failure.set(t);
                            }
                        });
        worker.start();
        worker.join(10_000);
        assertFalse("worker thread should terminate promptly", worker.isAlive());
        assertNull(failure.get());
        assertEquals("SCRAM computation interrupted", message.get());
    }

    @Test
    public void waitingThreadDoesNotHaveInterruptFlagSet() throws Exception {
        final String salt = "c2FsdDI="; // unique salt so this test owns its cache key
        final CountDownLatch computationStarted = new CountDownLatch(1);
        final CountDownLatch allowCompletion = new CountDownLatch(1);
        final ScramMechanism computing =
                new ControllableScramSha1(account(), computationStarted, allowCompletion);
        final String challengeA =
                serverFirst(extractClientNonce(computing.getClientFirstMessage(null)), 10_000, salt);

        final ScramMechanism waiting = new ScramSha1(account());
        final String challengeB =
                serverFirst(extractClientNonce(waiting.getClientFirstMessage(null)), 10_000, salt);

        final AtomicReference<Throwable> aFailure = new AtomicReference<>();
        final Thread a =
                new Thread(
                        () -> {
                            try {
                                computing.getResponse(challengeA, null);
                                aFailure.set(new AssertionError("expected AuthenticationException"));
                            } catch (final AuthenticationException e) {
                                aFailure.set(e);
                            } catch (final Throwable t) {
                                aFailure.set(t);
                            }
                        });

        final AtomicReference<Throwable> bFailure = new AtomicReference<>();
        final AtomicBoolean bInterrupted = new AtomicBoolean();
        final Thread b =
                new Thread(
                        () -> {
                            try {
                                waiting.getResponse(challengeB, null);
                                bFailure.set(new AssertionError("expected AuthenticationException"));
                            } catch (final AuthenticationException e) {
                                bFailure.set(e);
                            } catch (final Throwable t) {
                                bFailure.set(t);
                            } finally {
                                bInterrupted.set(Thread.currentThread().isInterrupted());
                            }
                        });

        a.start();
        try {
            // A has entered hi() and holds the cache entry in its loading state.
            assertTrue(
                    "computing thread should start deriving",
                    computationStarted.await(5, TimeUnit.SECONDS));
            b.start();
            awaitThreadBlocked(b); // B is now blocked in CACHE.get waiting for A
            a.interrupt(); // A's hi() throws InterruptedException; B receives the shared failure
        } finally {
            allowCompletion.countDown(); // release A even if the interrupt did not already do so
        }
        a.join(10_000);
        b.join(10_000);

        assertFalse(a.isAlive());
        assertFalse(b.isAlive());
        assertTrue("computing thread must fail auth", aFailure.get() instanceof AuthenticationException);
        assertTrue("waiting thread must fail auth", bFailure.get() instanceof AuthenticationException);
        assertFalse("waiting thread's interrupt flag must remain clear", bInterrupted.get());
    }

    @Test
    public void threadInterruptedWhileWaitingForCacheFailsClosed() throws Exception {
        final String salt = "c2FsdDM="; // unique salt so this test owns its cache key
        final CountDownLatch computationStarted = new CountDownLatch(1);
        final CountDownLatch allowCompletion = new CountDownLatch(1);
        // A computes successfully and caches the key pair; its derivation is gated on allowCompletion.
        final ScramMechanism computing =
                new ControllableScramSha1(account(), computationStarted, allowCompletion);
        final String challengeA =
                serverFirst(extractClientNonce(computing.getClientFirstMessage(null)), 10_000, salt);

        // B waits on the same key and is interrupted while blocked in CACHE.get.
        final ScramMechanism waiting = new ScramSha1(account());
        final String challengeB =
                serverFirst(extractClientNonce(waiting.getClientFirstMessage(null)), 10_000, salt);

        final AtomicReference<Throwable> aFailure = new AtomicReference<>();
        final Thread a =
                new Thread(
                        () -> {
                            try {
                                computing.getResponse(challengeA, null);
                            } catch (final Throwable t) {
                                aFailure.set(t);
                            }
                        });

        final AtomicReference<Throwable> bFailure = new AtomicReference<>();
        final Thread b =
                new Thread(
                        () -> {
                            try {
                                waiting.getResponse(challengeB, null);
                                bFailure.set(new AssertionError("expected AuthenticationException"));
                            } catch (final AuthenticationException e) {
                                bFailure.set(e);
                            } catch (final Throwable t) {
                                bFailure.set(t);
                            }
                        });

        a.start();
        try {
            // A has entered hi() and holds the cache entry in its loading state.
            assertTrue(
                    "computing thread should start deriving",
                    computationStarted.await(5, TimeUnit.SECONDS));
            b.start();
            awaitThreadBlocked(b); // B is now blocked in CACHE.get waiting for A
            b.interrupt(); // interrupt B while it waits; the post-check must fail it closed
        } finally {
            allowCompletion.countDown(); // let A finish so B's wait completes
        }
        a.join(10_000);
        b.join(10_000);

        assertFalse(a.isAlive());
        assertFalse(b.isAlive());
        assertNull("computing thread must succeed", aFailure.get());
        assertTrue("interrupted waiter must fail auth", bFailure.get() instanceof AuthenticationException);
    }

    @Test
    public void scramSha1HiMatchesRfc6070Vectors() throws Exception {
        final ScramMechanism mechanism = new ScramSha1(account());
        final byte[] key = "password".getBytes(StandardCharsets.UTF_8);
        final byte[] salt = "salt".getBytes(StandardCharsets.UTF_8);
        assertEquals("0c60c80f961f0e71f3a9b524af6012062fe037a6", hex(invokeHi(mechanism, key, salt, 1)));
        assertEquals("4b007901b765489abead49d926f721d065a429c1", hex(invokeHi(mechanism, key, salt, 4096)));
    }

    @Test
    public void scramSha1MatchesRfc5802Vectors() throws Exception {
        final ScramMechanism mechanism = new ScramSha1(account());
        final byte[] salt = BaseEncoding.base64().decode("W22ZaJ0SNY7soEsUEjb6gQ==");
        final byte[] saltedPassword = invokeHi(mechanism, "pencil".getBytes(StandardCharsets.UTF_8), salt, 4096);
        final byte[] clientKey = invokeHmac(mechanism, saltedPassword, "Client Key".getBytes(StandardCharsets.UTF_8));
        final byte[] serverKey = invokeHmac(mechanism, saltedPassword, "Server Key".getBytes(StandardCharsets.UTF_8));
        final byte[] storedKey = invokeDigest(mechanism, clientKey);

        assertEquals("147ea8339ba2ad1726ed688b8d20ea2fee09ecb0", hex(saltedPassword));
        assertEquals("33bb7ec098a5cc62e99968fc344f6d97769e2d72", hex(clientKey));
        assertEquals("836a44cd7dad31aa226f14c3e187c1264ab5cbcc", hex(storedKey));
        assertEquals("64690d8ec98ac155f90b9cfcd2f1b11d9d368ce2", hex(serverKey));

        final String authMessage =
                "n=user,r=rOprNGfwEbeRWgbNEkqO,"
                        + "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,"
                        + "s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096,"
                        + "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0";
        final byte[] authMessageBytes = authMessage.getBytes(StandardCharsets.UTF_8);
        final byte[] clientSignature = invokeHmac(mechanism, storedKey, authMessageBytes);
        final byte[] serverSignature = invokeHmac(mechanism, serverKey, authMessageBytes);

        assertEquals("NxII6noLm3UpyIjcNk1DjtdZIIQ=", BaseEncoding.base64().encode(xor(clientKey, clientSignature)));
        assertEquals("Tq1dKKdFondzApGMADAzcCNmCr4=", BaseEncoding.base64().encode(serverSignature));
    }

    @Test
    public void scramSha256MatchesRfc7677Vectors() throws Exception {
        final ScramMechanism mechanism = new ScramSha256(account());
        final byte[] salt = BaseEncoding.base64().decode("W22ZaJ0SNY7soEsUEjb6gQ==");
        final byte[] saltedPassword = invokeHi(mechanism, "pencil".getBytes(StandardCharsets.UTF_8), salt, 4096);
        final byte[] clientKey = invokeHmac(mechanism, saltedPassword, "Client Key".getBytes(StandardCharsets.UTF_8));
        final byte[] serverKey = invokeHmac(mechanism, saltedPassword, "Server Key".getBytes(StandardCharsets.UTF_8));
        final byte[] storedKey = invokeDigest(mechanism, clientKey);

        final String authMessage =
                "n=user,r=rOprNGfwEbeRWgbNEkqO,"
                        + "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,"
                        + "s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096,"
                        + "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0";
        final byte[] authMessageBytes = authMessage.getBytes(StandardCharsets.UTF_8);
        final byte[] clientSignature = invokeHmac(mechanism, storedKey, authMessageBytes);
        final byte[] serverSignature = invokeHmac(mechanism, serverKey, authMessageBytes);

        assertEquals("dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=", BaseEncoding.base64().encode(xor(clientKey, clientSignature)));
        assertEquals("6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=", BaseEncoding.base64().encode(serverSignature));
    }

    private static void assertIterationCountRejected(final int iterations) throws Exception {
        final ScramMechanism mechanism = new ScramSha1(account());
        final String clientFirst = mechanism.getClientFirstMessage(null);
        try {
            mechanism.getResponse(serverFirst(extractClientNonce(clientFirst), iterations), null);
            fail("expected AuthenticationException");
        } catch (final AuthenticationException e) {
            assertEquals("Server sent an invalid iteration count", e.getMessage());
        }
    }

    private static Account account() {
        return new Account(Jid.of("user@example.test"), "pencil");
    }

    private static String serverFirst(final String clientNonce, final int iterations) {
        return serverFirst(clientNonce, iterations, "W22ZaJ0SNY7soEsUEjb6gQ==");
    }

    private static String serverFirst(final String clientNonce, final int iterations, final String salt) {
        final String raw = "r=" + clientNonce + "server,s=" + salt + ",i=" + iterations;
        return BaseEncoding.base64().encode(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String extractClientNonce(final String clientFirstMessage) {
        final String raw = new String(BaseEncoding.base64().decode(clientFirstMessage), StandardCharsets.UTF_8);
        return raw.substring(raw.indexOf("r=") + 2);
    }

    /** Waits until the given thread is parked (blocked waiting on a latch/future), not by a fixed sleep. */
    private static void awaitThreadBlocked(final Thread thread) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.sleep(1);
        }
        fail("thread did not block within 10s; state=" + thread.getState());
    }

    private static byte[] invokeHi(final ScramMechanism mechanism, final byte[] key, final byte[] salt, final int iterations)
            throws Exception {
        return (byte[]) method("hi", byte[].class, byte[].class, int.class).invoke(mechanism, key, salt, iterations);
    }

    private static byte[] invokeHmac(final ScramMechanism mechanism, final byte[] key, final byte[] input)
            throws Exception {
        return (byte[]) method("hmac", byte[].class, byte[].class).invoke(mechanism, key, input);
    }

    private static byte[] invokeDigest(final ScramMechanism mechanism, final byte[] bytes) throws Exception {
        return (byte[]) method("digest", byte[].class).invoke(mechanism, bytes);
    }

    private static Method method(final String name, final Class<?>... parameterTypes) throws Exception {
        final Method method = ScramMechanism.class.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        return method;
    }

    private static byte[] xor(final byte[] a, final byte[] b) {
        final byte[] out = new byte[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = (byte) (a[i] ^ b[i]);
        }
        return out;
    }

    private static String hex(final byte[] bytes) {
        return BaseEncoding.base16().lowerCase().encode(bytes);
    }

    /**
     * Test-only SCRAM-SHA-1 that lets a test control exactly when the key derivation (hi()) begins
     * and completes, instead of depending on how long the HMAC computation takes. The first call to
     * {@link #getHMac} is the start of hi(); it signals {@code computationStarted} and then blocks
     * until {@code allowCompletion} is released, keeping the cache entry in its loading state so a
     * concurrent thread blocks in {@code CACHE.get}.
     */
    private static final class ControllableScramSha1 extends ScramSha1 {
        private final CountDownLatch computationStarted;
        private final CountDownLatch allowCompletion;
        private boolean first = true;

        private ControllableScramSha1(
                final Account account,
                final CountDownLatch computationStarted,
                final CountDownLatch allowCompletion) {
            super(account);
            this.computationStarted = computationStarted;
            this.allowCompletion = allowCompletion;
        }

        @Override
        protected HashFunction getHMac(final byte[] key) {
            if (first) {
                first = false;
                computationStarted.countDown();
                try {
                    allowCompletion.await();
                } catch (final InterruptedException e) {
                    // hi() checks the interrupt flag on its next loop iteration and fails closed.
                    Thread.currentThread().interrupt();
                }
            }
            return super.getHMac(key);
        }
    }
}
