package play.server;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import io.netty.handler.codec.http.cookie.ServerCookieEncoder;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.buffer.ByteBufUtil;
import io.netty.util.AttributeKey;
import io.netty.handler.stream.ChunkedInput;
import io.netty.handler.stream.ChunkedStream;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.util.ReferenceCountUtil;
import play.Invoker;
import play.Invoker.InvocationContext;
import play.Logger;
import play.Play;
import play.data.binding.CachedBoundActionMethodArgs;
import play.data.validation.Validation;
import play.exceptions.PlayException;
import play.exceptions.UnexpectedException;
import play.i18n.Messages;
import play.libs.F.Promise;
import play.libs.MimeTypes;
import play.mvc.*;
import play.mvc.Http.Request;
import play.mvc.Http.Response;
import play.mvc.results.NotFound;
import play.mvc.results.RenderStatic;
import play.templates.JavaExtensions;
import play.templates.TemplateLoader;
import play.utils.HTTP;
import play.utils.Utils;
import play.vfs.VirtualFile;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.stream.Stream;


import static io.netty.buffer.Unpooled.wrappedBuffer;
import static io.netty.handler.codec.http.HttpHeaderNames.*;

public class PlayHandler extends ChannelInboundHandlerAdapter {
    
    
    private static final String X_HTTP_METHOD_OVERRIDE = "X-HTTP-Method-Override";

    /**
     * If true (the default), Play will send the HTTP header "Server: Play!
     * Framework; ....". This could be a security problem (old versions having
     * publicly known security bugs), so you can disable the header in
     * application.conf: <code>http.exposePlayServer = false</code>
     */
    private static final String signature = "Play! Framework;" + Play.version + ";" + Play.mode.name().toLowerCase();
    private static final boolean exposePlayServer;

    /**
     * The Pipeline is given for a PlayHandler.
     * <p>
     * Audit M29: ConcurrentHashMap not HashMap. The map is written from the IO
     * thread during initChannel and read from worker threads (writeChunk /
     * closeChunked invoked from controller code on the Invoker pool). Plain
     * HashMap concurrent put/get is a JMM data race — bucket-array corruption
     * possible. Reads/writes here are infrequent so the cost of CHM is negligible.
     */
    public final Map<String, ChannelHandler> pipelines = new ConcurrentHashMap<>();

    /**
     * Define allowed methods that will be handled when defined in X-HTTP-Method-Override
     * You can define allowed method in
     * application.conf: <code>http.allowed.method.override=POST,PUT</code>
     */
    private static final Set<String> allowedHttpMethodOverride;

