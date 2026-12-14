import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local demo web console helper (outside the spend-control service).
 * Serves demo/site on :3000, forwards /api/* and /receiver/*, fires concurrent bursts as NDJSON, and resets seed data.
 */
public class Console {

	static {
		// Containers stop and start during outage demos; never cache stale Docker DNS answers.
		Security.setProperty("networkaddress.cache.ttl", "0");
		Security.setProperty("networkaddress.cache.negative.ttl", "0");
	}

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	private static final Map<String, String> MIME = Map.of(
			".html", "text/html; charset=utf-8",
			".css", "text/css; charset=utf-8",
			".js", "text/javascript; charset=utf-8",
			".svg", "image/svg+xml",
			".png", "image/png",
			".ico", "image/x-icon");

	private static final String APP_URL = env("APP_URL", "http://app:8080");
	private static final String RECEIVER_URL = env("RECEIVER_URL", "http://alert-receiver:9000");
	private static final String DB_URL = env("DB_URL", "jdbc:postgresql://postgres:5432/spend");
	private static final String DB_USER = env("DB_USER", "spend");
	private static final String DB_PASSWORD = env("DB_PASSWORD", "spend");
	private static final Path SITE_DIR = Path.of(env("SITE_DIR", "/demo/site")).toAbsolutePath().normalize();
	private static final Path RESET_SQL = Path.of(env("RESET_SQL", "/demo/reset.sql")).toAbsolutePath().normalize();
	private static final int PORT = Integer.parseInt(env("PORT", "3000"));

	private static final HttpClient HTTP = HttpClient.newBuilder()
		.version(HttpClient.Version.HTTP_1_1)
		.connectTimeout(TIMEOUT)
		.build();

	public static void main(String[] args) throws Exception {
		HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
		server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/", Console::route);
		server.start();
		System.out.printf("console on :%d → app %s, receiver %s%n", PORT, APP_URL, RECEIVER_URL);
	}

	private static void route(HttpExchange ex) throws IOException {
		try (ex) {
			String rawPath = ex.getRequestURI().getRawPath();
			String method = ex.getRequestMethod();
			if ("/burst".equals(rawPath)) {
				if (!"POST".equals(method)) {
					json(ex, 405, "{\"error\":\"POST required\"}");
					return;
				}
				handleBurst(ex);
			}
			else if ("/reset".equals(rawPath)) {
				if (!"POST".equals(method)) {
					json(ex, 405, "{\"error\":\"POST required\"}");
					return;
				}
				handleReset(ex);
			}
			else if (rawPath.startsWith("/api/")) {
				forward(ex, APP_URL, rawPath.substring(4), "app unreachable");
			}
			else if (rawPath.startsWith("/receiver/")) {
				forward(ex, RECEIVER_URL, rawPath.substring(9), "receiver unreachable");
			}
			else {
				serveStatic(ex, rawPath);
			}
		}
		catch (Exception err) {
			try {
				json(ex, 500, "{\"error\":\"" + esc(String.valueOf(err.getMessage())) + "\"}");
			}
			catch (IOException ignored) {
			}
		}
	}

	private static void serveStatic(HttpExchange ex, String rawPath) throws IOException {
		if (!"GET".equals(ex.getRequestMethod())) {
			sendEmpty(ex, 405);
			return;
		}
		String name = "/".equals(rawPath) ? "index.html" : rawPath.substring(1);
		if (name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")) {
			sendEmpty(ex, 404);
			return;
		}
		int dot = name.lastIndexOf('.');
		String mime = (dot >= 0) ? MIME.get(name.substring(dot)) : null;
		Path file = SITE_DIR.resolve(name).normalize();
		if (mime == null || !SITE_DIR.equals(file.getParent()) || !Files.isRegularFile(file)) {
			sendEmpty(ex, 404);
			return;
		}
		byte[] bytes = Files.readAllBytes(file);
		ex.getResponseHeaders().set("Content-Type", mime);
		ex.getResponseHeaders().set("Cache-Control", "no-store");
		ex.sendResponseHeaders(200, bytes.length);
		ex.getResponseBody().write(bytes);
	}

