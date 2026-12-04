package peergos.android;

import org.peergos.util.Futures;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import peergos.server.Main;
import peergos.shared.storage.MajorRateLimitException;
import peergos.shared.storage.PointerCasException;
import peergos.shared.storage.RateLimitException;
import peergos.shared.storage.TooManyRequestsException;
import peergos.shared.user.HttpPoster;
import peergos.shared.util.Serialize;

public class AndroidPoster implements HttpPoster {
    /** Callers cap how many requests they have in flight, and that cap only means anything if a
     *  request returns before it is done. */
    private static final ExecutorService REQUESTS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AndroidPoster");
        t.setDaemon(true);
        return t;
    });

    /** Cuts a request off at its timeout. HttpURLConnection bounds a connect and each read,
     *  but not a body it is sending: a PUT of a block to a peer that stops taking bytes sits
     *  in write for as long as TCP keeps retrying. JavaPoster's timeout covers the request up
     *  to the response headers, and so does this one, except that it starts again with each
     *  piece of the body sent, so a slow upload that keeps going is not cut short; the
     *  response body is read under the read timeout, as there, for a slow download. */
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "AndroidPoster-deadline");
        t.setDaemon(true);
        return t;
    });

    static {
        // a deadline a finished request cancels leaves the queue at once, not when it would have fired, or it
        // keeps the connection, and on Android the body it buffered, for that long
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    /** A timeout of 0 or less is none, as it is for HttpURLConnection's own. */
    static final class Deadline {
        private static final int ACTIVE = 0, DONE = 1, CUT = 2;
        private final HttpURLConnection conn;
        private final long timeoutNanos;
        private final ScheduledExecutorService timer;
        /** Done and cut each end the deadline, and only one of them can: a cut that has already started when
         *  the answer arrives doesn't then disconnect it */
        private final AtomicInteger state = new AtomicInteger(ACTIVE);
        private volatile long lastProgress = System.nanoTime();
        /** The request's one scheduled check: checkIn and done take turns with it, so one re-armed as the
         *  request finishes is cancelled with it */
        private ScheduledFuture<?> scheduled;

        Deadline(HttpURLConnection conn, int timeoutMillis) {
            this(conn, timeoutMillis, DEADLINES);
        }

        Deadline(HttpURLConnection conn, int timeoutMillis, ScheduledExecutorService timer) {
            this.conn = conn;
            this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            this.timer = timer;
            if (timeoutMillis > 0)
                checkIn(timeoutNanos);
        }

        /** The request has moved: its whole timeout runs again from now */
        void progress() {
            lastProgress = System.nanoTime();
        }

        /** Cuts a request that hasn't moved for its whole timeout, or else looks again when it would have */
        private void check() {
            long left = lastProgress + timeoutNanos - System.nanoTime();
            if (left > 0)
                checkIn(left);
            else if (state.compareAndSet(ACTIVE, CUT))
                conn.disconnect();
        }

        private synchronized void checkIn(long nanos) {
            if (state.get() == ACTIVE)
                scheduled = timer.schedule(this::check, nanos, TimeUnit.NANOSECONDS);
        }

        boolean passed() {
            return state.get() == CUT;
        }

        void done() {
            state.compareAndSet(ACTIVE, DONE);
            synchronized (this) {
                if (scheduled != null)
                    scheduled.cancel(false);
            }
        }
    }

    /** How much of a body is sent between one sign of progress and the next */
    private static final int PIECE = 64 * 1024;

    /** Sends a body, marking progress with each piece the connection takes: one that
     *  stops is cut at the timeout, one that is only slow, as on a mobile uplink that several
     *  blocks share, is not. A buffered body is written all at once while the response is
     *  awaited, with no progress to see, so one bigger than a piece is streamed. */
    private static void send(HttpURLConnection conn, byte[] body, Deadline deadline) throws IOException {
        if (body.length > PIECE)
            conn.setFixedLengthStreamingMode(body.length);
        try (OutputStream out = conn.getOutputStream()) {
            for (int sent = 0; sent < body.length; sent += PIECE) {
                out.write(body, sent, Math.min(PIECE, body.length - sent));
                deadline.progress();
            }
        }
    }

    /** Ends a request however it went: its deadline leaves the queue, and its connection is
     *  closed, which one the deadline has already cut may refuse. */
    private static void finish(Deadline deadline, HttpURLConnection conn) {
        if (deadline != null)
            deadline.done();
        if (conn != null)
            try {
                conn.disconnect();
            } catch (RuntimeException disconnectedAtItsDeadline) {
            }
    }

    /** Deadlines still scheduled: a finished request leaves none behind */
    static int deadlinesPending() {
        return DEADLINES.getQueue().size();
    }

    private final URL dht;
    private final boolean useGet;
    private final Optional<String> basicAuth;

    public AndroidPoster(URL dht, boolean isPublicServer, Optional<String> basicAuth, Optional<String> userAgent) {
        this.dht = dht;
        this.useGet = isPublicServer;
        this.basicAuth = basicAuth;
    }

    public AndroidPoster(URL dht, boolean isPublicServer) {
        this(dht, isPublicServer, Optional.empty(), Optional.empty());
    }

    /** Whether a server may be sent GETs. One on this device, the local network or a VPN is usually a private one,
     *  which only accepts POSTs, over https too. This uses the same rule as the plain http check, which looks nothing
     *  up, so it doesn't hold up the first page. */
    static boolean isPublicServer(URL server) {
        return ! Main.allowsPlainHttp(server.getHost());
    }

    public URL buildURL(String method) throws IOException {
        URL url;
        try {
            url = new URL(dht, method);
        } catch (MalformedURLException mexican) {
            throw new IOException(mexican);
        }
        // The platform can't name address ranges, so it permits cleartext and this keeps plain http to a server on
        // this device, the local network or a VPN, by the rule a server url is saved by. Nothing is looked up.
        if ("http".equalsIgnoreCase(url.getProtocol()) && ! Main.allowsPlainHttp(url.getHost()))
            throw new IOException("Plain http is only for a server on this device, the local network or a VPN, by its IP address or VPN name: use that, or https, for " + url.getHost());
        return url;
    }

    private HttpURLConnection open(String url) throws IOException {
        URL target = buildURL(url);
        HttpURLConnection conn = (HttpURLConnection) target.openConnection();
        // a redirect would take plain http past that check
        if ("http".equalsIgnoreCase(target.getProtocol()))
            conn.setInstanceFollowRedirects(false);
        return conn;
    }

    /** A redirect left unfollowed is a failure, not an empty answer. */
    private static void refuseRedirect(HttpURLConnection conn) throws IOException {
        if (conn.getResponseCode() / 100 == 3)
            throw new IOException("Redirect not followed");
    }

    @Override
    public CompletableFuture<byte[]> postUnzip(String url, byte[] payload, int timeoutMillis) {
        return post(url, payload, true, timeoutMillis);
    }

    @Override
    public CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, int timeoutMillis) {
        return post(url, payload, unzip, Collections.emptyMap(), timeoutMillis);
    }

    /** The failure with its status code in the message, which a 404 otherwise loses:
     *  HttpURLConnection reports one as a FileNotFoundException naming only the url, and
     *  Exceptions.isUnimplemented reads that message to decide whether to fall back to the
     *  older call. The status goes in the message rather than into a wrapper around the
     *  original, because what reads one of these reports the cause whenever there is one.
     */
    private static IOException withStatus(HttpURLConnection conn, String url, IOException failure) {
        try {
            int status = conn.getResponseCode();
            if (status <= 0)
                return failure;
            String reason = conn.getResponseMessage();
            return new IOException("HTTP " + status
                    + (reason == null || reason.isEmpty() ? "" : ": " + reason)
                    + " retrieving " + url);
        } catch (IOException noStatus) {
            return failure;
        }
    }

    /** What a failed request reports: a timeout if its socket timed out or its deadline cut it, after which the
     *  connection fails whatever it was doing in whatever way it does; a RuntimeException, or a failure before
     *  there was a connection, as it is; anything else as the request reads the server's answer. */
    private static Throwable failure(Exception e, Deadline deadline, HttpURLConnection conn, String url,
                                     BiFunction<HttpURLConnection, IOException, Throwable> answer) {
        if (e instanceof SocketTimeoutException || deadline != null && deadline.passed())
            return new SocketTimeoutException("Socket timeout on: " + url);
        if (! (e instanceof IOException) || conn == null)
            return e;
        return answer.apply(conn, (IOException) e);
    }

    /** The server's reason for refusing a request, read as JavaPoster.handleError reads it: it arrives URL encoded,
     *  a commit that lost a race is a PointerCasException, which the write path merges and commits again, and a full
     *  queue is a RateLimitException. */
    private static RuntimeException refusal(String trailer) {
        String reason = decoded(trailer);
        if (reason.startsWith("PointerCAS:"))
            return PointerCasException.fromString(reason);
        if (reason.contains("Queue full"))
            return new RateLimitException();
        return new RuntimeException(reason);
    }

    private static String decoded(String trailer) {
        try {
            return URLDecoder.decode(trailer, "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            return trailer;
        }
    }

    /** The answer a server that is overloaded gives, as JavaPoster reads it: a 429 as tooManyRequests says, and a
     *  502, 503 or 504 as a RateLimitException, which RetryStorage retries; null for any other answer. */
    private static RuntimeException overloaded(HttpURLConnection conn) {
        int status;
        try {
            status = conn.getResponseCode();
        } catch (IOException noStatus) {
            return null;
        }
        if (status == 429)
            return tooManyRequests(conn);
        if (status == 502 || status == 503 || status == 504)
            return new RateLimitException();
        return null;
    }

    /** A 429, read as JavaPoster.tooManyRequests reads one: a per user or server wide limit, named in a trailer
     *  starting "Rate Limit", will not clear by retrying soon; any other is a short wait that RetryStorage retries. */
    private static RuntimeException tooManyRequests(HttpURLConnection conn) {
        String trailer = conn.getHeaderField("Trailer");
        String msg = trailer == null ? "Too Many Requests" : decoded(trailer);
        return msg.startsWith("Rate Limit") ?
                new MajorRateLimitException(msg) :
                new TooManyRequestsException(msg);
    }

    private CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, Map<String, String> headers, int timeoutMillis) {
        return async(() -> postSync(url, payload, unzip, headers, timeoutMillis));
    }

    private CompletableFuture<byte[]> postSync(String url, byte[] payload, boolean unzip, Map<String, String> headers, int timeoutMillis) {
        HttpURLConnection conn = null;
        Deadline deadline = null;
        CompletableFuture<byte[]> res = new CompletableFuture<>();
        try
        {
            conn = open(url);
            if (timeoutMillis >= 0)
                conn.setReadTimeout(timeoutMillis);
            conn.setConnectTimeout(1_000);
            deadline = new Deadline(conn, timeoutMillis);
            conn.setDoInput(true);
            conn.setDoOutput(true);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            if (basicAuth.isPresent())
                conn.setRequestProperty("Authorization", basicAuth.get());
            send(conn, payload, deadline);
            refuseRedirect(conn);

            String contentEncoding = conn.getContentEncoding();
            deadline.done(); // the headers are in: the body is read under the read timeout
            boolean isGzipped = "gzip".equals(contentEncoding);
            byte[] resp;
            try (DataInputStream din = new DataInputStream(isGzipped && unzip ? new GZIPInputStream(conn.getInputStream()) : conn.getInputStream())) {
                resp = Serialize.readFully(din);
            }
            res.complete(resp);
        } catch (IOException | RuntimeException e) {
            res.completeExceptionally(failure(e, deadline, conn, url, (answered, io) -> {
                RuntimeException overloaded = overloaded(answered);
                if (overloaded != null)
                    return overloaded;
                String trailer = answered.getHeaderField("Trailer");
                if (trailer != null)
                    System.err.println("Trailer:" + trailer);
                else
                    System.err.println(io.getMessage() + " retrieving " + url);
                return trailer == null ? withStatus(answered, url, io) : refusal(trailer);
            }));
        } finally {
            finish(deadline, conn);
        }
        return res;
    }

    @Override
    public CompletableFuture<byte[]> put(String url, byte[] body, Map<String, String> headers) {
        return put(url, body, headers, 60_000);
    }

    @Override
    public CompletableFuture<byte[]> put(String url, byte[] body, Map<String, String> headers, int timeoutMillis) {
        return async(() -> putSync(url, body, headers, timeoutMillis));
    }

    /** Runs a blocking request on the request pool. */
    private static CompletableFuture<byte[]> async(Supplier<CompletableFuture<byte[]>> request) {
        CompletableFuture<byte[]> res = new CompletableFuture<>();
        REQUESTS.execute(() -> {
            try {
                request.get().whenComplete((r, t) -> {
                    if (t != null)
                        res.completeExceptionally(t);
                    else
                        res.complete(r);
                });
            } catch (Throwable t) {
                res.completeExceptionally(t);
            }
        });
        return res;
    }

    private CompletableFuture<byte[]> putSync(String url, byte[] body, Map<String, String> headers, int timeoutMillis) {
        HttpURLConnection conn = null;
        Deadline deadline = null;
        try {
            conn = open(url);
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(10_000);
            if (timeoutMillis >= 0)
                conn.setReadTimeout(timeoutMillis);
            deadline = new Deadline(conn, timeoutMillis);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            if (basicAuth.isPresent())
                conn.setRequestProperty("Authorization", basicAuth.get());
            conn.setDoOutput(true);
            send(conn, body, deadline);
            refuseRedirect(conn);

            InputStream in = conn.getInputStream();
            deadline.done(); // the headers are in: the body is read under the read timeout
            try (in) {
                return Futures.of(Serialize.readFully(in));
            }
        } catch (IOException | RuntimeException e) {
            return Futures.errored(failure(e, deadline, conn, url, (answered, io) -> {
                IOException status = null;
                try (InputStream err = answered.getErrorStream()) {
                    status = new IOException("HTTP " + answered.getResponseCode() + ": " + answered.getResponseMessage());
                } catch (IOException f) {
                    if (status == null) // not when only closing the error stream failed
                        return f;
                }
                return status;
            }));
        } finally {
            finish(deadline, conn);
        }
    }

    @Override
    public CompletableFuture<byte[]> get(String url) {
        return get(url, Collections.emptyMap());
    }

    @Override
    public CompletableFuture<byte[]> get(String url, Map<String, String> headers) {
        if (useGet) {
            return publicGet(url, headers);
        } else {
            // This changes to a POST with an empty body
            // The reason for this is browsers allow any website to do a get request to localhost
            // but they block POST requests. So this prevents random websites from calling APIs on localhost
            return postUnzip(url, new byte[0]);
        }
    }

    private CompletableFuture<byte[]> publicGet(String url, Map<String, String> headers) {
        return CompletableFuture.supplyAsync(() -> {
            HttpURLConnection conn = null;
            Deadline deadline = null;
            try {
                conn = open(url);
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(15000);
                // up to the response headers, as JavaPoster bounds a get
                deadline = new Deadline(conn, 60_000);
                conn.setDoInput(true);
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
                if (basicAuth.isPresent())
                    conn.setRequestProperty("Authorization", basicAuth.get());
                refuseRedirect(conn);

                String contentEncoding = conn.getContentEncoding();
                deadline.done(); // the headers are in: the body is read under the read timeout
                boolean isGzipped = "gzip".equals(contentEncoding);
                try (DataInputStream din = new DataInputStream(isGzipped ? new GZIPInputStream(conn.getInputStream()) : conn.getInputStream())) {
                    return Serialize.readFully(din);
                }
            } catch (IOException | RuntimeException e) {
                Throwable failure = failure(e, deadline, conn, url, (answered, io) -> {
                    RuntimeException overloaded = overloaded(answered);
                    if (overloaded != null)
                        return overloaded;
                    String trailer = answered.getHeaderField("Trailer");
                    if (trailer != null)
                        try {
                            return new IllegalStateException(URLDecoder.decode(trailer, "UTF-8"));
                        } catch (UnsupportedEncodingException f) {}
                    return new RuntimeException(withStatus(answered, url, io));
                });
                if (failure instanceof SocketTimeoutException) // with the socket's own as the cause, if it was that
                    throw new RuntimeException("Timeout retrieving: " + url, e instanceof SocketTimeoutException ? e : failure);
                throw failure instanceof RuntimeException ? (RuntimeException) failure : new RuntimeException(failure);
            } finally {
                finish(deadline, conn);
            }
        }, REQUESTS);
    }

    @Override
    public String toString() {
        return dht.toString();
    }
}
