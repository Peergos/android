package peergos.android;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Optional;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import peergos.server.Main;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.corenode.CoreNode;
import peergos.shared.login.DeviceTokenStore;
import peergos.shared.storage.ContentAddressedStorage;
import peergos.shared.user.HttpPoster;
import peergos.shared.user.UserContext;
import peergos.shared.user.fs.AsyncReader;
import peergos.shared.user.fs.FileWrapper;
import peergos.shared.util.AsyncSemaphore;
import peergos.shared.util.PathUtil;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/** Uploads a file to a real server through the app's own local server, as its page does, then reads it back.
 *  Run with -e benchServer https://... -e benchUser ... -e benchPass ... [-e benchMB 200] */
@RunWith(AndroidJUnit4.class)
public class LocalAppTransferBench {
    private static final String TAG = "TransferBench";

    @Test
    public void uploadAndDownload() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String server = args.getString("benchServer");
        Assume.assumeTrue("needs -e benchServer", server != null);
        String user = args.getString("benchUser"), pass = args.getString("benchPass");
        int mb = Integer.parseInt(args.getString("benchMB", "200"));

        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Files.write(app.getFilesDir().toPath().resolve("config"), ("server-url = " + server + "\n").getBytes(StandardCharsets.UTF_8));
        try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
            Crypto crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
            // as the WebView reaches the local server: 6 connections at most
            HttpPoster poster = new SixConnections(new AndroidPoster(new URL("http://localhost:" + MainActivity.PORT + "/"), false));
            ContentAddressedStorage localDht = NetworkAccess.buildLocalDht(poster, true, crypto.hasher);
            long end = System.currentTimeMillis() + 120_000;
            while (true) {
                try {
                    localDht.ids().join();
                    break;
                } catch (RuntimeException notYet) {
                    if (System.currentTimeMillis() > end)
                        throw notYet;
                    Thread.sleep(500);
                }
            }
            CoreNode core = NetworkAccess.buildDirectCorenode(poster);
            ContentAddressedStorage dht = NetworkAccess.buildDirectS3Blockstore(localDht, core, poster, true, crypto.hasher).join();
            NetworkAccess network = NetworkAccess.buildToPeergosServer(Collections.emptyList(), core, dht, poster, poster,
                    7_000, crypto.hasher, Collections.emptyList(), false, DeviceTokenStore.inMemory());
            Log.i(TAG, "page storage " + dht.getClass().getSimpleName());
            UserContext context = UserContext.signIn(user, pass, req -> {
                throw new IllegalStateException("no MFA");
            }, network, crypto).join();

            long size = mb * 1024L * 1024;
            File source = new File(app.getCacheDir(), "bench.bin");
            MessageDigest sourceHash = MessageDigest.getInstance("SHA-256");
            try (OutputStream out = new FileOutputStream(source)) {
                byte[] buf = new byte[1 << 20];
                Random r = new Random();
                for (int i = 0; i < mb; i++) {
                    r.nextBytes(buf);
                    sourceHash.update(buf);
                    out.write(buf);
                }
            }
            String name = "androidbench-" + System.currentTimeMillis() + ".bin";
            AsyncReader reader = new AndroidAsyncReader(new FileInputStream(source), () -> {
                try {
                    return new FileInputStream(source);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            long t0 = System.nanoTime();
            context.getUserRoot().join().uploadOrReplaceFile(name, reader, (int) (size >>> 32), (int) size, network, crypto, x -> {}).join();
            report("UPLOAD", mb, t0);
            source.delete();

            FileWrapper file = context.getByPath(PathUtil.get(user, name)).join().get();
            assertEquals(size, file.getSize());
            long t1 = System.nanoTime();
            AsyncReader in = file.getInputStream(network, crypto, x -> {}).join();
            MessageDigest readHash = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[5 << 20];
            for (long read = 0; read < size; ) {
                int n = in.readIntoArray(buf, 0, (int) Math.min(buf.length, size - read)).join();
                readHash.update(buf, 0, n);
                read += n;
            }
            report("DOWNLOAD", mb, t1);
            assertArrayEquals("downloaded bytes differ", sourceHash.digest(), readHash.digest());

            FileWrapper root = context.getUserRoot().join();
            file.remove(root, PathUtil.get(user, name), context).join();
        }
    }

    static final class SixConnections implements HttpPoster {
        private final HttpPoster target;
        private final AsyncSemaphore slots = new AsyncSemaphore(6);

        SixConnections(HttpPoster target) {
            this.target = target;
        }

        private <T> CompletableFuture<T> limited(Supplier<CompletableFuture<T>> request) {
            return slots.acquire().thenCompose(x -> request.get().whenComplete((r, t) -> slots.release()));
        }

        @Override
        public CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, int timeoutMillis) {
            return limited(() -> target.post(url, payload, unzip, timeoutMillis));
        }

        @Override
        public CompletableFuture<byte[]> postUnzip(String url, byte[] payload, int timeoutMillis) {
            return limited(() -> target.postUnzip(url, payload, timeoutMillis));
        }

        @Override
        public CompletableFuture<byte[]> put(String url, byte[] payload, Map<String, String> headers) {
            return limited(() -> target.put(url, payload, headers));
        }

        @Override
        public CompletableFuture<byte[]> put(String url, byte[] payload, Map<String, String> headers, int timeoutMillis) {
            return limited(() -> target.put(url, payload, headers, timeoutMillis));
        }

        @Override
        public CompletableFuture<byte[]> get(String url, Map<String, String> headers) {
            return limited(() -> target.get(url, headers));
        }

        @Override
        public CompletableFuture<byte[]> get(String url) {
            return limited(() -> target.get(url));
        }
    }

    private static void report(String what, int mb, long t0) {
        double s = (System.nanoTime() - t0) / 1e9;
        Log.i(TAG, String.format("== %s %dMB: %.1fs, %.1f MB/s (%.0f Mbit/s)", what, mb, s, mb / s * 1.048576, mb * 8.388608 / s));
    }
}
