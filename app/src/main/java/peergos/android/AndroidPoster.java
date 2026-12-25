package peergos.android;

import org.peergos.util.Futures;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UnsupportedEncodingException;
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
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import peergos.server.Main;
import peergos.shared.storage.MajorRateLimitException;
import peergos.shared.storage.PointerCasException;
import peergos.shared.storage.RateLimitException;
import peergos.shared.storage.StorageQuotaExceededException;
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

    /** Our own client rather than HttpURLConnection, whose pool keeps 5 idle connections, fixed when the zygote
     *  starts: of the 24 writes to S3 in flight most would open a new connection, with its TLS handshake and slow
     *  start, each time. */
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectionPool(new ConnectionPool(64, 5, TimeUnit.MINUTES))
            .followSslRedirects(false)
            .build();

    /** Cuts a request off at its timeout. The client bounds a connect and each read, but not a body it is sending:
     *  a PUT of a block to a peer that stops taking bytes sits in write for as long as TCP keeps retrying.
     *  JavaPoster's timeout covers the request up to the response headers, and so does this one, except that it
     *  starts again with each piece of the body sent, so a slow upload that keeps going is not cut short; the
     *  response body is read under the read timeout, as there, for a slow download. */
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "AndroidPoster-deadline");
        t.setDaemon(true);
        return t;
    });

    static {
        // a deadline a finished request cancels leaves the queue at once, not when it would have fired, or it
        // keeps the connection, and the body it buffered, for that long
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    /** A timeout of 0 or less is none. */
    static final class Deadline {
        private static final int ACTIVE = 0, DONE = 1, CUT = 2;
        private final Runnable cut;
        private final long timeoutNanos;
        private final ScheduledExecutorService timer;
        /** Done and cut each end the deadline, and only one of them can: a cut that has already started when
         *  the answer arrives doesn't then cut it */
        private final AtomicInteger state = new AtomicInteger(ACTIVE);
        private volatile long lastProgress = System.nanoTime();
        /** The request's one scheduled check: checkIn and done take turns with it, so one re-armed as the
         *  request finishes is cancelled with it */
        private ScheduledFuture<?> scheduled;

        Deadline(Runnable cut, int timeoutMillis) {
            this(cut, timeoutMillis, DEADLINES);
        }

        Deadline(Runnable cut, int timeoutMillis, ScheduledExecutorService timer) {
            this.cut = cut;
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
                cut.run();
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

    /** A body sent a piece at a time, marking progress with each piece the connection takes: one that stops is cut
     *  at the timeout, one that is only slow, as on a mobile uplink that several blocks share, is not. */
    private static RequestBody body(byte[] body, Runnable progress) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return null;
            }

            @Override
            public long contentLength() {
                return body.length;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                for (int sent = 0; sent < body.length; sent += PIECE) {
                    sink.write(body, sent, Math.min(PIECE, body.length - sent));
                    sink.flush();
                    progress.run();
                }
            }
        };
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

    /** A request as the client sends it: from https a redirect may be followed, but not to plain http, and over
     *  plain http none is, as one would take the request past the check above. */
    private Call call(URL target, Request.Builder request, int connectMillis, int readMillis) {
        boolean plain = "http".equalsIgnoreCase(target.getProtocol());
        basicAuth.ifPresent(auth -> request.header("Authorization", auth));
        OkHttpClient client = CLIENT.newBuilder()
                .followRedirects(! plain)
                .connectTimeout(connectMillis, TimeUnit.MILLISECONDS)
                .readTimeout(Math.max(0, readMillis), TimeUnit.MILLISECONDS)
                // the deadline bounds a body we send, for as long as it keeps moving
                .writeTimeout(0, TimeUnit.MILLISECONDS)
                .build();
        return client.newCall(request.url(target).build());
    }

    private static void addHeaders(Request.Builder request, Map<String, String> headers) {
        for (Map.Entry<String, String> e : headers.entrySet())
            // the client sets these itself, from the url and the body
            if (! e.getKey().equalsIgnoreCase("Host") && ! e.getKey().equalsIgnoreCase("Content-Length"))
                request.header(e.getKey(), e.getValue());
    }

    /** The response's body, unzipped if asked and it came zipped */
    private static byte[] body(Response response, boolean unzip) throws IOException {
        byte[] raw = response.body().bytes();
        if (! unzip || ! "gzip".equals(response.header("Content-Encoding")))
            return raw;
        try (DataInputStream din = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(raw)))) {
            return Serialize.readFully(din);
        }
    }

    private static boolean answered(Response response) {
        return response.code() / 100 == 2;
    }

    @Override
    public CompletableFuture<byte[]> postUnzip(String url, byte[] payload, int timeoutMillis) {
        return post(url, payload, true, timeoutMillis);
    }

    @Override
    public CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, int timeoutMillis) {
        return post(url, payload, unzip, Collections.emptyMap(), timeoutMillis);
    }

    /** The failure with its status code in the message, which Exceptions.isUnimplemented reads to decide whether to
     *  fall back to an older call. A redirect we didn't follow is one of these, not an empty answer. */
    private static IOException withStatus(Response response, String url) {
        String reason = response.message();
        return new IOException("HTTP " + response.code()
                + (reason == null || reason.isEmpty() ? "" : ": " + reason)
                + " retrieving " + url);
    }

    /** What a failed request reports: a timeout if its socket timed out or its deadline cut it, after which the
     *  call fails whatever it was doing in whatever way it does; anything else as it is. */
    private static Throwable failure(Exception e, Deadline deadline, String url) {
        if (e instanceof InterruptedIOException || deadline != null && deadline.passed())
            return new SocketTimeoutException("Socket timeout on: " + url);
        return e;
    }

    /** The server's reason for refusing a request, read as JavaPoster.handleError reads it: it arrives URL encoded,
     *  a commit that lost a race is a PointerCasException, which the write path merges and commits again, a full
     *  account or shared folder is a StorageQuotaExceededException, which isn't tried again, and a full queue is a
     *  RateLimitException. */
    private static RuntimeException refusal(String trailer) {
        String reason = decoded(trailer);
        if (reason.startsWith("PointerCAS:"))
            return PointerCasException.fromString(reason);
        if (reason.contains("Storage quota reached"))
            return new StorageQuotaExceededException(reason);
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
    private static RuntimeException overloaded(Response response) {
        int status = response.code();
        if (status == 429)
            return tooManyRequests(response);
        if (status == 502 || status == 503 || status == 504)
            return new RateLimitException();
        return null;
    }

    /** A 429, read as JavaPoster.tooManyRequests reads one: a per user or server wide limit, named in a trailer
     *  starting "Rate Limit", will not clear by retrying soon; any other is a short wait that RetryStorage retries. */
    private static RuntimeException tooManyRequests(Response response) {
        String trailer = response.header("Trailer");
        String msg = trailer == null ? "Too Many Requests" : decoded(trailer);
        return msg.startsWith("Rate Limit") ?
                new MajorRateLimitException(msg) :
                new TooManyRequestsException(msg);
    }

    private CompletableFuture<byte[]> post(String url, byte[] payload, boolean unzip, Map<String, String> headers, int timeoutMillis) {
        return async(() -> postSync(url, payload, unzip, headers, timeoutMillis));
    }

    private CompletableFuture<byte[]> postSync(String url, byte[] payload, boolean unzip, Map<String, String> headers, int timeoutMillis) {
        Deadline[] deadline = new Deadline[1];
        try {
            URL target = buildURL(url);
            Request.Builder request = new Request.Builder().post(body(payload, () -> deadline[0].progress()));
            addHeaders(request, headers);
            Call call = call(target, request, 1_000, timeoutMillis);
            deadline[0] = new Deadline(call::cancel, timeoutMillis);
            try (Response response = call.execute()) {
                deadline[0].done(); // the headers are in: the body is read under the read timeout
                if (answered(response))
                    return Futures.of(body(response, unzip));
                RuntimeException overloaded = overloaded(response);
                if (overloaded != null)
                    return Futures.errored(overloaded);
                String trailer = response.header("Trailer");
                if (trailer != null)
                    System.err.println("Trailer:" + trailer);
                else
                    System.err.println("HTTP " + response.code() + " retrieving " + url);
                return Futures.errored(trailer == null ? withStatus(response, url) : refusal(trailer));
            }
        } catch (IOException | RuntimeException e) {
            return Futures.errored(failure(e, deadline[0], url));
        } finally {
            if (deadline[0] != null)
                deadline[0].done();
        }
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
        Deadline[] deadline = new Deadline[1];
        try {
            URL target = buildURL(url);
            Request.Builder request = new Request.Builder().put(body(body, () -> deadline[0].progress()));
            addHeaders(request, headers);
            Call call = call(target, request, 10_000, timeoutMillis);
            deadline[0] = new Deadline(call::cancel, timeoutMillis);
            try (Response response = call.execute()) {
                deadline[0].done(); // the headers are in: the body is read under the read timeout
                if (answered(response))
                    return Futures.of(response.body().bytes());
                return Futures.errored(new IOException("HTTP " + response.code() + ": " + response.message()));
            }
        } catch (IOException | RuntimeException e) {
            return Futures.errored(failure(e, deadline[0], url));
        } finally {
            if (deadline[0] != null)
                deadline[0].done();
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
            Deadline deadline = null;
            try {
                URL target = buildURL(url);
                Request.Builder request = new Request.Builder().get();
                addHeaders(request, headers);
                Call call = call(target, request, 10_000, 15_000);
                // up to the response headers, as JavaPoster bounds a get
                deadline = new Deadline(call::cancel, 60_000);
                try (Response response = call.execute()) {
                    deadline.done(); // the headers are in: the body is read under the read timeout
                    if (answered(response))
                        return body(response, true);
                    RuntimeException overloaded = overloaded(response);
                    if (overloaded != null)
                        throw overloaded;
                    String trailer = response.header("Trailer");
                    if (trailer != null)
                        throw new IllegalStateException(decoded(trailer));
                    throw new RuntimeException(withStatus(response, url));
                }
            } catch (IOException | RuntimeException e) {
                Throwable failure = failure(e, deadline, url);
                if (failure instanceof SocketTimeoutException) // with the socket's own as the cause, if it was that
                    throw new RuntimeException("Timeout retrieving: " + url, e instanceof SocketTimeoutException ? e : failure);
                throw failure instanceof RuntimeException ? (RuntimeException) failure : new RuntimeException(failure);
            } finally {
                if (deadline != null)
                    deadline.done();
            }
        }, REQUESTS);
    }

    @Override
    public String toString() {
        return dht.toString();
    }
}
