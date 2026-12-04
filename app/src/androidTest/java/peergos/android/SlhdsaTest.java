package peergos.android;

import android.os.Bundle;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import peergos.server.Main;
import peergos.server.crypto.asymmetric.slhdsa.JavaSlhdsa;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.crypto.SigningKeyPair;
import peergos.shared.crypto.asymmetric.PublicSigningKey;
import peergos.shared.crypto.asymmetric.SigningDomain;
import peergos.shared.crypto.asymmetric.slhdsa.Slhdsa;
import peergos.shared.crypto.hash.PublicKeyHash;
import peergos.shared.login.DeviceTokenStore;
import peergos.shared.storage.ContentAddressedStorage;
import peergos.shared.user.HttpPoster;
import peergos.shared.user.UserContext;
import peergos.shared.user.fs.AsyncReader;
import peergos.shared.user.fs.FileWrapper;
import peergos.shared.util.ArrayOps;
import peergos.shared.util.Futures;

/** SLH-DSA identities and hybrid writers on Android: the pure Java SLH-DSA matches the desktop's, and an account
 *  signs up, migrates and logs in through the app's own crypto and poster, against a server on the host. */
@RunWith(AndroidJUnit4.class)
public class SlhdsaTest {

    @After
    public void defaults() {
        SigningKeyPair.setSlhdsaIdentities(false);
        SigningKeyPair.setHybridWriters(false);
    }

    private static byte[] seed() {
        byte[] seed = new byte[Slhdsa.SEED_BYTES];
        for (int i = 0; i < seed.length; i++)
            seed[i] = (byte) i;
        return seed;
    }

    /** The values the desktop JVM gives for the same seed, message and randomness */
    @Test
    public void matchesTheDesktop() throws Exception {
        byte[] seed = seed();
        Assert.assertEquals("202122232425262728292a2b2c2d2e2f3b56e816847f000386aeec2e2bb9e1b5",
                ArrayOps.bytesToHex(new JavaSlhdsa().publicKey(seed)));
        byte[][] keys = JavaSlhdsa.keyGenInternal(Arrays.copyOfRange(seed, 0, 16), Arrays.copyOfRange(seed, 16, 32),
                Arrays.copyOfRange(seed, 32, 48));
        byte[] sig = JavaSlhdsa.signPure("peergos".getBytes(), "LOGIN".getBytes(), keys[0], new byte[16]);
        Assert.assertEquals(Slhdsa.SIGNATURE_BYTES, sig.length);
        Assert.assertEquals("463698ef383b83b6ee6194c3d8bcaa7d23b25db12dcf699c472b070225e06246",
                ArrayOps.bytesToHex(MessageDigest.getInstance("SHA-256").digest(sig)));
        Assert.assertTrue(JavaSlhdsa.verifyPure("peergos".getBytes(), sig, "LOGIN".getBytes(), keys[1]));
    }