	private static void forward(HttpExchange ex, String baseUrl, String restPath, String downMsg) throws IOException {
		String method = ex.getRequestMethod();
		if (!"GET".equals(method) && !"POST".equals(method)) {
			json(ex, 405, "{\"error\":\"GET or POST required\"}");
			return;
		}
		String rawQuery = ex.getRequestURI().getRawQuery();
		URI target = URI.create(baseUrl + restPath + ((rawQuery != null && !rawQuery.isEmpty()) ? "?" + rawQuery : ""));
		byte[] reqBody = ex.getRequestBody().readAllBytes();
		HttpRequest.Builder req = HttpRequest.newBuilder(target).timeout(TIMEOUT);
		String contentType = ex.getRequestHeaders().getFirst("Content-Type");
		if (contentType != null) {
			req.header("Content-Type", contentType);
		}
		if ("POST".equals(method)) {
			req.POST(BodyPublishers.ofByteArray(reqBody));
		}
		else {
			req.GET();
		}
		try {
			HttpResponse<byte[]> upstream = HTTP.send(req.build(), BodyHandlers.ofByteArray());
			upstream.headers().firstValue("Content-Type")
				.ifPresent(ct -> ex.getResponseHeaders().set("Content-Type", ct));
			ex.getResponseHeaders().set("Cache-Control", "no-store");
			byte[] body = upstream.body();
			if (upstream.statusCode() == 204 || body.length == 0) {
				ex.sendResponseHeaders(upstream.statusCode(), -1);
			}
			else {
				ex.sendResponseHeaders(upstream.statusCode(), body.length);
				ex.getResponseBody().write(body);
			}
		}
		catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
			json(ex, 502, "{\"error\":\"" + downMsg + "\"}");
		}
		catch (IOException ioe) {
			json(ex, 502, "{\"error\":\"" + downMsg + "\"}");
		}
	}

	private static void handleBurst(HttpExchange ex) throws IOException {
		ex.getRequestBody().readAllBytes();
		Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
		long firstCard;
		int cardCount;
		int swipes;
		long amount;
		try {
			firstCard = Long.parseLong(q.getOrDefault("firstCard", ""));
			cardCount = Integer.parseInt(q.getOrDefault("cardCount", ""));
			swipes = Integer.parseInt(q.getOrDefault("swipes", ""));
			amount = Long.parseLong(q.getOrDefault("amount", ""));
		}
		catch (NumberFormatException nfe) {
			json(ex, 400, "{\"error\":\"firstCard, cardCount, swipes and amount must be positive integers\"}");
			return;
		}
		String mcc = q.getOrDefault("mcc", "5734");
		String merchant = q.getOrDefault("merchant", "Demo Merchant");
		boolean sameId = Boolean.parseBoolean(q.getOrDefault("sameId", "false"));
		if (firstCard <= 0 || cardCount <= 0 || swipes <= 0 || swipes > 5000 || amount <= 0) {
			json(ex, 400, "{\"error\":\"positive parameters required and swipes <= 5000\"}");
			return;
		}
		if (!mcc.matches("\\d{4}") || merchant.isBlank()) {
			json(ex, 400, "{\"error\":\"mcc must be 4 digits and merchant non-blank\"}");
			return;
		}

		int inFlight = Math.min(swipes, 50);
		String sharedId = sameId ? "console-" + UUID.randomUUID() : null;
		URI endpoint = URI.create(APP_URL + "/authorizations");

		ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
		ex.getResponseHeaders().set("Cache-Control", "no-store");
		ex.sendResponseHeaders(200, 0);
		OutputStream out = ex.getResponseBody();
		Object writeLock = new Object();

		String startLine = (sharedId != null)
				? "{\"start\":true,\"swipes\":%d,\"inFlight\":%d,\"networkAuthId\":\"%s\"}".formatted(swipes, inFlight, sharedId)
				: "{\"start\":true,\"swipes\":%d,\"inFlight\":%d}".formatted(swipes, inFlight);
		writeLine(writeLock, out, startLine);

		CountDownLatch startGate = new CountDownLatch(1);
		long started;
		try (ExecutorService pool = Executors.newFixedThreadPool(inFlight)) {
			for (int i = 0; i < swipes; i++) {
				int idx = i;
				long cardId = firstCard + (i % cardCount);
				String authId = (sharedId != null) ? sharedId : "console-" + UUID.randomUUID();
				pool.submit(() -> {
					startGate.await();
					String payload = "{\"networkAuthId\":\"%s\",\"cardId\":%d,\"amountMinor\":%d,\"merchantName\":\"%s\",\"mcc\":\"%s\"}"
						.formatted(authId, cardId, amount, esc(merchant), mcc);
					long t0 = System.nanoTime();
					int status = 0;
					String rawJson = "null";
					String errJson = "null";
					try {
						HttpResponse<String> resp = HTTP.send(HttpRequest.newBuilder(endpoint)
							.timeout(TIMEOUT)
							.header("Content-Type", "application/json")
							.POST(BodyPublishers.ofString(payload))
							.build(), BodyHandlers.ofString());
						status = resp.statusCode();
						String trimmed = resp.body().trim();
						if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
							rawJson = trimmed;
						}
					}
					catch (Exception err) {
						errJson = "\"" + esc(err.getClass().getSimpleName()) + "\"";
					}
					long ms = (System.nanoTime() - t0) / 1_000_000;
					writeLine(writeLock, out,
							"{\"i\":%d,\"cardId\":%d,\"networkAuthId\":\"%s\",\"status\":%d,\"ms\":%d,\"body\":%s,\"error\":%s}"
								.formatted(idx, cardId, authId, status, ms, rawJson, errJson));
					return null;
				});
			}
			started = System.nanoTime();
			startGate.countDown();
		}
		long elapsedMs = Math.max((System.nanoTime() - started) / 1_000_000, 1);
		long perSecond = Math.round(swipes * 1000.0 / elapsedMs);
		writeLine(writeLock, out, "{\"done\":true,\"swipes\":%d,\"elapsedMs\":%d,\"perSecond\":%d}".formatted(swipes, elapsedMs, perSecond));
	}

	private static void handleReset(HttpExchange ex) throws IOException {
		ex.getRequestBody().readAllBytes();
		try {
			String sql = Files.readString(RESET_SQL);
			try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
				conn.setAutoCommit(false);
				try (Statement st = conn.createStatement()) {
					st.execute(sql);
					conn.commit();
				}
				catch (Exception dbErr) {
					conn.rollback();
					throw dbErr;
				}
			}
			HttpResponse<Void> rx = HTTP.send(HttpRequest.newBuilder(URI.create(RECEIVER_URL + "/reset"))
				.timeout(TIMEOUT)
				.POST(BodyPublishers.noBody())
				.build(), BodyHandlers.discarding());
			if (rx.statusCode() / 100 != 2) {
				throw new IOException("receiver reset returned HTTP " + rx.statusCode());
			}
			sendEmpty(ex, 204);
		}
		catch (Exception err) {
			if (err instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			json(ex, 500, "{\"error\":\"" + esc(String.valueOf(err.getMessage())) + "\"}");
		}
	}

	private static void writeLine(Object lock, OutputStream out, String line) throws IOException {
		byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
		synchronized (lock) {
			out.write(bytes);
			out.flush();
		}
	}

	private static void json(HttpExchange ex, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		ex.getResponseHeaders().set("Cache-Control", "no-store");
		ex.sendResponseHeaders(status, bytes.length);
		ex.getResponseBody().write(bytes);
	}

	private static void sendEmpty(HttpExchange ex, int status) throws IOException {
		ex.sendResponseHeaders(status, -1);
	}

	private static Map<String, String> parseQuery(String raw) {
		Map<String, String> map = new HashMap<>();
		if (raw == null || raw.isEmpty()) {
			return map;
		}
		for (String part : raw.split("&")) {
			int eq = part.indexOf('=');
			if (eq > 0) {
				map.put(URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8),
						URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
			}
		}
		return map;
	}

	private static String esc(String s) {
		return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
	}

	private static String env(String key, String fallback) {
		String val = System.getenv(key);
		return (val != null && !val.isBlank()) ? val : fallback;
	}

}
