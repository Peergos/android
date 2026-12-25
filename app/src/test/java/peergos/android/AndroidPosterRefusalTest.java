package peergos.android;

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.Optional;
import java.util.concurrent.CompletionException;

import peergos.server.util.HttpUtil;
import peergos.shared.MaybeMultihash;
import peergos.shared.io.ipfs.Cid;
import peergos.shared.storage.MajorRateLimitException;
import peergos.shared.storage.PointerCasException;
import peergos.shared.storage.RateLimitException;
import peergos.shared.storage.StorageQuotaExceededException;
import peergos.shared.storage.TooManyRequestsException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** A refused request reports the server's reason as the desktop client does, so a lost commit race is merged. */
public class AndroidPosterRefusalTest {

    private HttpServer server;
    private volatile String reason;
    private volatile int status;

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/refuse", ex -> {
            ex.getRequestBody().readAllBytes();
            if (reason == null)
                ex.sendResponseHeaders(status, -1);
            else
                HttpUtil.replyErrorWithCode(ex, status, reason);
            ex.close();
        });
        server.start();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private Throwable refusedWith(String message) throws IOException {
        return refusedWith(400, message, false);
    }

    /** With get, the request is the GET a public server is sent. */
    private Throwable refusedWith(int code, String message, boolean get) throws IOException {
        status = code;
        reason = message;
        AndroidPoster poster = new AndroidPoster(new URL("http://127.0.0.1:" + server.getAddress().getPort() + "/"), get);
        try {
            if (get)
                poster.get("refuse").join();
            else
                poster.post("refuse", new byte[]{1}, false, 5_000).join();
            fail("the request should be refused");
            return null;
        } catch (CompletionException e) {
            return e.getCause();
        }
    }

    @Test(timeout = 30_000)
    public void aLostCommitRaceIsAPointerCasException() throws IOException {
        PointerCasException sent = new PointerCasException(
                MaybeMultihash.of(Cid.decode("zdpuAosNer6TG62kMKLvNuVHvKiMhSnYHCp7UTqYCQ1SKujWV")), Optional.of(523L),
                MaybeMultihash.of(Cid.decode("zdpuAnUM9Me3m2Xvxcg3VQy5Yde9KcGe9JUisKHCYJuqViHYB")));
        Throwable got = refusedWith(sent.getMessage());
        assertTrue(String.valueOf(got), got instanceof PointerCasException);
        PointerCasException cas = (PointerCasException) got;
        assertEquals(sent.existing, cas.existing);
        assertEquals(sent.sequence, cas.sequence);
        assertEquals(sent.claimedExisting, cas.claimedExisting);
    }

    @Test(timeout = 30_000)
    public void aFullAccountIsAStorageQuotaExceededException() throws IOException {
        String full = "Storage quota reached! \nUsed 20 out of 10 bytes.";
        Throwable got = refusedWith(full);
        assertTrue(String.valueOf(got), got instanceof StorageQuotaExceededException);
        assertEquals(full, got.getMessage());
    }

    @Test(timeout = 30_000)
    public void aFullQueueIsARateLimit() throws IOException {
        Throwable got = refusedWith("Queue full");
        assertTrue(String.valueOf(got), got instanceof RateLimitException);
    }

    @Test(timeout = 30_000)
    public void anyOtherReasonArrivesDecoded() throws IOException {
        Throwable got = refusedWith("Invalid signature: a+b, c/d?");
        assertEquals("Invalid signature: a+b, c/d?", got.getMessage());
    }

    @Test(timeout = 30_000)
    public void aUserOrServerLimitIsAMajorRateLimit() throws IOException {
        String limit = "Rate Limit: User request limit exceeded. Please try again later.";
        for (boolean get : new boolean[]{false, true}) {
            Throwable got = refusedWith(429, limit, get);
            assertTrue(String.valueOf(got), got instanceof MajorRateLimitException);
            assertEquals(limit, got.getMessage());
        }
    }

    @Test(timeout = 30_000)
    public void anyOther429IsTooManyRequests() throws IOException {
        for (boolean get : new boolean[]{false, true}) {
            Throwable got = refusedWith(429, "Too many requests from 203.0.113.7", get);
            assertTrue(String.valueOf(got), got instanceof TooManyRequestsException);
            assertEquals("Too many requests from 203.0.113.7", got.getMessage());
            got = refusedWith(429, null, get);
            assertTrue(String.valueOf(got), got instanceof TooManyRequestsException);
            assertEquals("Too Many Requests", got.getMessage());
        }
    }

    @Test(timeout = 30_000)
    public void aGatewayErrorIsARateLimit() throws IOException {
        for (int code : new int[]{502, 503, 504})
            for (boolean get : new boolean[]{false, true}) {
                Throwable got = refusedWith(code, null, get);
                assertTrue(code + " " + got, got instanceof RateLimitException);
                assertTrue(code + " " + got, ! (got instanceof TooManyRequestsException));
            }
    }

    @Test(timeout = 30_000)
    public void anyOtherServerErrorKeepsItsStatus() throws IOException {
        Throwable got = refusedWith(500, null, false);
        assertTrue(String.valueOf(got), ! (got instanceof RateLimitException));
        assertTrue(String.valueOf(got), got.getMessage().contains("500"));
    }
}
