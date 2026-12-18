package io.webvisitor.fetcher.http.adapter;

import io.webvisitor.fetcher.http.domain.FetchRequest;
import io.webvisitor.traversal.guard.VisitDecision;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Connect-time IP-pinned HTTP/1.1 executor preventing DNS rebinding TOCTOU when {@code blockPrivateNetworks=true}.
 * Enforces strict CRLF/NUL/smuggling checks, IP-literal-safe TLS SNI & endpoint verification, total wall-clock
 * deadline, dynamic per-chunk global byte budget, and streaming {@code RESPONSE_HEAD} abort prior to buffering.
 */
final class PinnedHttpExecutor {

    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int MAX_BLANK_CHUNK_LINES = 16;
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");
    private static final Pattern CANONICAL_IPV4 = Pattern.compile(
            "^(?:0|[1-9]\\d{0,2})(?:\\.(?:0|[1-9]\\d{0,2})){3}$"
    );
    private static final Pattern HEADER_NAME_PATTERN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");

    record RawPinnedResponse(
            int statusCode,
            Map<String, List<String>> headers,
            byte[] body,
            VisitDecision guardDecision
    ) {
        String firstHeader(String name) {
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) {
                    return e.getValue().get(0);
                }
            }
            return null;
        }
    }

    private PinnedHttpExecutor() {
    }

    static RawPinnedResponse execute(
            URI uri,
            InetAddress pinnedIp,
            String method,
            Map<String, String> headers,
            String body,
            int timeoutMs,
            int maxResponseBytes,
            Semaphore globalBudget,
            Set<Integer> redirectStatuses,
            URI redirectedFromUri,
            Function<FetchRequest.ResponseHead, VisitDecision> responseHeadGuard
    ) throws IOException {
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        String rawHost = uri.getHost();
        boolean isIpv6Literal = rawHost.startsWith("[") && rawHost.endsWith("]");
        String bareHost = isIpv6Literal ? rawHost.substring(1, rawHost.length() - 1) : rawHost;
        boolean isIpLiteral = isIpv6Literal || CANONICAL_IPV4.matcher(bareHost).matches();
        String hostHeader = (uri.getPort() > 0 && uri.getPort() != (https ? 443 : 80))
                ? rawHost + ":" + uri.getPort()
                : rawHost;

        String pathAndQuery = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty() ? "?" + uri.getRawQuery() : "");

        rejectUnsafeChars(method, "HTTP method");
        rejectUnsafeChars(hostHeader, "Host header");
        rejectUnsafeChars(pathAndQuery, "Request target");

        long deadlineNanos = System.nanoTime() + (long) Math.max(timeoutMs, 1) * 1_000_000L;

        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(pinnedIp, port), remainingMs(deadlineNanos));
            raw.setSoTimeout(remainingMs(deadlineNanos));

            Socket active = raw;
            if (https) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(raw, bareHost, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                if (!isIpLiteral) {
                    params.setServerNames(List.of(new SNIHostName(bareHost)));
                }
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(remainingMs(deadlineNanos));
                ssl.startHandshake();
                active = ssl;
            }

            int[] acquiredPermits = new int[]{0};
            try (Socket socket = active) {
                OutputStream out = socket.getOutputStream();
                byte[] bodyBytes = (body != null && BODY_METHODS.contains(method))
                        ? body.getBytes(StandardCharsets.UTF_8)
                        : new byte[0];

                StringBuilder req = new StringBuilder();
                req.append(method).append(' ').append(pathAndQuery).append(" HTTP/1.1\r\n");
                req.append("Host: ").append(hostHeader).append("\r\n");
                req.append("Connection: close\r\n");
                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        String name = entry.getKey();
                        String value = entry.getValue();
                        if (name == null || value == null) continue;
                        if (!HEADER_NAME_PATTERN.matcher(name).matches()) {
                            throw new IllegalArgumentException("Invalid HTTP header name: " + name);
                        }
                        rejectUnsafeChars(value, "Header value for " + name);
                        String lower = name.toLowerCase(Locale.ROOT);
                        if ("host".equals(lower) || "connection".equals(lower)
                                || "accept-encoding".equals(lower) || "transfer-encoding".equals(lower)
                                || "content-length".equals(lower)) {
                            continue;
                        }
                        req.append(name).append(": ").append(value).append("\r\n");
                    }
                }
                if (bodyBytes.length > 0) {
                    req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
                }
                req.append("\r\n");
                out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
                if (bodyBytes.length > 0) {
                    out.write(bodyBytes);
                }
                out.flush();

                BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                socket.setSoTimeout(remainingMs(deadlineNanos));
                String statusLine = readLine(in, MAX_LINE_BYTES);
                if (statusLine == null || statusLine.isEmpty()) {
                    throw new IOException("Empty HTTP status line");
                }
                String[] statusParts = statusLine.split(" ");
                if (statusParts.length < 2) {
                    throw new IOException("Malformed HTTP status line: " + statusLine);
                }
                int statusCode = Integer.parseInt(statusParts[1]);

                Map<String, List<String>> respHeaders = new LinkedHashMap<>();
                int headerBytes = 0;
                while (true) {
                    socket.setSoTimeout(remainingMs(deadlineNanos));
                    String line = readLine(in, MAX_LINE_BYTES);
                    if (line == null || line.isEmpty()) {
                        break;
                    }
                    headerBytes += line.length() + 2;
                    if (headerBytes > MAX_HEADER_BYTES) {
                        throw new IOException("Response headers exceed max size");
                    }
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String hName = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String hVal = line.substring(colon + 1).trim();
                    respHeaders.computeIfAbsent(hName, ignored -> new java.util.ArrayList<>()).add(hVal);
                }

                if (redirectStatuses.contains(statusCode)) {
                    return new RawPinnedResponse(statusCode, respHeaders, new byte[0], null);
                }

                String contentType = firstValue(respHeaders, "content-type");
                long declaredLen = parseLongOrDefault(firstValue(respHeaders, "content-length"), -1L);
                if (responseHeadGuard != null) {
                    VisitDecision headDecision = responseHeadGuard.apply(new FetchRequest.ResponseHead(
                            statusCode,
                            contentType != null ? contentType : "application/octet-stream",
                            declaredLen,
                            uri,
                            redirectedFromUri
                    ));
                    if (headDecision != null && headDecision.action() != VisitDecision.Action.VISIT) {
                        return new RawPinnedResponse(statusCode, respHeaders, new byte[0], headDecision);
                    }
                }
                if (declaredLen > maxResponseBytes) {
                    throw new IOException("Response Content-Length " + declaredLen + " exceeds maxResponseBytes " + maxResponseBytes);
                }
                if ("HEAD".equals(method)) {
                    return new RawPinnedResponse(statusCode, respHeaders, new byte[0], null);
                }
                String transferEncoding = firstValue(respHeaders, "transfer-encoding");
                byte[] respBody = (transferEncoding != null && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked"))
                        ? readChunkedBody(socket, in, maxResponseBytes, deadlineNanos, globalBudget, acquiredPermits)
                        : readBoundedBody(socket, in, maxResponseBytes, declaredLen, deadlineNanos, globalBudget, acquiredPermits);
                return new RawPinnedResponse(statusCode, respHeaders, respBody, null);
            } finally {
                if (globalBudget != null && acquiredPermits[0] > 0) {
                    globalBudget.release(acquiredPermits[0]);
                    acquiredPermits[0] = 0;
                }
            }
        }
    }

    private static void rejectUnsafeChars(String value, String label) {
        if (value == null) return;
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(label + " must not contain CR, LF, or NUL characters");
        }
    }

    private static int remainingMs(long deadlineNanos) throws IOException {
        long rem = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (rem <= 0L) {
            throw new IOException("Request timeout exceeded");
        }
        return (int) Math.min(Integer.MAX_VALUE, rem);
    }

    private static void acquireBudget(Semaphore budget, int[] acquired, int bytes) throws IOException {
        if (budget == null || bytes <= 0) return;
        if (!budget.tryAcquire(bytes)) {
            throw new IOException("Global in-flight response byte budget exhausted");
        }
        acquired[0] += bytes;
    }

    private static String firstValue(Map<String, List<String>> headers, String lowerName) {
        List<String> vals = headers.get(lowerName);
        return (vals != null && !vals.isEmpty()) ? vals.get(0) : null;
    }

    private static long parseLongOrDefault(String raw, long def) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private static String readLine(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int count = 0;
        while (true) {
            int ch = in.read();
            if (ch == -1) {
                return count == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
            }
            if (ch == '\n') {
                byte[] arr = buf.toByteArray();
                int len = arr.length;
                if (len > 0 && arr[len - 1] == '\r') {
                    len--;
                }
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (++count > maxBytes) {
                throw new IOException("HTTP line exceeds limit of " + maxBytes + " bytes");
            }
            buf.write(ch);
        }
    }

    private static byte[] readBoundedBody(
            Socket socket,
            InputStream in,
            int maxBytes,
            long declaredLen,
            long deadlineNanos,
            Semaphore globalBudget,
            int[] acquired
    ) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] tmp = new byte[8192];
        long total = 0;
        while (true) {
            if (declaredLen >= 0 && total >= declaredLen) {
                break;
            }
            socket.setSoTimeout(remainingMs(deadlineNanos));
            int toRead = declaredLen >= 0 ? (int) Math.min(tmp.length, declaredLen - total) : tmp.length;
            int n = in.read(tmp, 0, toRead);
            if (n < 0) break;
            total += n;
            if (total > maxBytes) {
                throw new IOException("Response body exceeds maxResponseBytes " + maxBytes);
            }
            acquireBudget(globalBudget, acquired, n);
            buf.write(tmp, 0, n);
        }
        return buf.toByteArray();
    }

    private static byte[] readChunkedBody(
            Socket socket,
            InputStream in,
            int maxBytes,
            long deadlineNanos,
            Semaphore globalBudget,
            int[] acquired
    ) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        long total = 0;
        int blankLines = 0;
        while (true) {
            socket.setSoTimeout(remainingMs(deadlineNanos));
            String sizeLine = readLine(in, 256);
            if (sizeLine == null) {
                break;
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (hex.isEmpty()) {
                if (++blankLines > MAX_BLANK_CHUNK_LINES) {
                    throw new IOException("Too many consecutive blank lines in chunked body");
                }
                continue;
            }
            blankLines = 0;
            if (hex.startsWith("-") || hex.startsWith("+")) {
                throw new IOException("Invalid signed chunk size: " + hex);
            }
            long chunkSize;
            try {
                chunkSize = Long.parseLong(hex, 16);
            } catch (NumberFormatException ex) {
                throw new IOException("Invalid hex chunk size: " + hex, ex);
            }
            if (chunkSize < 0) {
                throw new IOException("Negative chunk size: " + chunkSize);
            }
            if (chunkSize == 0) {
                break;
            }
            if (chunkSize > maxBytes - total) {
                throw new IOException("Chunked response body exceeds maxResponseBytes " + maxBytes);
            }
            total += chunkSize;
            long remaining = chunkSize;
            byte[] tmp = new byte[(int) Math.min(remaining, 8192L)];
            while (remaining > 0) {
                socket.setSoTimeout(remainingMs(deadlineNanos));
                int n = in.read(tmp, 0, (int) Math.min(tmp.length, remaining));
                if (n < 0) {
                    throw new IOException("Unexpected EOF in chunked body");
                }
                acquireBudget(globalBudget, acquired, n);
                buf.write(tmp, 0, n);
                remaining -= n;
            }
            socket.setSoTimeout(remainingMs(deadlineNanos));
            String trailer = readLine(in, 16);
            if (trailer == null) {
                throw new IOException("Unexpected EOF after chunk data");
            }
        }
        return buf.toByteArray();
    }
}
