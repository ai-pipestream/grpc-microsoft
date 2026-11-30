package ai.pipestream.microsoft;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * An {@link HttpClient} that sends through another one and counts the requests it
 * was asked to send and the times it was shut down.
 */
final class CountingHttpClient extends HttpClient {

    private final HttpClient real;
    private final AtomicInteger sends = new AtomicInteger();
    private final AtomicInteger shutdowns = new AtomicInteger();

    /**
     * Creates a counting client.
     *
     * @param real sends the requests
     */
    CountingHttpClient(HttpClient real) {
        this.real = real;
    }

    /** The requests this client was asked to send, the ones that failed included. */
    int sends() {
        return sends.get();
    }

    /** How often this client was shut down or closed. */
    int shutdowns() {
        return shutdowns.get();
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        sends.incrementAndGet();
        return real.send(request, handler);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
            HttpResponse.BodyHandler<T> handler) {
        sends.incrementAndGet();
        return real.sendAsync(request, handler);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
            HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushes) {
        sends.incrementAndGet();
        return real.sendAsync(request, handler, pushes);
    }

    @Override
    public void shutdown() {
        shutdowns.incrementAndGet();
        real.shutdown();
    }

    @Override
    public void shutdownNow() {
        shutdowns.incrementAndGet();
        real.shutdownNow();
    }

    @Override
    public void close() {
        shutdowns.incrementAndGet();
        real.close();
    }

    @Override
    public boolean awaitTermination(Duration duration) throws InterruptedException {
        return real.awaitTermination(duration);
    }

    @Override
    public boolean isTerminated() {
        return real.isTerminated();
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return real.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return real.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return real.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return real.proxy();
    }

    @Override
    public SSLContext sslContext() {
        return real.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return real.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return real.authenticator();
    }

    @Override
    public Version version() {
        return real.version();
    }

    @Override
    public Optional<Executor> executor() {
        return real.executor();
    }
}