    @Test
    public void appCryptoSignsWithSlhdsa() {
        Crypto crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
        SigningKeyPair pair = SigningKeyPair.randomSlhdsa(crypto.random, crypto.slhdsa);
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, pair.publicSigningKey.type());
        byte[] message = "hello".getBytes();
        long t0 = System.nanoTime();
        byte[] signed = pair.secretSigningKey.signMessage(message, SigningDomain.POINTER).join();
        Log.i("SlhdsaBench", String.format("first sign: %.1f ms", (System.nanoTime() - t0) / 1e6));
        Assert.assertArrayEquals(message, pair.publicSigningKey.unsignMessage(signed, SigningDomain.POINTER).join());
        signed[100] ^= 1;
        try {
            pair.publicSigningKey.unsignMessage(signed, SigningDomain.POINTER).join();
            Assert.fail("Tampered signature accepted");
        } catch (Throwable expected) {}
    }

    @Test
    public void benchmark() {
        byte[] seed = seed();
        byte[][] keys = JavaSlhdsa.keyGenInternal(Arrays.copyOfRange(seed, 0, 16), Arrays.copyOfRange(seed, 16, 32),
                Arrays.copyOfRange(seed, 32, 48));
        byte[] msg = new byte[100];
        byte[] sig = JavaSlhdsa.signPure(msg, new byte[0], keys[0], new byte[16]);
        time("sign", () -> JavaSlhdsa.signPure(msg, new byte[0], keys[0], new byte[16]));
        time("verify", () -> JavaSlhdsa.verifyPure(msg, sig, new byte[0], keys[1]));
    }

    private static void time(String op, Runnable f) {
        for (int i = 0; i < 3; i++)
            f.run();
        int n = 0;
        long t0 = System.nanoTime();
        while (System.nanoTime() - t0 < 4_000_000_000L) {
            f.run();
            n++;
        }
        Log.i("SlhdsaBench", String.format("java %s: %.1f ms (%d ops)", op, (System.nanoTime() - t0) / 1e6 / n, n));
    }

    private static NetworkAccess network(Crypto crypto) throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String host = args.getString("peergosHost", "10.0.2.2");
        int port = Integer.parseInt(args.getString("peergosPort", "8000"));
        HttpPoster poster = new AndroidPoster(new URL("http://" + host + ":" + port), false,
                Optional.empty(), Optional.of("peergos-android-test"));
        ContentAddressedStorage localDht = NetworkAccess.buildLocalDht(poster, true, crypto.hasher);
        return NetworkAccess.buildViaPeergosInstance(poster, poster, localDht,
                5_000, crypto.hasher, false, DeviceTokenStore.inMemory()).join();
    }

    private static String freshUsername() {
        return "slh" + (System.currentTimeMillis() % 1_000_000_000);
    }

    private static PublicSigningKey.Type keyType(UserContext user, PublicKeyHash key) {
        return user.network.dhtClient.getSigningKey(user.signer.publicKeyHash, key).join().get().type();
    }

    private static CompletableFuture<peergos.shared.login.mfa.MultiFactorAuthResponse> noMfa(peergos.shared.login.mfa.MultiFactorAuthRequest req) {
        return Futures.errored(new IllegalStateException("No second factor"));
    }

    private static void writeAndRead(UserContext user, Crypto crypto, String password) {
        byte[] data = new byte[200 * 1024];
        new Random(7).nextBytes(data);
        user.getUserRoot().join().uploadOrReplaceFile("data.bin", AsyncReader.build(data), data.length,
                user.network, crypto, () -> false, x -> {}).join();

        UserContext again = UserContext.signIn(user.username, password, SlhdsaTest::noMfa, user.network.clear(), crypto).join();
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, keyType(again, again.signer.publicKeyHash));
        FileWrapper file = again.getByPath("/" + user.username + "/data.bin").join().get();
        byte[] read = new byte[data.length];
        file.getInputStream(again.network, crypto, x -> {}).join().readIntoArray(read, 0, read.length).join();
        Assert.assertArrayEquals(data, read);
    }

    @Test
    public void signUpWithAnSlhdsaIdentityAndHybridWriters() throws Exception {
        Crypto crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
        SigningKeyPair.setSlhdsaIdentities(true);
        SigningKeyPair.setHybridWriters(true);
        String username = freshUsername(), password = "slhdsa-android-password";
        long t0 = System.currentTimeMillis();
        UserContext user = UserContext.signUp(username, password, "", network(crypto), crypto).join();
        Log.i("SlhdsaBench", "signup: " + (System.currentTimeMillis() - t0) + " ms");
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, keyType(user, user.signer.publicKeyHash));
        Assert.assertEquals(PublicSigningKey.Type.HybridEd25519MLDSA, keyType(user, user.getUserRoot().join().writer()));
        writeAndRead(user, crypto, password);
    }

    @Test
    public void anEd25519AccountMovesToSlhdsaAtLogin() throws Exception {
        Crypto crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
        String username = freshUsername(), password = "slhdsa-android-password";
        UserContext old = UserContext.signUp(username, password, "", network(crypto), crypto).join();
        Assert.assertEquals(PublicSigningKey.Type.Ed25519, keyType(old, old.signer.publicKeyHash));

        SigningKeyPair.setSlhdsaIdentities(true);
        SigningKeyPair.setHybridWriters(true);
        long t0 = System.currentTimeMillis();
        UserContext moved = UserContext.signIn(username, password, SlhdsaTest::noMfa, network(crypto), crypto).join();
        Log.i("SlhdsaBench", "migrating login: " + (System.currentTimeMillis() - t0) + " ms");
        Assert.assertEquals(PublicSigningKey.Type.SlhdsaSha2_128f, keyType(moved, moved.signer.publicKeyHash));
        Assert.assertEquals(PublicSigningKey.Type.HybridEd25519MLDSA, keyType(moved, moved.getUserRoot().join().writer()));
        writeAndRead(moved, crypto, password);
    }
}
