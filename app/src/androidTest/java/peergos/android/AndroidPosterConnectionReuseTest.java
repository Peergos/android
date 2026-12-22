package peergos.android;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Writes to S3 keep their connections: each new one costs a TLS handshake and a slow start, many round trips away */
@RunWith(AndroidJUnit4.class)
public class AndroidPosterConnectionReuseTest {

    private ServerSocket server;
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile int idleCloseMillis = 0;
    private final List<Socket> open = Collections.synchronizedList(new ArrayList<>());
    private AndroidPoster poster;

    @Before
    public void start() throws IOException {
        server = new ServerSocket();
        server.bind(new InetSocketAddress(0));
        Thread accept = new Thread(() -> {
            try {
                while (true) {
                    Socket s = server.accept();
                    connections.incrementAndGet();
                    open.add(s);
                    Thread t = new Thread(() -> serve(s), "keep-alive");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (IOException closed) {
            }
        }, "accept");
        accept.setDaemon(true);
        accept.start();
        poster = new AndroidPoster(new URL("http://localhost:" + server.getLocalPort() + "/"), true);
    }

    @After
    public void stop() throws IOException {
        server.close();
        for (Socket s : open)
            s.close();
    }

    private void serve(Socket s) {
        try (Socket socket = s) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            while (true) {
                socket.setSoTimeout(idleCloseMillis);
                String line;
                try {
                    line = readLine(in);
                } catch (SocketTimeoutException idle) {
                    return; // as Backblaze does after 5s
                }
                if (line == null)
                    return;
                socket.setSoTimeout(0);
                long length = 0;
                for (String h = readLine(in); h != null && ! h.isEmpty(); h = readLine(in))
                    if (h.toLowerCase().startsWith("content-length:"))
                        length = Long.parseLong(h.substring(15).trim());
                for (long i = 0; i < length; i++)
                    if (in.read() < 0)
                        return;
                requests.incrementAndGet();
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        } catch (IOException e) {
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n')
                return b.toString().trim();
            b.append((char) c);
        }
        return b.length() == 0 ? null : b.toString();
    }

    private static final byte[] BLOCK = new byte[1 << 20];

    @Test(timeout = 120_000)
    public void sequentialPutsReuseOneConnection() {
        for (int i = 0; i < 20; i++)
            poster.put("block" + i, BLOCK, Collections.emptyMap(), 30_000).join();
        assertEquals(1, connections.get());
    }

    @Test(timeout = 120_000)
    public void concurrentPutsReuseTheirConnections() {
        for (int round = 0; round < 4; round++) {
            List<CompletableFuture<byte[]>> puts = new ArrayList<>();
            for (int i = 0; i < 24; i++)
                puts.add(poster.put("block" + round + "-" + i, BLOCK, Collections.emptyMap(), 30_000));
            puts.forEach(CompletableFuture::join);
        }
        // with HttpURLConnection's default of 5 idle connections this took 73
        assertTrue("took " + connections.get() + " connections", connections.get() <= 24);
    }

    @Test(timeout = 120_000)
    public void aPutOnAConnectionTheServerClosedWhileIdleGoesOnANewOne() throws Exception {
        idleCloseMillis = 500;
        poster.put("first", BLOCK, Collections.emptyMap(), 30_000).join();
        Thread.sleep(1500);
        long start = System.currentTimeMillis();
        poster.put("second", BLOCK, Collections.emptyMap(), 30_000).join();
        assertTrue("no retry's backoff", System.currentTimeMillis() - start < 1000);
        assertEquals(2, requests.get());
        assertEquals(2, connections.get());
    }
}