    static {
        exposePlayServer = !"false".equals(Play.configuration.getProperty("http.exposePlayServer"));
        // Entries are trimmed so `http.allowed.method.override=PUT, DELETE` opts DELETE in rather
        // than silently registering " DELETE" and failing closed. Router applies the same parse to
        // the query-string form of this feature (PF-170).
        allowedHttpMethodOverride = Stream.of(Play.configuration.getProperty("http.allowed.method.override", "").split(",")).map(String::trim).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * PF-57 + flag-removal: build the {@code Alt-Svc} value if h3 is actually serving on
     * this JVM. The advertisement is gated on {@link play.server.Server#http3BoundOnHttpsPort}
     * — set by Server.java only after a successful UDP bind — so we never advertise h3 on a
     * platform where the native-quic library is missing or the UDP bind failed. The h3
     * endpoint is always on the same port as HTTPS (TCP and UDP have separate port spaces);
     * {@code ma=86400} is the cache lifetime in seconds (clients remember the endpoint for
     * 24h and try QUIC for subsequent requests). Computed per-response rather than cached
     * at class load because PlayHandler may load before {@link play.server.Server#start}
     * finishes its UDP bind.
     */
    private static String currentAltSvcHeaderValue() {
        if (!play.server.Server.http3BoundOnHttpsPort) {
            return null;
        }
        return "h3=\":" + play.server.Server.httpsPort + "\"; ma=86400";
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, Object msg) throws Exception {
        if (Logger.isTraceEnabled()) {
            Logger.trace("channelRead: begin");
        }

        try {
            // Http request (HttpObjectAggregator yields FullHttpRequest)
            if (msg instanceof FullHttpRequest nettyRequest) {

                // Websocket upgrade — stubbed in Stage A (PF-31). Restored in PF-33.
                CharSequence upgrade = nettyRequest.headers().get(HttpHeaderNames.UPGRADE);
                if (upgrade != null && HttpHeaderValues.WEBSOCKET.contentEqualsIgnoreCase(upgrade)) {
                    websocketHandshake(ctx, nettyRequest);
                    return;
                }

                // Plain old HttpRequest
                Request request = null;
                Response response = null;
                boolean handedOffToInvoker = false;
                try {
                    // PF-60 step 1: install a placeholder so any code path that touches
                    // Request.current() before parsing completes (cookie decode, response
                    // initialisation) sees a non-null sentinel rather than NPE'ing. We replace
                    // it with the parsed Request below.
                    Http.Request.current.set(new Http.Request());

                    response = new Response();
                    Http.Response.current.set(response);

                    request = parseRequest(ctx, nettyRequest);

                    // PF-60 step 2: point the IO-thread Request.current at the parsed request
                    // before invoking plugins. The previous code left it pointing at the blank
                    // placeholder, so plugins that called Http.Request.current() from inside
                    // rawInvocation got an empty Request — the wrong cookies, headers, body,
                    // params. NettyInvocation re-installs both on the worker thread later via
                    // its own init(), so the same correctness applies on both threads.
                    Http.Request.current.set(request);

                    request.args.put("acceptedAtNanos", System.nanoTime());

                    response.out = new ByteArrayOutputStream();
                    response.direct = null;
                    final Request reqRef = request;
                    final Response respRef = response;
                    response.onWriteChunk(result -> writeChunk(reqRef, respRef, ctx, nettyRequest, result));

                    boolean raw = Play.pluginCollection.rawInvocation(request, response);
                    if (raw) {
                        try {
                            copyResponse(ctx, request, response, nettyRequest);
                        } finally {
                            // PF-45: the raw plugin path bypasses NettyInvocation, so its spool
                            // cleanup never runs. Delete the temp file here so a plugin that hands
                            // back a response without invoking the controller doesn't leak under
                            // load (one temp file per upload that hits the spool threshold).
                            cleanupSpooledBody(request);
                        }
                    } else {
                        Invoker.invoke(new NettyInvocation(request, response, ctx, nettyRequest));
                        handedOffToInvoker = true;
                    }

                } catch (Exception ex) {
                    Logger.warn(ex, "Exception on request. serving 500 back");
                    serve500(ex, ctx, nettyRequest);
                } finally {
                    // PF-61: the IO thread set Request/Response thread-locals; the worker thread
                    // that the Invoker handed off to has its own init()/_finally cycle for those
                    // (see NettyInvocation._finally below), but the IO thread keeps its values
                    // pointing at this request until the next message overwrites them. Clearing
                    // here releases references so a long-idle keep-alive connection doesn't pin
                    // the previous Request/Response/parsed body in memory. We must NOT clear
                    // before the Invoker has had a chance to re-install the locals on the worker
                    // thread — but Invoker.invoke() copies the InvocationContext synchronously
                    // before scheduling, so by the time control returns here the worker side is
                    // safely set up.
                    Http.Request.current.remove();
                    Http.Response.current.remove();
                    if (!handedOffToInvoker) {
                        // Raw / error paths only: the worker thread never ran, so no other
                        // ThreadLocals were set; nothing else to clean.
                    }
                }
                return;
            }

            // Websocket frame — dispatch to the per-channel Inbound established at handshake.
            if (msg instanceof WebSocketFrame frame) {
                websocketFrameReceived(ctx, frame);
                return;
            }
        } finally {
            // Release any refcounted message we don't propagate further.
            ReferenceCountUtil.release(msg);
            if (Logger.isTraceEnabled()) {
                Logger.trace("channelRead: end");
            }
        }
    }

    // PF-43: a concurrent cache so the IO-thread get (line ~195) and the worker-thread put on the
    // RenderStatic catch path don't race on the underlying map. PF-126: bounded with Caffeine so an
    // unauthenticated client can't grow it without limit. Router.routeOnlyStatic throws RenderStatic
    // for any path under a staticDir prefix regardless of file existence, and the key includes the
    // client-controlled Host header (request.domain), so an unbounded map was a PROD heap-growth DoS.
    // maximumSize evicts least-recently-used entries (W-TinyLFU); getIfPresent returns null on miss,
    // matching the old Map.get semantics.
    private static final Cache<String, RenderStatic> staticPathsCache =
            Caffeine.newBuilder().maximumSize(10_000).build();

    public class NettyInvocation extends Invoker.Invocation {

        private final ChannelHandlerContext ctx;
        private final Request request;
        private final Response response;
        private final HttpRequest nettyRequest;

        // PF-46: when a controller throws Suspend, super.run() reschedules this Invocation for a
        // later run() and returns normally. Without this flag the run() finally block would delete
        // the spooled body before the resumed run() needs it, leaving the controller's second
        // execute() to read from a closed-and-deleted temp file. Set in suspend(); reset at the
        // start of every run() so re-entry is safe.
        private volatile boolean suspended;

        public NettyInvocation(Request request, Response response, ChannelHandlerContext ctx, HttpRequest nettyRequest) {
            this.ctx = ctx;
            this.request = request;
            this.response = response;
            this.nettyRequest = nettyRequest;
        }

        @Override
        public void suspend(Invoker.Suspend suspendRequest) {
            suspended = true;
            super.suspend(suspendRequest);
        }

        @Override
        public boolean init() {
            Thread.currentThread().setContextClassLoader(Play.classloader);
            if (Logger.isTraceEnabled()) {
                Logger.trace("init: begin");
            }

            Request.current.set(request);
            Response.current.set(response);

            Scope.Params.current.set(request.params);
            Scope.RenderArgs.current.remove();
            Scope.RouteArgs.current.remove();
            Scope.Session.current.remove();
            Scope.Flash.current.remove();
            CachedBoundActionMethodArgs.init();

            try {
                if (Play.mode == Play.Mode.DEV && Play.invocationDetectsChanges()) {
                    Router.detectChanges(Play.ctxPath);
                }
                if (Play.mode == Play.Mode.PROD) {
                    RenderStatic rs = staticPathsCache.getIfPresent(request.domain + " " + request.method + " " + request.path);
                    if (rs != null) {
                        serveStatic(rs, ctx, request, response, nettyRequest);
                        if (Logger.isTraceEnabled()) {
                            Logger.trace("init: end false");
                        }
                        return false;
                    }
                }
                Router.routeOnlyStatic(request);
                super.init();
            } catch (NotFound nf) {
                serve404(nf, ctx, request, nettyRequest);
                if (Logger.isTraceEnabled()) {
                    Logger.trace("init: end false");
                }
                return false;
            } catch (RenderStatic rs) {
                if (Play.mode == Play.Mode.PROD) {
                    staticPathsCache.put(request.domain + " " + request.method + " " + request.path, rs);
                }
                serveStatic(rs, ctx, request, response, nettyRequest);
                if (Logger.isTraceEnabled()) {
                    Logger.trace("init: end false");
                }
                return false;
            }

            if (Logger.isTraceEnabled()) {
                Logger.trace("init: end true");
            }
            return true;
        }

        @Override
        public InvocationContext getInvocationContext() {
            ActionInvoker.resolve(request);
            return new InvocationContext(Http.invocationType, ActionInvoker.actionAnnotations(request.invokedMethod));
        }

        @Override
        public void run() {
            suspended = false;
            try {
                if (Logger.isTraceEnabled()) {
                    Logger.trace("run: begin");
                }
                super.run();
            } catch (Exception e) {
                // Audit M4: by this point super.run()'s finally has called _finally(),
                // which cleared Request.current / Response.current. serve500 used to
                // read those ThreadLocals — now null — and NPE'd internally, downgrading
                // every controller exception to the static "Internal Error" fallback.
                // Pass the Invocation's own captured request/response in directly.
                serve500(e, ctx, nettyRequest, request, response);
            } finally {
                // Close + delete the spooled body temp file (no-op for in-memory bodies).
                // Done in finally so disk leaks can't survive a controller throwing — except when
                // the controller suspended (PF-46): the resumed invocation needs to re-read the
                // body, so cleanup is deferred to the terminal run() that completes or fails.
                if (!suspended) {
                    cleanupSpooledBody(request);
                }
                if (Logger.isTraceEnabled()) {
                    Logger.trace("run: end");
                }
            }
        }

        @Override
        public void _finally() {
            try {
                super._finally();
            } finally {
                // PF-61: clear the worker-thread ThreadLocals init() set above. Without this,
                // a pooled platform thread retains the previous Request/Response (and parsed
                // body) until its next invocation reassigns them — under low traffic the GC root
                // can survive minutes. Skip cleanup on suspend: the resumed run() needs the same
                // request/response to be visible to controller code waiting on the suspend
                // future.
                if (!suspended) {
                    Request.current.remove();
                    Response.current.remove();
                    Scope.Params.current.remove();
                    Scope.RenderArgs.current.remove();
                    Scope.RouteArgs.current.remove();
                    Scope.Session.current.remove();
                    Scope.Flash.current.remove();
                    // ActionInvoker.initActionContext sets these too. Without clearing
                    // them, a pooled platform thread retains the previous request's
                    // bound method args and controller-call stack. VT mode masks this
                    // because each request gets a fresh thread, but platform mode
                    // (Netty's invoker pool) leaks them across requests.
                    play.data.binding.CachedBoundActionMethodArgs.clear();
                    play.classloading.enhancers.ControllersEnhancer.currentAction.remove();
                }
            }
        }

        @Override
        public void execute() throws Exception {
            if (!ctx.channel().isActive()) {
                try {
                    ctx.channel().close();
                } catch (Throwable e) {
                    // Ignore
                }
                return;
            }

            // Check the exceeded size before re rendering so we can render the
            // error if the size is exceeded
            saveExceededSizeError(nettyRequest, request, response);
            ActionInvoker.invoke(request, response);
        }

        @Override
        public void onSuccess() throws Exception {
            super.onSuccess();
            if (response.chunked) {
                closeChunked(request, response, ctx, nettyRequest);
            } else {
                copyResponse(ctx, request, response, nettyRequest);
            }
            if (Logger.isTraceEnabled()) {
                Logger.trace("execute: end");
            }
        }
    }

    void saveExceededSizeError(HttpRequest nettyRequest, Request request, Response response) {

        String warning = nettyRequest.headers().get(HttpHeaderNames.WARNING);
        String length = nettyRequest.headers().get(HttpHeaderNames.CONTENT_LENGTH);
        if (warning != null) {
            if (Logger.isTraceEnabled()) {
                Logger.trace("saveExceededSizeError: begin");
            }

            try {
                StringBuilder error = new StringBuilder();
                error.append("\u0000");
                // Cannot put warning which is
                // play.netty.content.length.exceeded
                // as Key as it will result error when printing error
                error.append("play.netty.maxContentLength");
                error.append(":");
                String size = null;
                try {
                    size = JavaExtensions.formatSize(Long.parseLong(length));
                } catch (Exception e) {
                    size = length + " bytes";
                }
                error.append(Messages.get(warning, size));
                error.append("\u0001");
                error.append(size);
                error.append("\u0000");
                if (request.cookies.get(Scope.COOKIE_PREFIX + "_ERRORS") != null
                        && request.cookies.get(Scope.COOKIE_PREFIX + "_ERRORS").value != null) {
                    error.append(request.cookies.get(Scope.COOKIE_PREFIX + "_ERRORS").value);
                }
                String errorData = URLEncoder.encode(error.toString(), StandardCharsets.UTF_8);
                Http.Cookie c = new Http.Cookie();
                c.value = errorData;
                c.name = Scope.COOKIE_PREFIX + "_ERRORS";
                request.cookies.put(Scope.COOKIE_PREFIX + "_ERRORS", c);
                if (Logger.isTraceEnabled()) {
                    Logger.trace("saveExceededSizeError: end");
                }
            } catch (Exception e) {
                throw new UnexpectedException("Error serialization problem", e);
            }
        }
    }

    /** The Date header of one wall-clock second, as {@link Utils#formatHttpDate} writes it. */
    private record HttpDate(long second, String value) {
    }

    private static volatile HttpDate httpDate = new HttpDate(Long.MIN_VALUE, null);

    /**
     * PF-237: the Date header for now. The header has a resolution of one second, so every
     * response of the same second carries the same text, which is formatted once per second
     * rather than once per response.
     */
    static String httpDateNow() {
        return httpDate(System.currentTimeMillis());
    }

    static String httpDate(long millis) {
        long second = Math.floorDiv(millis, 1000L);
        HttpDate date = httpDate;
        if (date.second() != second) {
            date = new HttpDate(second, Utils.formatHttpDate(new Date(millis)));
            httpDate = date;
        }
        return date.value();
    }

    protected static void addToResponse(Response response, HttpResponse nettyResponse) {
        Map<String, Http.Header> headers = response.headers;
        for (Map.Entry<String, Http.Header> entry : headers.entrySet()) {
            Http.Header hd = entry.getValue();
            for (String value : hd.values) {
                nettyResponse.headers().add(entry.getKey(), value);
            }
        }

        nettyResponse.headers().set(DATE, httpDateNow());

        // PF-57: advertise the HTTP/3 endpoint via Alt-Svc on every TLS-protected response.
        // RFC 7838: a browser that has discovered Alt-Svc remembers the endpoint and uses
        // QUIC for subsequent requests; it ignores Alt-Svc on plain-HTTP responses, so
        // gating on request.secure both matches that semantic and avoids advertising an
        // h3 endpoint to users who connected over plain HTTP. User-set Alt-Svc headers
        // win — the previous loop ran before this set(), so an explicit value in
        // response.headers takes precedence over the framework default.
        String altSvc = currentAltSvcHeaderValue();
        if (altSvc != null && !nettyResponse.headers().contains("Alt-Svc")) {
            Request currentRequest = null;
            try {
                currentRequest = Request.current();
            } catch (Throwable ignored) { /* request thread-local not bound on edge paths */ }
            if (currentRequest != null && currentRequest.secure) {
                nettyResponse.headers().set("Alt-Svc", altSvc);
            }
        }

        Map<String, Http.Cookie> cookies = response.cookies;

        for (Http.Cookie cookie : cookies.values()) {
            DefaultCookie c = new DefaultCookie(cookie.name, cookie.value);
            c.setSecure(cookie.secure);
            c.setPath(cookie.path);
            if (cookie.domain != null) {
                c.setDomain(cookie.domain);
            }
            if (cookie.maxAge != null) {
                c.setMaxAge(cookie.maxAge);
            }
            c.setHttpOnly(cookie.httpOnly);
            // Audit B9: emit SameSite=Lax by default so cross-site navigations don't
            // ship session cookies, blocking the largest class of CSRF attacks.
            // null/empty disables; an unknown value is skipped rather than failing the
            // response. Matched without regard to case, as Scope.applySameSite reads the
            // same value: "none" forced Secure there and was then dropped here.
            if (cookie.sameSite != null) {
                for (io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite sameSite
                        : io.netty.handler.codec.http.cookie.CookieHeaderNames.SameSite.values()) {
                    if (sameSite.name().equalsIgnoreCase(cookie.sameSite)) {
                        c.setSameSite(sameSite);
                    }
                }
            }
            nettyResponse.headers().add(SET_COOKIE, ServerCookieEncoder.STRICT.encode(c));
        }

        if (!response.headers.containsKey(CACHE_CONTROL) && !response.headers.containsKey(EXPIRES)
                && !(response.direct instanceof File)) {
            nettyResponse.headers().set(CACHE_CONTROL, "no-cache");
        }

        // PF-5: apply the configured default security headers (additive — never overrides
        // anything the application or framework already set on the response). Centralizing the
        // call here covers controller results, the static raw branch, and websocket fallthroughs;
        // serve404 / serve500 / serveStatic's file branch each call the policy themselves
        // because they build their netty response without going through addToResponse.
        Request currentRequest = null;
        try {
            currentRequest = Request.current();
        } catch (Throwable ignored) { /* request thread-local not bound on edge paths */ }
        SecurityHeadersPolicy.current().applyTo(nettyResponse.headers(),
                currentRequest != null && Boolean.TRUE.equals(currentRequest.secure));
    }

    protected static void writeResponse(ChannelHandlerContext ctx, Response response, HttpResponse nettyResponse,
            HttpRequest nettyRequest) {
        if (Logger.isTraceEnabled()) {
            Logger.trace("writeResponse: begin");
        }

        byte[] content = null;

        boolean keepAlive = isKeepAlive(nettyRequest);
        if (nettyRequest.method().equals(HttpMethod.HEAD)) {
            content = new byte[0];
        } else {
            content = response.out.toByteArray();
        }

        // Build a FullHttpResponse carrying both headers and body (Netty 4: HttpResponse alone has no content).
        // PF-237: it takes the headers built for nettyResponse, which nothing uses after this, rather
        // than a copy of them, which validated every name a second time.
        FullHttpResponse fullResponse = new DefaultFullHttpResponse(nettyResponse.protocolVersion(),
                nettyResponse.status(), Unpooled.wrappedBuffer(content), nettyResponse.headers(),
                DefaultHttpHeadersFactory.trailersFactory().newHeaders());

        if (!fullResponse.status().equals(HttpResponseStatus.NOT_MODIFIED)) {
            if (Logger.isTraceEnabled()) {
                Logger.trace("writeResponse: content length [" + response.out.size() + "]");
            }
            setContentLength(fullResponse, response.out.size());
        }

        if (!keepAlive) {
            closesAfter(fullResponse);
        }
        ChannelFuture f = null;
        if (ctx.channel().isOpen()) {
            f = ctx.channel().writeAndFlush(fullResponse);
        } else {
            Logger.debug("Try to write on a closed channel[keepAlive:%s]: Remote host may have closed the connection",
                    String.valueOf(keepAlive));
        }

        // Decide whether to close the connection or not.
        if (f != null && !keepAlive) {
            // Close the connection when the whole content is written out.
            f.addListener(ChannelFutureListener.CLOSE);
        }
        if (Logger.isTraceEnabled()) {
            Logger.trace("writeResponse: end");
        }
    }

    public void copyResponse(ChannelHandlerContext ctx, Request request, Response response, HttpRequest nettyRequest)
            throws Exception {
        if (Logger.isTraceEnabled()) {
            Logger.trace("copyResponse: begin");
        }

        // Decide whether to close the connection or not.

        HttpResponse nettyResponse = new DefaultHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(response.status));
        if (exposePlayServer) {
            nettyResponse.headers().set(SERVER, signature);
        }

        if (response.contentType != null) {
            nettyResponse.headers()
                    .set(CONTENT_TYPE,
                            response.contentType + (response.contentType.startsWith("text/")
                                    && !response.contentType.contains("charset") ? "; charset=" + response.encoding
                                            : ""));
        } else {
            nettyResponse.headers().set(CONTENT_TYPE, "text/plain; charset=" + response.encoding);
        }

        addToResponse(response, nettyResponse);

        Object obj = response.direct;
        File file = null;
        ChunkedInput<?> stream = null;
        InputStream is = null;
        if (obj instanceof File f) {
            file = f;
        } else if (obj instanceof InputStream in) {
            is = in;
        } else if (obj instanceof ChunkedInput<?> ci) {
            stream = ci;
        }

        boolean keepAlive = isKeepAlive(nettyRequest);
        if (!keepAlive) {
            closesAfter(nettyResponse);
        }
        if (file != null && file.isFile()) {
            nettyResponse = addEtag(nettyRequest, nettyResponse, file);
            if (nettyResponse.status().equals(HttpResponseStatus.NOT_MODIFIED)) {
                Channel ch = ctx.channel();
                // A headers-only DefaultHttpResponse leaves the Netty 4 encoder mid-message, so every
                // later request on this keep-alive connection goes unanswered. Terminate it as the
                // InputStream/ChunkedInput 304 branches below do.
                ch.write(nettyResponse);
                ChannelFuture writeFuture = ch.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                if (!keepAlive) {
                    writeFuture.addListener(ChannelFutureListener.CLOSE);
                }
            } else {
                FileService.serve(file, nettyRequest, nettyResponse, ctx, request, response, ctx.channel());
            }
        } else if (is != null) {
            ChannelFuture writeFuture;
            if (!nettyRequest.method().equals(HttpMethod.HEAD)
                    && !nettyResponse.status().equals(HttpResponseStatus.NOT_MODIFIED)) {
                // An unknown-length streamed body: chunked on a kept-alive connection, which strips
                // any Content-Length (HttpContentCompressor only chunks when it compresses, so
                // without this a client would have no message boundary on a kept-alive
                // connection); close-delimited on one the server closes after (PF-257).
                frameStream(nettyResponse, keepAlive);
                ctx.channel().write(nettyResponse);
                // Wrap as HttpChunkedInput so ChunkedWriteHandler emits HttpContent (not raw
                // ByteBuf) — required for HttpContentCompressor to compress streaming bodies
                // (SSE, InputStream-returning controllers). The wrapper appends LastHttpContent
                // itself when drained, so no separate trailer write is needed; writeAndFlush's
                // future still completes only after the entire stream has drained, preserving
                // the keep-alive close-listener semantics.
                writeFuture = ctx.channel().writeAndFlush(new HttpChunkedInput(new ChunkedStream(is)));
            } else {
                // HEAD / 304: headers only, no body. Close the input we won't read.
                ctx.channel().write(nettyResponse);
                is.close();
                writeFuture = ctx.channel().writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            }
            if (!keepAlive) {
                writeFuture.addListener(ChannelFutureListener.CLOSE);
            }
        } else if (stream != null) {
            ChannelFuture writeFuture;
            if (!nettyRequest.method().equals(HttpMethod.HEAD)
                    && !nettyResponse.status().equals(HttpResponseStatus.NOT_MODIFIED)) {
                frameStream(nettyResponse, keepAlive);
                ctx.channel().write(nettyResponse);
                // Cast: the ChunkedInput<?> handed in by Response.direct is in practice always
                // a ChunkedInput<ByteBuf> (LazyChunkedInput, ChunkedStream, ChunkedFile, etc.).
                // ChunkedWriteHandler likewise can only emit raw ByteBuf for non-HttpContent
                // inputs, so the existing pipeline already implicitly assumed this.
                @SuppressWarnings("unchecked")
                ChunkedInput<ByteBuf> byteBufStream = (ChunkedInput<ByteBuf>) stream;
                writeFuture = ctx.channel().writeAndFlush(new HttpChunkedInput(byteBufStream));
            } else {
                ctx.channel().write(nettyResponse);
                stream.close();
                writeFuture = ctx.channel().writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
            }
            if (!keepAlive) {
                writeFuture.addListener(ChannelFutureListener.CLOSE);
            }
        } else {
            writeResponse(ctx, response, nettyResponse, nettyRequest);
        }
        if (Logger.isTraceEnabled()) {
            Logger.trace("copyResponse: end");
        }
    }

    static String getRemoteIPAddress(ChannelHandlerContext ctx) {
        java.net.SocketAddress raw = resolveRemoteSocketAddress(ctx);
        if (!(raw instanceof InetSocketAddress)) {
            // Defensive fallback for unexpected SocketAddress shapes (e.g. future protocols).
            // Returning a documented placeholder is safer than throwing here — getRemoteIPAddress
            // is called per-request and propagates into Request.remoteAddress, which controllers
            // use for logging/auth decisions, not for security boundaries.
            return "0.0.0.0";
        }
        return remoteIPAddressOf(((InetSocketAddress) raw).getAddress().getHostAddress());
    }

    static String remoteIPAddressOf(String fullAddress) {
        // PF-237: the patterns are compiled once, and only tried on an address that has the
        // character each one needs, rather than compiled twice for every request.
        if (fullAddress.startsWith("/") && SLASHED_ADDRESS_WITH_PORT.matcher(fullAddress).matches()) {
            fullAddress = fullAddress.substring(1);
            fullAddress = fullAddress.substring(0, fullAddress.indexOf(':'));
        } else if (fullAddress.indexOf('%') >= 0 && ADDRESS_WITH_SCOPE.matcher(fullAddress).matches()) {
            fullAddress = fullAddress.substring(0, fullAddress.indexOf('%'));
        }
        return fullAddress;
    }

    private static final java.util.regex.Pattern SLASHED_ADDRESS_WITH_PORT =
            java.util.regex.Pattern.compile("/[0-9]+[.][0-9]+[.][0-9]+[.][0-9]+[:][0-9]+");
    private static final java.util.regex.Pattern ADDRESS_WITH_SCOPE = java.util.regex.Pattern.compile(".*[%].*");
    private static final java.util.regex.Pattern LOOPBACK_HOST = java.util.regex.Pattern.compile("^127\\.0\\.0\\.1:?[0-9]*$");

    /**
     * PF-57: walk to the underlying transport-level peer address. For TCP (HTTP/1.1, HTTP/2)
     * {@code ctx.channel().remoteAddress()} is already an {@link InetSocketAddress}. For HTTP/3
     * the channel is a {@code QuicStreamChannel} whose {@code remoteAddress()} is a
     * {@code QuicStreamAddress} (a stream-id wrapper, not a network address); the actual peer
     * lives on the parent {@code QuicChannel} via {@code remoteSocketAddress()}.
     *
     * <p>Reflection is used because {@code remoteSocketAddress()} is declared on the
     * package-private concrete {@code QuicheQuicChannel}, not on the public {@code QuicChannel}
     * interface. This keeps PlayHandler decoupled from the QUIC artifacts: no compile-time
     * dependency on {@code netty-codec-classes-quic} for non-h3 deployments.
     */
    private static java.net.SocketAddress resolveRemoteSocketAddress(ChannelHandlerContext ctx) {
        java.net.SocketAddress addr = ctx.channel().remoteAddress();
        if (addr instanceof InetSocketAddress) return addr;
        // Stream sub-channel — check parent chain for a node that exposes remoteSocketAddress().
        io.netty.channel.Channel cur = ctx.channel().parent();
        while (cur != null) {
            try {
                java.lang.reflect.Method m = cur.getClass().getMethod("remoteSocketAddress");
                Object result = m.invoke(cur);
                if (result instanceof InetSocketAddress) return (InetSocketAddress) result;
            } catch (NoSuchMethodException ignored) {
                // try next parent
            } catch (Exception e) {
                Logger.trace("PF-57: remoteSocketAddress reflection failed on %s: %s", cur, e);
            }
            if (cur.remoteAddress() instanceof InetSocketAddress) return cur.remoteAddress();
            cur = cur.parent();
        }
        return null;
    }

    public Request parseRequest(ChannelHandlerContext ctx, FullHttpRequest nettyRequest)
            throws Exception {
        if (Logger.isTraceEnabled()) {
            Logger.trace("parseRequest: begin");
            Logger.trace("parseRequest: URI = %s", nettyRequest.uri());
        }

        String uri = nettyRequest.uri();
        // Remove domain and port from URI if it's present.
        if (uri.startsWith("http://") || uri.startsWith("https://")) {
            // Begins searching / after 9th character (last / of https://)
            int index = uri.indexOf("/", 9);
            // prevent the IndexOutOfBoundsException that was occurring
            if (index >= 0) {
                uri = uri.substring(index);
            } else {
                uri = "/";
            }
        }

        String contentType = nettyRequest.headers().get(CONTENT_TYPE);

        // need to get the encoding now - before the Http.Request is created
        String encoding = Play.defaultWebEncoding;
        if (contentType != null) {
            HTTP.ContentTypeWithEncoding contentTypeEncoding = HTTP.parseContentType(contentType);
            if (contentTypeEncoding.encoding() != null) {
                encoding = contentTypeEncoding.encoding();
            }
        }

        int i = uri.indexOf('?');
        String querystring = "";
        String path = uri;
        if (i != -1) {
            path = uri.substring(0, i);
            querystring = uri.substring(i + 1);
        }

        String remoteAddress = getRemoteIPAddress(ctx);
        String method = nettyRequest.method().name();

        String methodOverride = nettyRequest.headers().get(X_HTTP_METHOD_OVERRIDE);
        if (methodOverride != null && allowedHttpMethodOverride.contains(methodOverride.intern())) {
            method = methodOverride.intern();
        }

        // Body. StreamChunkAggregator gives us a FullHttpRequest; small bodies travel in the
        // request's ByteBuf, large bodies are spooled to a temp file referenced by a channel
        // attribute. Read-and-clear the attribute atomically — safe under HTTP/1.1 keep-alive
        // request serialization on the IO thread.
        //
        // CORRECTNESS CONTRACT: this read must happen on the EventLoop, synchronously from
        // the channelRead that delivered nettyRequest, BEFORE the next channelRead can fire
        // for request N+1. StreamChunkAggregator.buildFullRequest sets the attribute on the
        // EventLoop and immediately fires the FullHttpRequest downstream; channelRead chains
        // here on the same thread, calls parseRequest (this method) synchronously, and only
        // then dispatches to the Invoker pool. If anything ever moves parseRequest off the
        // EventLoop or defers the read, request N+1 will inherit N's spool file silently.
        // The writer-side complement is documented at StreamChunkAggregator#SPOOLED_BODY.
        InputStream body;
        File spooled = ctx.channel().attr(StreamChunkAggregator.SPOOLED_BODY).getAndSet(null);
        if (spooled != null) {
            body = new java.io.FileInputStream(spooled);
            // Stash the spool file on the request so NettyInvocation.cleanupSpool() can delete it.
            // We don't use a typed key here because Http.Request.args is a generic Map<String, Object>.
        } else {
            ByteBuf content = nettyRequest.content();
            if (content != null && content.isReadable()) {
                byte[] bytes = new byte[content.readableBytes()];
                content.getBytes(content.readerIndex(), bytes);
                body = new ByteArrayInputStream(bytes);
            } else {
                body = new ByteArrayInputStream(new byte[0]);
            }
        }

        // PF-59: from this point until the spool is stashed on the request, any thrown exception
        // would orphan the FileInputStream and the temp file (the channel attribute has already
        // been cleared). Anything that can throw — Host parsing for non-numeric ports, header
        // copy, cookie decode — sits inside this try; on failure we close the stream and delete
        // the file before rethrowing. Without this guard, a single malformed Host header (e.g.
        // "example.com:abc") leaks one temp file per request.
        try {
            String host = nettyRequest.headers().get(HOST);
            boolean isLoopback = false;
            try {
                isLoopback = ((InetSocketAddress) ctx.channel().remoteAddress()).getAddress().isLoopbackAddress()
                        && LOOPBACK_HOST.matcher(host).matches();
            } catch (Exception e) {
                // ignore it
            }

            int port = 0;
            String domain = null;
            if (host == null) {
                host = "";
                port = 80;
                domain = "";
            }
            // Check for IPv6 address
            else if (host.startsWith("[")) {
                // There is no port
                if (host.endsWith("]")) {
                    domain = host;
                    port = 80;
                } else {
                    // There is a port so take from the last colon
                    int portStart = host.lastIndexOf(':');
                    if (portStart > 0 && (portStart + 1) < host.length()) {
                        domain = host.substring(0, portStart);
                        port = Integer.parseInt(host.substring(portStart + 1));
                    }
                }
            }
            // Non IPv6 but has port
            else if (host.contains(":")) {
                String[] hosts = host.split(":");
                port = Integer.parseInt(hosts[1]);
                domain = hosts[0];
            } else {
                port = 80;
                domain = host;
            }

            boolean secure = false;

            Request request = Request.createRequest(new Request.RequestData(
                    remoteAddress, method, path, querystring, contentType, body, uri, host,
                    isLoopback, port, domain, secure, getHeaders(nettyRequest), getCookies(nettyRequest)));

            // If body is backed by a temp file, stash both the stream and the file so
            // NettyInvocation can close + delete them after the controller returns.
            if (spooled != null) {
                request.args.put(SPOOL_FILE_ATTR, spooled);
                request.args.put(SPOOL_STREAM_ATTR, body);
            }

            if (Logger.isTraceEnabled()) {
                Logger.trace("parseRequest: end");
            }
            return request;
        } catch (RuntimeException | Error parseError) {
            if (spooled != null) {
                try { body.close(); } catch (IOException ignored) {}
                if (!spooled.delete()) {
                    spooled.deleteOnExit();
                }
            }
            throw parseError;
        }
    }

    static final String SPOOL_FILE_ATTR = "__play.spoolFile";
    static final String SPOOL_STREAM_ATTR = "__play.spoolStream";

    /** Close the spooled body stream (if any) and delete the temp file. Idempotent. */
    static void cleanupSpooledBody(Request request) {
        if (request == null || request.args == null) return;
        Object stream = request.args.remove(SPOOL_STREAM_ATTR);
        if (stream instanceof InputStream) {
            try { ((InputStream) stream).close(); } catch (IOException ignored) {}
        }
        Object file = request.args.remove(SPOOL_FILE_ATTR);
        if (file instanceof File f) {
            if (!f.delete()) {
                f.deleteOnExit();
            }
        }
    }

    protected static Map<String, Http.Header> getHeaders(HttpRequest nettyRequest) {
        // PF-237: one pass over the headers. When each name appears once, which is what a
        // request almost always has, every name gets its one value, as the lookup below gives it.
        // A name that appears twice, in any case, or one that lowercases otherwise in the
        // default locale than in the root locale, takes that lookup. So does any headers class but
        // Netty's plain one, which every built-in pipeline hands on: CombinedHttpHeaders iterates a
        // name's values joined into one, which its lookup splits again.
        if (nettyRequest.headers().getClass() != DefaultHttpHeaders.class) {
            return getHeadersByName(nettyRequest);
        }
        Map<String, Http.Header> headers = new HashMap<>(16);
        for (Map.Entry<String, String> entry : nettyRequest.headers()) {
            String key = entry.getKey();
            String lower = key.toLowerCase();
            if (headers.containsKey(lower) || !lower.equals(key.toLowerCase(Locale.ROOT))) {
                return getHeadersByName(nettyRequest);
            }
            List<String> values = new ArrayList<>(1);
            values.add(entry.getValue());
            headers.put(lower, new Http.Header(lower, values));
        }
        return headers;
    }

    static Map<String, Http.Header> getHeadersByName(HttpRequest nettyRequest) {
        Map<String, Http.Header> headers = new HashMap<>(16);
        for (String key : nettyRequest.headers().names()) {
            String lower = key.toLowerCase();
            headers.put(lower, new Http.Header(lower, new ArrayList<>(nettyRequest.headers().getAll(key))));
        }
        return headers;
    }

    protected static Map<String, Http.Cookie> getCookies(HttpRequest nettyRequest) {
        Map<String, Http.Cookie> cookies = new HashMap<>(16);
        String value = nettyRequest.headers().get(COOKIE);
        if (value != null) {
            Set<Cookie> cookieSet = ServerCookieDecoder.STRICT.decode(value);
            if (cookieSet != null) {
                for (Cookie cookie : cookieSet) {
                    Http.Cookie playCookie = new Http.Cookie();
                    playCookie.name = cookie.name();
                    playCookie.path = cookie.path();
                    playCookie.domain = cookie.domain();
                    playCookie.secure = cookie.isSecure();
                    playCookie.value = cookie.value();
                    playCookie.httpOnly = cookie.isHttpOnly();
                    cookies.put(playCookie.name, playCookie);
                }
            }
        }
        return cookies;
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        try {
            if (cause instanceof TooLongFrameException) {
                Logger.error("Request exceeds 8192 bytes");
            }
            ctx.channel().close();
        } catch (Exception ex) {
        }
    }

    public static void serve404(NotFound e, ChannelHandlerContext ctx, Request request, HttpRequest nettyRequest) {
        if (Logger.isTraceEnabled()) {
            Logger.trace("serve404: begin");
        }
        if (stopping(ctx)) {
            Logger.debug("No 404 for request %s: the server is stopping", describe(request));
            return;
        }
        Map<String, Object> binding = getBindingForErrors(e, false);

        String format = Request.current().format;
        if (format == null) {
            format = "txt";
        }
        try {
            String errorHtml = TemplateLoader.load("errors/404." + format).render(binding);
            byte[] bytes = errorHtml.getBytes(Response.current().encoding);
            // RFC 7230 §3.3.2: HEAD response must not include a body, but Content-Length should
            // still reflect what the equivalent GET would return.
            boolean isHead = nettyRequest.method().equals(HttpMethod.HEAD);
            ByteBuf body = isHead ? Unpooled.EMPTY_BUFFER : Unpooled.copiedBuffer(bytes);
            FullHttpResponse nettyResponse = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND, body);
            if (exposePlayServer) {
                nettyResponse.headers().set(SERVER, signature);
            }
            nettyResponse.headers().set(CONTENT_TYPE, MimeTypes.getContentType("404." + format, "text/plain"));
            setContentLength(nettyResponse, bytes.length);
            // PF-257: a kept-alive connection stays open after a 404, as after an action's own
            // notFound(), which copyResponse answers. The request was read whole before routing
            // (the aggregator hands over a FullHttpRequest), so nothing of it is left on the
            // connection. Before, every 404 closed it, without saying so.
            boolean keepAlive = isKeepAlive(nettyRequest);
            if (!keepAlive) {
                closesAfter(nettyResponse);
            }
            // PF-5: error pages get the same default security headers as normal responses.
            SecurityHeadersPolicy.current().applyTo(nettyResponse.headers(),
                    request != null && Boolean.TRUE.equals(request.secure));
            ChannelFuture writeFuture = ctx.channel().writeAndFlush(nettyResponse);
            if (!keepAlive) {
                writeFuture.addListener(ChannelFutureListener.CLOSE);
            }
        } catch (UnsupportedEncodingException fex) {
            Logger.error(fex, "(encoding ?)");
        }
        if (Logger.isTraceEnabled()) {
            Logger.trace("serve404: end");
        }
    }

    /**
     * PF-273: whether {@code ctx}'s event loop is shutting down, so the server is stopping. Nothing
     * written there reaches the client: the loop closes its channels, and once it has terminated
     * it can run no write's listener, for each of which Netty logs an ERROR. A request it cut off,
     * such as a long-poll that {@code Invoker.stop()} interrupted, is no failure of the
     * application's, so its error page is not written and it is logged at DEBUG. A client that left
     * while the server runs is not this case: its 500 is still logged at ERROR.
     */
    static boolean stopping(ChannelHandlerContext ctx) {
        return ctx.executor().isShuttingDown();
    }

    private static String describe(Request request) {
        return request == null ? "(none)" : request.method + " " + request.url;
    }

    protected static Map<String, Object> getBindingForErrors(Exception e, boolean isError) {
        return ErrorBindings.forError(e, isError);
    }

    public static void serve500(Exception e, ChannelHandlerContext ctx, HttpRequest nettyRequest) {
        // Backward-compat overload: defer to the request/response-aware variant,
        // pulling values from ThreadLocals. Safe at the IO-thread call site (line
        // ~166), which still has the locals set; broken at the worker-thread site
        // (line ~306) where _finally has already cleared them — that caller now
        // uses the explicit overload below.
        serve500(e, ctx, nettyRequest, Request.current(), Response.current());
    }

    public static void serve500(Exception e, ChannelHandlerContext ctx, HttpRequest nettyRequest,
                                Request request, Response response) {
        if (Logger.isTraceEnabled()) {
            Logger.trace("serve500: begin");
        }
        if (stopping(ctx)) {
            Logger.debug(e, "No 500 for request %s: the server is stopping", describe(request));
            return;
        }

        FullHttpResponse nettyResponse = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.INTERNAL_SERVER_ERROR, Unpooled.buffer());
        if (exposePlayServer) {
            nettyResponse.headers().set(SERVER, signature);
        }
        // Each of the three writes below closes the connection after it.
        closesAfter(nettyResponse);

        // RFC 7230 §3.3.2: skip body bytes for HEAD requests (Content-Length still set).
        final boolean isHead = nettyRequest.method().equals(HttpMethod.HEAD);

        String encoding = response.encoding;

        try {
            if (!(e instanceof PlayException)) {
                e = new play.exceptions.UnexpectedException(e);
            }

            // Flush some cookies
            try {
                // PF-62: only emit cookies the application has explicitly opted in to via
                // {@code sendOnError = true}. The pre-PF-62 path was permissive and sent every
                // cookie, which can persist partial Session/Flash/Lang state from a failed
                // action — exactly the scenario the sendOnError flag was designed to gate.
                Map<String, Http.Cookie> cookies = response.cookies;
                for (Http.Cookie cookie : cookies.values()) {
                    if (!cookie.sendOnError) {
                        continue;
                    }
                    Cookie c = new DefaultCookie(cookie.name, cookie.value);
                    c.setSecure(cookie.secure);
                    c.setPath(cookie.path);
                    if (cookie.domain != null) {
                        c.setDomain(cookie.domain);
                    }
                    if (cookie.maxAge != null) {
                        c.setMaxAge(cookie.maxAge);
                    }
                    c.setHttpOnly(cookie.httpOnly);

                    nettyResponse.headers().add(SET_COOKIE, ServerCookieEncoder.STRICT.encode(c));
                }

            } catch (Exception exx) {
                Logger.error(e, "Trying to flush cookies");
                // humm ?
            }
            Map<String, Object> binding = getBindingForErrors(e, true);

            String format = request.format;
            if (format == null) {
                format = "txt";
            }

            nettyResponse.headers().set("Content-Type", (MimeTypes.getContentType("500." + format, "text/plain")));
            // PF-5: apply default security headers to the 500 response. All three writeAndFlush
            // paths below (template-rendered, static fallback, last-resort) reuse this same
            // nettyResponse, so applying once here covers every error-emission case.
            SecurityHeadersPolicy.current().applyTo(nettyResponse.headers(),
                    request != null && Boolean.TRUE.equals(request.secure));
            try {
                String errorHtml = TemplateLoader.load("errors/500." + format).render(binding);

                byte[] bytes = errorHtml.getBytes(encoding);
                setContentLength(nettyResponse, bytes.length);
                if (!isHead) {
                    nettyResponse.content().clear().writeBytes(bytes);
                }
                ChannelFuture writeFuture = ctx.channel().writeAndFlush(nettyResponse);
                writeFuture.addListener(ChannelFutureListener.CLOSE);
                Logger.error(e, "Internal Server Error (500) for request %s", request.method + " " + request.url);
            } catch (Throwable ex) {
                Logger.error(e, "Internal Server Error (500) for request %s", request.method + " " + request.url);
                Logger.error(ex, "Error during the 500 response generation");
                try {
                    String errorHtml = generateStaticErrorPage(e);
                    byte[] bytes = errorHtml.getBytes(encoding);
                    setContentLength(nettyResponse, bytes.length);
                    if (!isHead) {
                        nettyResponse.content().clear().writeBytes(bytes);
                    }
                    ChannelFuture writeFuture = ctx.channel().writeAndFlush(nettyResponse);
                    writeFuture.addListener(ChannelFutureListener.CLOSE);
                } catch (UnsupportedEncodingException fex) {
                    Logger.error(fex, "(encoding ?)");
                }
            }
        } catch (Throwable exxx) {
            try {
                String errorHtml = "Internal Error (check logs)";
                byte[] bytes = errorHtml.getBytes(encoding);
                setContentLength(nettyResponse, bytes.length);
                if (!isHead) {
                    nettyResponse.content().clear().writeBytes(bytes);
                }
                ChannelFuture writeFuture = ctx.channel().writeAndFlush(nettyResponse);
                writeFuture.addListener(ChannelFutureListener.CLOSE);
            } catch (Exception fex) {
                Logger.error(fex, "(encoding ?)");
            }
            if (exxx instanceof RuntimeException) {
                throw (RuntimeException) exxx;
            }
            throw new RuntimeException(exxx);
        }
        if (Logger.isTraceEnabled()) {
            Logger.trace("serve500: end");
        }
    }

    private static String generateStaticErrorPage(Throwable e) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html><head><title>Application error</title>");
        sb.append("<style>body{font-family:sans-serif;margin:40px}h1{color:#c00}pre{background:#f5f5f5;padding:15px;overflow:auto;border:1px solid #ddd}");
        sb.append(".source{background:#fff9e6;border-left:3px solid #c00;padding:10px;margin:10px 0}</style></head><body>");
        sb.append("<h1>Compilation error</h1>");

        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        sb.append("<p>").append(escapeHtml(cause.getMessage())).append("</p>");

        if (e instanceof PlayException playException) {
            sb.append("<p><strong>").append(escapeHtml(playException.getErrorTitle())).append("</strong></p>");
            sb.append("<p>").append(escapeHtml(playException.getErrorDescription())).append("</p>");
        }

        sb.append("</body></html>");
        return sb.toString();
    }

    private static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    public void serveStatic(RenderStatic renderStatic, ChannelHandlerContext ctx, Request request, Response response,
            HttpRequest nettyRequest) {
        if (Logger.isTraceEnabled()) {
            Logger.trace("serveStatic: begin");
        }

        HttpResponse nettyResponse = new DefaultHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(response.status));
        if (exposePlayServer) {
            nettyResponse.headers().set(SERVER, signature);
        }
        try {
            VirtualFile file = Play.getVirtualFile(renderStatic.file);
            if (file != null && file.exists() && file.isDirectory()) {
                file = file.child("index.html");
                if (file != null) {
                    renderStatic.file = file.relativePath();
                }
            }
            if ((file == null || !file.exists())) {
                serve404(new NotFound("The file " + renderStatic.file + " does not exist"), ctx, request, nettyRequest);
            } else {
                boolean raw = Play.pluginCollection.serveStatic(file, Request.current(), Response.current());
                if (raw) {
                    copyResponse(ctx, request, response, nettyRequest);
                } else {
                    File localFile = file.getRealFile();
                    boolean keepAlive = isKeepAlive(nettyRequest);
                    nettyResponse = addEtag(nettyRequest, nettyResponse, localFile);
                    if (!keepAlive) {
                        closesAfter(nettyResponse);
                    }

                    // PF-5: static asset responses bypass copyResponse / addToResponse, so apply
                    // the default security headers here before either the 304 fast-path flush or
                    // FileService.serve takes over (FileService mutates the same nettyResponse,
                    // adding Content-Length / Content-Type, but never strips what we set here).
                    SecurityHeadersPolicy.current().applyTo(nettyResponse.headers(),
                            request != null && Boolean.TRUE.equals(request.secure));

                    if (nettyResponse.status().equals(HttpResponseStatus.NOT_MODIFIED)) {
                        Channel ch = ctx.channel();
                        // Same Netty 4 message-termination requirement as the copyResponse 304 branch.
                        ch.write(nettyResponse);
                        ChannelFuture writeFuture = ch.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                        if (!keepAlive) {
                            writeFuture.addListener(ChannelFutureListener.CLOSE);
                        }
                    } else {
                        FileService.serve(localFile, nettyRequest, nettyResponse, ctx, request, response,
                                ctx.channel());
                    }
                }

            }
        } catch (Throwable ez) {
            Logger.error(ez, "serveStatic for request %s", request.method + " " + request.url);
            try {
                String errorHtml = "Internal Error (check logs)";
                byte[] bytes = errorHtml.getBytes(response.encoding);
                // RFC 7230 §3.3.2: skip body for HEAD; CL still set.
                boolean isHead = nettyRequest.method().equals(HttpMethod.HEAD);
                ByteBuf body = isHead ? Unpooled.EMPTY_BUFFER : Unpooled.copiedBuffer(bytes);
                FullHttpResponse errorResponse = new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1, HttpResponseStatus.INTERNAL_SERVER_ERROR, body);
                setContentLength(errorResponse, bytes.length);
                closesAfter(errorResponse);
                // PF-5: even the catastrophic-failure path keeps default security headers.
                SecurityHeadersPolicy.current().applyTo(errorResponse.headers(),
                        request != null && Boolean.TRUE.equals(request.secure));
                ChannelFuture future = ctx.channel().writeAndFlush(errorResponse);
                future.addListener(ChannelFutureListener.CLOSE);
            } catch (Exception ex) {
                Logger.error(ex, "serveStatic for request %s", request.method + " " + request.url);
            }
        }
        if (Logger.isTraceEnabled()) {
            Logger.trace("serveStatic: end");
        }
    }

    public static boolean isModified(String etag, long last, HttpRequest nettyRequest) {
        String browserEtag = nettyRequest.headers().get(IF_NONE_MATCH);
        String ifModifiedSince = nettyRequest.headers().get(IF_MODIFIED_SINCE);
        return HTTP.isModified(etag, last, browserEtag, ifModifiedSince);
    }

    private static HttpResponse addEtag(HttpRequest nettyRequest, HttpResponse httpResponse, File file) {
        if (Play.mode == Play.Mode.DEV) {
            httpResponse.headers().set(CACHE_CONTROL, "no-cache");
        } else {
            // Check if Cache-Control header is not set
            if (httpResponse.headers().get(CACHE_CONTROL) == null) {
                String maxAge = Play.configuration.getProperty("http.cacheControl", "3600");
                if (maxAge.equals("0")) {
                    httpResponse.headers().set(CACHE_CONTROL, "no-cache");
                } else {
                    httpResponse.headers().set(CACHE_CONTROL, "max-age=" + maxAge);
                }
            }
        }
        boolean useEtag = Play.configuration.getProperty("http.useETag", "true").equals("true");
        long last = file.lastModified();
        String etag = "\"" + last + "-" + file.hashCode() + "\"";
        if (!isModified(etag, last, nettyRequest)) {
            if (nettyRequest.method().equals(HttpMethod.GET)) {
                httpResponse.setStatus(HttpResponseStatus.NOT_MODIFIED);
            }
            if (useEtag) {
                httpResponse.headers().set(ETAG, etag);
            }

        } else {
            httpResponse.headers().set(LAST_MODIFIED, Utils.formatHttpDate(new Date(last)));
            if (useEtag) {
                httpResponse.headers().set(ETAG, etag);
            }
        }
        return httpResponse;
    }

    /**
     * Play's keep-alive policy: HTTP/1.1 only, even when an HTTP/1.0 client sets
     * {@code Connection: keep-alive} explicitly. {@link HttpUtil#isKeepAlive(HttpMessage)}
     * alone would honour the HTTP/1.0 opt-in; the extra version guard preserves the
     * historical Netty 3 Play behaviour of always closing HTTP/1.0 connections after one
     * response. Intentional — flip carefully, it changes wire behaviour for clients that
     * still speak HTTP/1.0.
     */
    public static boolean isKeepAlive(HttpMessage message) {
        return HttpUtil.isKeepAlive(message) && message.protocolVersion().equals(HttpVersion.HTTP_1_1);
    }

    /**
     * PF-257: a response after which the server closes the connection says so, as RFC 9112
     * section 9.6 asks ({@code Connection: close} on an HTTP/1.1 response), so a client that did
     * not ask for the close, as after a 500 page, knows the connection is not to be reused. Call it
     * on every response the server closes after, before the response is written. On HTTP/2 and
     * HTTP/3 the stream codecs drop the header, which both protocols forbid. The header does not
     * decide which end closes first: {@link #frameStream} does, for a streamed body.
     */
    static void closesAfter(HttpResponse response) {
        HttpUtil.setKeepAlive(response, false);
    }

    /**
     * PF-257: the framing of a streamed body, whose length is unknown. On a connection that stays
     * open it is chunked. On one the server closes after it (a request with {@code Connection:
     * close}, or HTTP/1.0, which must never be sent {@code Transfer-Encoding}: RFC 9112 section
     * 6.1) it is close-delimited, neither {@code Transfer-Encoding} nor {@code Content-Length}, so
     * the body ends with the server's FIN (section 6.3). The client then reads until that FIN and
     * closes after it, and only the server keeps a TIME_WAIT. With a chunked body the client had
     * the whole response at the terminating chunk, which went out in a write of its own, and hung
     * up while the server's FIN was on its way: both ends closed at once and both kept a TIME_WAIT,
     * and a client opening a connection per request had to take over a TIME_WAIT port on two
     * connects in three. A truncated close-delimited body looks complete to the client: that is
     * the price, and only for a client that asked for the close.
     */
    static void frameStream(HttpResponse response, boolean keepAlive) {
        if (keepAlive) {
            HttpUtil.setTransferEncodingChunked(response, true);
        } else {
            // writeChunk puts Transfer-Encoding: chunked on the Play response, which addToResponse copies
            response.headers().remove(HttpHeaderNames.TRANSFER_ENCODING).remove(HttpHeaderNames.CONTENT_LENGTH);
        }
    }

    /** A response head whose body {@link #frameStream} made close-delimited. */
    static boolean isCloseDelimited(HttpResponse response) {
        return !(response instanceof FullHttpResponse) && !HttpUtil.isContentLengthSet(response)
                && !HttpUtil.isTransferEncodingChunked(response) && !HttpUtil.isKeepAlive(response);
    }

    public static void setContentLength(HttpMessage message, long contentLength) {
        // Defer to HttpUtil so any Netty 4 edge cases (e.g. clearing Transfer-Encoding: chunked
        // when a known length is now set) are handled idiomatically.
        HttpUtil.setContentLength(message, contentLength);
    }

    /**
     * PF-40: queue raw body bytes for streaming responses with {@code Transfer-Encoding: chunked}.
     * Netty 4's {@code HttpResponseEncoder} adds the chunk-framing (size in hex + CRLF wrappers)
     * itself when the response is in chunked state, and the trailing {@code 0\r\n\r\n} is emitted
     * by {@code LastHttpContent.EMPTY_LAST_CONTENT}. The Netty 3 implementation pre-encoded the
     * frames manually because the old encoder did not — that double-encodes under Netty 4 and
     * produces a malformed wire stream. This class now stores raw bytes only.
     */
    static class LazyChunkedInput implements ChunkedInput<ByteBuf> {

        // PF-134: backpressure watermarks (bytes, not element count — heap pressure scales with
        // payload size, and SSE/chunk sizes vary by orders of magnitude, so an element cap is a
        // poor proxy). When queuedBytes crosses HIGH, a writing virtual thread parks until the IO
        // thread drains it below LOW; the hysteresis gap avoids wake/park thrashing at the boundary.
        // 8 MiB / 4 MiB is generous for normal SSE (KB-scale events) yet caps a runaway producer's
        // uncollectable backlog at a bounded figure per stalled stream.
        static final long HIGH_WATERMARK_BYTES = 8L * 1024 * 1024;
        private static final long LOW_WATERMARK_BYTES = 4L * 1024 * 1024;
        // Bound the park so a missed notify (or a disconnect noticed only by the next readChunk
        // returning the stream as ended) can never wedge a producer forever; we re-check state on
        // each wake. 50ms is imperceptible against a stalled-client backlog but keeps liveness.
        private static final long BACKPRESSURE_PARK_MS = 50L;

        private final ConcurrentLinkedQueue<byte[]> nextChunks = new ConcurrentLinkedQueue<>();
        // closed is set by the invoker VT (close()) and read by the IO/event-loop thread
        // (isEndOfInput) — volatile for visibility across the two threads.
        private volatile boolean closed = false;
        // served is touched only on the IO/event-loop thread (written in readChunk, read in
        // progress, both driven by ChunkedWriteHandler) — single-threaded, so it stays non-volatile.
        private long served = 0L;
        // Bytes currently queued and not yet drained by readChunk. Incremented by the writer VT,
        // decremented by the IO thread — AtomicLong for the cross-thread read-modify-write. Drives
        // the watermark; the monitor below parks/wakes the writer around it.
        private final java.util.concurrent.atomic.AtomicLong queuedBytes = new java.util.concurrent.atomic.AtomicLong();
        private final Object backpressureLock = new Object();

        // PF-238: at most this much of the queue goes out in one readChunk, which is one socket
        // write. 16 KiB is one TLS record and HTTP/2's default largest DATA frame.
        static final int MAX_DRAIN_BYTES = 16 * 1024;
        // PF-238: true from the write that asks for a resumeTransfer until the event loop's next
        // readChunk, so a burst of writes puts one task on the event loop, not one per write.
        private final java.util.concurrent.atomic.AtomicBoolean resumePending =
                new java.util.concurrent.atomic.AtomicBoolean();

        @Override
        @Deprecated
        public ByteBuf readChunk(ChannelHandlerContext ctx) throws Exception {
            return readChunk(ctx.alloc());
        }

        /**
         * Everything queued when it is called, up to {@link #MAX_DRAIN_BYTES}, in one buffer
         * (PF-238). The chunks are whole and in order, and one larger than the limit comes out on
         * its own. A lone chunk is wrapped without a copy; the byte[] is never mutated after
         * enqueue (writeChunk hands off a fresh array from getBytes(), or the caller's array, which
         * SseStream/Response treat as immutable).
         */
        @Override
        public ByteBuf readChunk(ByteBufAllocator allocator) throws Exception {
            // Cleared before the poll: a write queued after this point asks for a resume of its
            // own, and one queued before it is taken by this read.
            resumePending.set(false);
            byte[] first = nextChunks.poll();
            if (first == null) {
                return null;
            }
            byte[] second = nextChunks.peek();
            ByteBuf drained;
            if (second == null || first.length + second.length > MAX_DRAIN_BYTES) {
                drained = Unpooled.wrappedBuffer(first);
            } else {
                // A pooled direct buffer, which NIO writes without the copy it makes of a heap one.
                // Not a pooled heap buffer: the allocator keeps heap chunks for every event loop
                // that asks for one, which on plain HTTP nothing else does. queuedBytes counts a
                // chunk only after it is queued, so it may lag what is here.
                long estimate = Math.max(queuedBytes.get(), (long) first.length + second.length);
                drained = allocator.ioBuffer((int) Math.min(estimate, MAX_DRAIN_BYTES), MAX_DRAIN_BYTES);
                drained.writeBytes(first);
                byte[] next;
                while ((next = nextChunks.peek()) != null && drained.readableBytes() + next.length <= MAX_DRAIN_BYTES) {
                    nextChunks.poll();
                    drained.writeBytes(next);
                }
            }
            int length = drained.readableBytes();
            served += length;
            // Account the drain and wake a writer parked on backpressure once we dip under LOW.
            if (queuedBytes.addAndGet(-length) < LOW_WATERMARK_BYTES) {
                synchronized (backpressureLock) {
                    backpressureLock.notifyAll();
                }
            }
            return drained;
        }

        @Override
        public boolean isEndOfInput() throws Exception {
            return closed && nextChunks.isEmpty();
        }

        @Override
        public void close() throws Exception {
            // No need to enqueue a chunked-terminator (0\r\n\r\n); LastHttpContent.EMPTY_LAST_CONTENT
            // queued by copyResponse() drives the encoder to emit it.
            closed = true;
            // Wake any writer parked on backpressure so it observes the close and stops waiting.
            synchronized (backpressureLock) {
                backpressureLock.notifyAll();
            }
        }

        @Override
        public long length() {
            return -1L;
        }

        @Override
        public long progress() {
            return served;
        }

        /**
         * @param allowBlock whether the caller is allowed to park on backpressure. True only when
         *     the writer runs on an invoker virtual thread; false when it could be the Netty
         *     IO/event-loop thread, where parking would deadlock (the event loop is what drains the
         *     queue via readChunk). See the outer {@link PlayHandler#writeChunk}.
         * @return whether the caller must resume the transfer: true for the first chunk queued
         *     since the event loop's last readChunk, false while that resume is still pending
         *     (PF-238). A chunk queued on an idle stream therefore always asks for one.
         */
        public boolean writeChunk(Object chunk, boolean allowBlock) throws Exception {
            if (closed) {
                throw new Exception("HTTP output stream closed");
            }

            byte[] bytes;
            if (chunk instanceof byte[]) {
                bytes = (byte[]) chunk;
            } else {
                String message = chunk == null ? "" : chunk.toString();
                bytes = message.getBytes(Response.current().encoding);
            }

            // Skip empty payloads — an empty chunk would round-trip as 0\r\n\r\n through the
            // encoder and prematurely terminate the chunked response.
            if (bytes.length == 0) {
                return false;
            }

            // PF-134: bound the queue. If the backlog is already over HIGH and we're on a VT (never
            // the event loop), park until the IO thread drains below LOW or the stream closes.
            // Cheap on virtual threads under JEP 491 (no carrier pinning on synchronized/wait).
            if (allowBlock) {
                while (!closed && queuedBytes.get() >= HIGH_WATERMARK_BYTES) {
                    synchronized (backpressureLock) {
                        // Re-check inside the monitor to avoid missing a notify from readChunk/close.
                        if (closed || queuedBytes.get() < HIGH_WATERMARK_BYTES) {
                            break;
                        }
                        backpressureLock.wait(BACKPRESSURE_PARK_MS);
                    }
                }
                // Client vanished while we were parked — surface it so SseStream's catch closes us.
                if (closed) {
                    throw new Exception("HTTP output stream closed");
                }
            }

            nextChunks.offer(bytes);
            queuedBytes.addAndGet(bytes.length);
            // After the offer: a pending resume has not reached its readChunk yet, so it takes this chunk.
            return resumePending.compareAndSet(false, true);
        }
    }

    /**
     * Resume any {@link ChunkedWriteHandler} sitting in this channel's pipeline. Class-based
     * lookup so a custom {@code play.netty.pipeline} that renames or subclasses the handler
     * still works — the previous string-keyed {@code pipelines.get("ChunkedWriteHandler")}
     * silently failed to resume the transfer for any non-default name.
     * <p>
     * {@link ChannelPipeline#get(Class)} is thread-safe; callers here run on the Invoker pool.
     */
    private static void resumeChunkedTransfer(ChannelHandlerContext ctx) {
        ChunkedWriteHandler cwh = ctx.pipeline().get(ChunkedWriteHandler.class);
        if (cwh != null) {
            cwh.resumeTransfer();
        }
    }

    public void writeChunk(Request playRequest, Response playResponse, ChannelHandlerContext ctx,
            HttpRequest nettyRequest, Object chunk) {
        try {
            if (playResponse.direct == null) {
                playResponse.setHeader("Transfer-Encoding", "chunked");
                playResponse.direct = new LazyChunkedInput();
                copyResponse(ctx, playRequest, playResponse, nettyRequest);
            }
            // PF-134: only allow backpressure parking off the event loop. SSE/chunked writes come
            // from controller code on an invoker VT (Invoker.invoke → VirtualThreadScheduledExecutor),
            // never the IO thread — but a raw plugin could in principle stream synchronously from
            // channelRead. Parking there would deadlock the loop that drains the queue, so we gate on
            // inEventLoop() and skip the wait in that (non-SSE) case rather than risk a deadlock.
            boolean allowBlock = !ctx.executor().inEventLoop();
            // PF-238: off the event loop each resume is a task on it, so only the first write
            // before the next drain schedules one.
            if (((LazyChunkedInput) playResponse.direct).writeChunk(chunk, allowBlock)) {
                resumeChunkedTransfer(ctx);
            }
        } catch (Exception e) {
            throw new UnexpectedException(e);
        }
    }

    public void closeChunked(Request playRequest, Response playResponse, ChannelHandlerContext ctx,
            HttpRequest nettyRequest) {
        try {
            ((LazyChunkedInput) playResponse.direct).close();
            resumeChunkedTransfer(ctx);
        } catch (Exception e) {
            throw new UnexpectedException(e);
        }
    }

    // ~~~~~~~~~~~ Websocket
    // Per-channel state stored as Netty 4 channel attributes (no static Map needed).
    static final AttributeKey<Http.Inbound> WS_INBOUND = AttributeKey.valueOf("play.ws.inbound");
    static final AttributeKey<WebSocketServerHandshaker> WS_HANDSHAKER = AttributeKey.valueOf("play.ws.handshaker");

    /**
     * Whether the WebSocket handshaker advertises support for protocol extensions
     * (currently permessage-deflate). Default {@code false} preserves the historical
     * Netty 3 behaviour. Flip {@code play.netty.ws.allowExtensions=true} for chatty
     * WS apps to opt into transparent compression.
     */
    private static boolean allowWsExtensions() {
        return "true".equalsIgnoreCase(Play.configuration.getProperty("play.netty.ws.allowExtensions", "false"));
    }

    private String getWebSocketLocation(ChannelHandlerContext ctx, FullHttpRequest req) {
        String host = req.headers().get(HttpHeaderNames.HOST);
        // Use wss:// when terminating TLS so Origin-checking middleware and DevTools see a
        // scheme that matches the actual transport. SslHandler's presence is authoritative —
        // it's only ever installed by SslHttpServerPipelineFactory.
        boolean secure = ctx.pipeline().get(io.netty.handler.ssl.SslHandler.class) != null;
        return (secure ? "wss://" : "ws://") + (host != null ? host : "") + req.uri();
    }

    /**
     * PF-66: derive the WebSocket frame/message cap from play.netty.maxContentLength so HTTP
     * and WebSocket payload limits stay consistent. A {@code -1} (documented as "unlimited"
     * for HTTP) maps to {@link Integer#MAX_VALUE} here — the previous code coerced negative
     * values to a hard 65345 even when the operator clearly asked for no limit, which is
     * contradictory between the two transports. A 0 or unparseable value falls back to the
     * historical 65345 (Netty's default).
     *
     * <p>PF-156: extracted from {@link #websocketHandshake} so the Extended-CONNECT bootstrap
     * ({@link ExtendedConnectWebSocketHandler}) sizes its frame decoder and aggregator from the
     * same knob — a WebSocket must not have a different payload ceiling depending on whether it
     * arrived over HTTP/1.1, h2 or h3.
     */
    static int maxWebSocketFrameSize() {
        try {
            int v = Integer.parseInt(Play.configuration.getProperty("play.netty.maxContentLength", "65345"));
            if (v < 0) {
                return Integer.MAX_VALUE;
            }
            return v == 0 ? 65345 : v;
        } catch (NumberFormatException nfe) {
            return 65345;
        }
    }

    private void websocketHandshake(final ChannelHandlerContext ctx, FullHttpRequest req) throws Exception {
        int maxFrame = maxWebSocketFrameSize();

        WebSocketServerHandshakerFactory wsFactory = new WebSocketServerHandshakerFactory(
                getWebSocketLocation(ctx, req), null, allowWsExtensions(), maxFrame);
        WebSocketServerHandshaker handshaker = wsFactory.newHandshaker(req);
        if (handshaker == null) {
            WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(ctx.channel());
            return;
        }

        // Route resolution: if no route is configured for the WebSocket request, send
        // 404 instead of completing the upgrade handshake.
        Http.Request request = parseRequest(ctx, req);
        request.method = "WS";
        Map<String, String> route = Router.route(request.method, request.path);
        if (!route.containsKey("action")) {
            // Audit C8: parseRequest may have spooled a large request body to a temp file
            // (StreamChunkAggregator's SPOOLED_BODY attr). The 404 path bypasses
            // NettyInvocation, whose _finally normally cleans up — without this call, every
            // unrouted WS upgrade with a >1MB body leaks one temp file + open FD.
            cleanupSpooledBody(request);
            FullHttpResponse notFound = new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND, Unpooled.EMPTY_BUFFER);
            setContentLength(notFound, 0);
            closesAfter(notFound);
            ctx.writeAndFlush(notFound).addListener(ChannelFutureListener.CLOSE);
            return;
        }

        // Complete the handshake. The handshaker rewrites the pipeline: HTTP codec out,
        // WebSocket frame codec in. After this, ctx.channelRead receives WebSocketFrame.
        //
        // Audit C9: channelRead's outer finally calls ReferenceCountUtil.release(msg) on
        // this same FullHttpRequest immediately after websocketHandshake returns. Some
        // WebSocketServerHandshaker implementations read req asynchronously while writing
        // the upgrade response. Retain here and release from the handshake-write
        // completion listener so the buffer outlives any async use; if handshake() throws
        // synchronously the catch undoes the retain so we don't leak.
        req.retain();
        try {
            ChannelFuture hf = handshaker.handshake(ctx.channel(), req);
            hf.addListener(f -> ReferenceCountUtil.release(req));
        } catch (Throwable t) {
            ReferenceCountUtil.release(req);
            throw t;
        }
        ctx.channel().attr(WS_HANDSHAKER).set(handshaker);

        startWebSocketSession(ctx, request, route, maxFrame);
    }

    /**
     * Bind an established WebSocket to a controller action: install the frame aggregator, build
     * the {@link Http.Inbound}/{@link Http.Outbound} pair, and hand the request to the Invoker.
     *
     * <p>PF-156: extracted from {@link #websocketHandshake} so the RFC 8441 / RFC 9220
     * Extended-CONNECT path ({@link ExtendedConnectWebSocketHandler}) shares it verbatim.
     * Everything protocol-specific — the handshake itself and the pipeline surgery that swaps
     * the HTTP codec for a WebSocket frame codec — has already happened by the time this runs;
     * from here down a WebSocket is a WebSocket regardless of how it was bootstrapped.
     *
     * <p>{@code ctx} must be the context of <em>this</em> handler in the pipeline, because the
     * Outbound writes through it: writing from a context nearer the head would bypass the
     * WebSocket frame encoder and put raw {@code TextWebSocketFrame} objects on the wire.
     */
    void startWebSocketSession(final ChannelHandlerContext ctx, Http.Request request,
            Map<String, String> route, int maxFrame) {
        // PF-38: install Netty's frame aggregator immediately after the WS frame codec so the
        // controller receives reassembled Text/BinaryWebSocketFrames instead of an initial
        // fragment followed by silently-dropped ContinuationWebSocketFrames. maxFrame here caps
        // the *aggregated* message size; reuse the handshake max so a configured
        // play.netty.maxContentLength applies symmetrically to single and fragmented messages.
        // The Extended-CONNECT path installs its own aggregator while rebuilding the pipeline,
        // hence the null guard rather than an unconditional add.
        if (ctx.pipeline().get("ws-aggregator") == null) {
            ctx.pipeline().addBefore(ctx.name(), "ws-aggregator", new WebSocketFrameAggregator(maxFrame));
        }

        final Http.Inbound inbound = new Http.Inbound(new play.libs.NettyPlayChannel(ctx)) {
            @Override
            public boolean isOpen() {
                return ctx.channel().isOpen();
            }
        };
        ctx.channel().attr(WS_INBOUND).set(inbound);

        final Http.Outbound outbound = new Http.Outbound() {
            // ConcurrentHashMap-backed set: O(1) add/remove without the per-mutation array
            // copy CopyOnWriteArrayList performs. Each WS frame add()s and the completion
            // listener remove()s, so under a virtual-thread sender storm we'd otherwise pay
            // O(n) allocations per frame. Lock-free reads/iteration are preserved, so the
            // I/O thread still never contends with VT controllers calling send().
            final java.util.Set<ChannelFuture> writeFutures = java.util.concurrent.ConcurrentHashMap.newKeySet();
            // ReentrantLock instead of `synchronized this`: under virtual threads, a
            // synchronized block bracketing Netty channel operations historically pinned
            // the carrier and serialized the EventLoop listener against VT controllers.
            // ReentrantLock supports the same reentrancy semantics close() relies on
            // (close → futureClose → closeTask.invoke → onRedeem → finalizeClose).
            final java.util.concurrent.locks.ReentrantLock outboundLock = new java.util.concurrent.locks.ReentrantLock();
            // volatile so isOpen() can read without taking the lock — keeps the hot
            // open-channel check off the critical path.
            volatile Promise<Void> closeTask;

            void writeAndClose(ChannelFuture writeFuture) {
                if (!writeFuture.isDone()) {
                    writeFutures.add(writeFuture);
                    writeFuture.addListener(cf -> {
                        writeFutures.remove(cf);
                        futureClose();
                    });
                }
            }

            // Lock guards the closeTask read+invoke pair so a concurrent close() can't
            // null the field out from under us. Reentrant: close() holds the lock too.
            void futureClose() {
                outboundLock.lock();
                try {
                    if (closeTask != null && writeFutures.isEmpty()) {
                        closeTask.invoke(null);
                    }
                } finally {
                    outboundLock.unlock();
                }
            }

            @Override
            public void send(String data) {
                if (!isOpen()) {
                    throw new IllegalStateException("The outbound channel is closed");
                }
                writeAndClose(ctx.writeAndFlush(new TextWebSocketFrame(data)));
            }

            @Override
            public void sendBinary(byte[] data) {
                if (!isOpen()) {
                    throw new IllegalStateException("The outbound channel is closed");
                }
                writeAndClose(ctx.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(data))));
            }

            @Override
            public boolean isOpen() {
                return ctx.channel().isOpen() && closeTask == null;
            }

            // PF-39: emit a CloseWebSocketFrame with status 1000 (Normal Closure) before
            // closing the TCP connection. Without it, peers observe status 1006 (Abnormal
            // Closure) and may trigger reconnect-on-error logic. Fall back to a plain
            // disconnect if the channel is already torn down.
            void finalizeClose() {
                outboundLock.lock();
                try {
                    writeFutures.clear();
                    if (ctx.channel().isOpen()) {
                        closeWebSocket(ctx, new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE));
                    } else {
                        ctx.channel().disconnect();
                    }
                    closeTask = null;
                } finally {
                    outboundLock.unlock();
                }
            }

            @Override
            public void close() {
                outboundLock.lock();
                try {
                    closeTask = new Promise<>();
                    closeTask.onRedeem(completed -> finalizeClose());
                    futureClose();
                } finally {
                    outboundLock.unlock();
                }
            }
        };

        Logger.trace("WebSocket invoking");
        Invoker.invoke(new WebSocketInvocation(route, request, inbound, outbound, ctx));
    }

    /**
     * Write the closing handshake and tear the socket down.
     *
     * <p>On HTTP/1.1 the {@link WebSocketServerHandshaker} owns this: it writes the close frame
     * and closes the TCP connection. PF-156: on the RFC 8441 / RFC 9220 Extended-CONNECT paths
     * there is no handshaker at all — the key/accept exchange those classes exist to compute is
     * not part of the h2/h3 bootstrap — so the frame is written directly and the <em>stream</em>
     * is closed. Closing a stream sub-channel emits RST_STREAM and leaves the underlying h2
     * connection (and its sibling streams) untouched, which is exactly the scope we want: the
     * WebSocket is the stream, not the connection.
     */
    protected void closeWebSocket(ChannelHandlerContext ctx, CloseWebSocketFrame frame) {
        WebSocketServerHandshaker handshaker = ctx.channel().attr(WS_HANDSHAKER).get();
        if (handshaker != null) {
            handshaker.close(ctx.channel(), frame);
            return;
        }
        ctx.writeAndFlush(frame).addListener(ChannelFutureListener.CLOSE);
    }

    private void websocketFrameReceived(ChannelHandlerContext ctx, WebSocketFrame frame) {
        // Close: ack the closing handshake (writes the close response and closes the channel).
        if (frame instanceof CloseWebSocketFrame closeFrame) {
            closeWebSocket(ctx, closeFrame.retain());
            return;
        }
        // Ping: respond with pong carrying the same payload.
        if (frame instanceof PingWebSocketFrame) {
            ctx.writeAndFlush(new PongWebSocketFrame(frame.content().retain()));
            return;
        }
        // Pong: nothing to do.
        if (frame instanceof PongWebSocketFrame) {
            return;
        }

        Http.Inbound inbound = ctx.channel().attr(WS_INBOUND).get();
        if (inbound == null) {
            Logger.warn("WebSocket frame received with no Inbound bound; dropping");
            return;
        }

        // PF-38: continuation frames are reassembled by WebSocketFrameAggregator (installed in
        // websocketHandshake), so by the time a frame reaches us it's a complete Text/Binary
        // message. Anything still landing here as a Continuation indicates the aggregator is
        // missing — drop it loudly rather than silently corrupting the stream.
        if (frame instanceof ContinuationWebSocketFrame) {
            Logger.warn("Unexpected ContinuationWebSocketFrame past aggregator; pipeline misconfigured");
            return;
        }
        if (frame instanceof BinaryWebSocketFrame) {
            byte[] bytes = ByteBufUtil.getBytes(frame.content());
            inbound._received(new Http.BinaryFrame(bytes));
            return;
        }
        if (frame instanceof TextWebSocketFrame textFrame) {
            inbound._received(new Http.TextFrame(textFrame.text()));
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Http.Inbound inbound = ctx.channel().attr(WS_INBOUND).getAndSet(null);
        if (inbound != null) {
            inbound.close();
        }
        ctx.channel().attr(WS_HANDSHAKER).set(null);
        super.channelInactive(ctx);
    }

    public static class WebSocketInvocation extends Invoker.Invocation {

        Map<String, String> route;
        Http.Request request;
        Http.Inbound inbound;
        Http.Outbound outbound;
        ChannelHandlerContext ctx;

        public WebSocketInvocation(Map<String, String> route, Http.Request request, Http.Inbound inbound,
                Http.Outbound outbound, ChannelHandlerContext ctx) {
            this.route = route;
            this.request = request;
            this.inbound = inbound;
            this.outbound = outbound;
            this.ctx = ctx;
        }

        @Override
        public boolean init() {
            Http.Request.current.set(request);
            Http.Inbound.current.set(inbound);
            Http.Outbound.current.set(outbound);
            return super.init();
        }

        @Override
        public InvocationContext getInvocationContext() {
            WebSocketInvoker.resolve(request);
            return new InvocationContext(Http.invocationType, request.invokedMethod.getAnnotations(),
                    request.invokedMethod.getDeclaringClass().getAnnotations());
        }

        @Override
        public void execute() throws Exception {
            WebSocketInvoker.invoke(request, inbound, outbound);
        }

        @Override
        public void onException(Throwable e) {
            Logger.error(e, "Internal Server Error in WebSocket (closing the socket) for request %s",
                    request.method + " " + request.url);
            ctx.channel().close();
            super.onException(e);
        }

        @Override
        public void onSuccess() throws Exception {
            outbound.close();
            super.onSuccess();
        }

        @Override
        public void _finally() {
            try {
                super._finally();
            } finally {
                // Symmetry with NettyInvocation: parseRequest may have spooled a body to disk
                // (rare for WS upgrade but possible), and its temp file is owned by request.args.
                // Without this, a WS upgrade that carried a >spoolThresholdBytes body leaks one
                // temp file + open FD for the channel's lifetime.
                cleanupSpooledBody(request);
                // PF-61: same rationale as NettyInvocation — drop the worker-thread refs to
                // Request/Inbound/Outbound so a long-lived platform pool thread doesn't pin
                // the previous WebSocket session in memory between dispatches.
                Http.Request.current.remove();
                Http.Inbound.current.remove();
                Http.Outbound.current.remove();
            }
        }
    }
}
